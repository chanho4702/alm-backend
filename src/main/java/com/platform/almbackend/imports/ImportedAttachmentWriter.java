package com.platform.almbackend.imports;

import com.platform.almbackend.attachment.AttachmentMediaTypes;
import com.platform.almbackend.attachment.AttachmentStorage;
import com.platform.almbackend.domain.ImportOrigin;
import com.platform.almbackend.domain.Issue;
import com.platform.almbackend.domain.IssueAttachment;
import com.platform.almbackend.imports.ImportDtos.AttachmentResult;
import com.platform.almbackend.imports.ImportDtos.Outcome;
import com.platform.almbackend.issue.IssueLocks;
import com.platform.almbackend.repository.ImportOriginRepository;
import com.platform.almbackend.repository.IssueAttachmentRepository;
import com.platform.almbackend.repository.IssueRepository;
import com.platform.common.error.NotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 가져온 첨부 한 개를 흘려 저장한다 — 바이트를 메모리에 모으지 않는다. 저장소에 쓰는 동안 DB 트랜잭션을 열어 두지 않고
 * (큰 파일이 커넥션을 붙잡지 않게), 크기와 SHA-256이 엔진이 알려 준 값과 맞을 때만 메타를 남긴다. 어긋나거나 저장이 실패하면
 * 오브젝트를 지운다.
 */
@Service
@Slf4j
public class ImportedAttachmentWriter {
    /** 본문에 그림으로 넣을 수 있는 형식 — PDF는 인라인 열람은 되지만 그림이 아니다 */
    private static final String IMAGE = "image/";

    private final ImportSupport support;
    private final ImportOriginRepository origins;
    private final IssueRepository issues;
    private final IssueAttachmentRepository attachments;
    private final AttachmentStorage storage;
    private final IssueLocks locks;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final long maxBytes;

    public ImportedAttachmentWriter(ImportSupport support, ImportOriginRepository origins, IssueRepository issues,
                                    IssueAttachmentRepository attachments, AttachmentStorage storage, IssueLocks locks,
                                    JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                    @Value("${platform.alm.import.max-attachment-bytes:1073741824}") long maxBytes) {
        this.support = support;
        this.origins = origins;
        this.issues = issues;
        this.attachments = attachments;
        this.storage = storage;
        this.locks = locks;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.maxBytes = maxBytes;
    }

    /** 엔진이 보내려는 첨부 하나 — 바이트는 {@code body}로만 온다 */
    public record Upload(String source, String importKey, String filename, long size, String sha256,
                         long uploaderId, String uploaderName, Instant createdAt) {}

    public long maxBytes() { return maxBytes; }

    /** 이미 가져온 것들 — 엔진이 원본에서 다시 내려받지 않게 먼저 묻는다. 사람이 지운 것은 DELETED */
    public Map<String, AttachmentResult> lookup(long projectId, List<String> importKeys) {
        if (importKeys.isEmpty()) return Map.of();
        return tx.execute(status -> {
            support.requireWritable(projectId);
            Map<String, AttachmentResult> found = new LinkedHashMap<>();
            origins.findByProjectIdAndKindAndImportKeyIn(projectId, ImportOrigin.Kind.ATTACHMENT, importKeys)
                    .forEach(origin -> found.put(origin.getImportKey(), existing(origin)));
            return found;
        });
    }

    public AttachmentResult store(long projectId, long issueId, Upload upload, InputStream body) throws IOException {
        if (upload.size() <= 0) throw new IllegalArgumentException("빈 파일은 저장할 수 없습니다");
        if (upload.size() > maxBytes) {
            throw new ImportRejectedException(HttpStatus.CONTENT_TOO_LARGE, "첨부가 이관 상한(" + maxBytes + "바이트)을 넘습니다");
        }
        Optional<AttachmentResult> known = tx.execute(status -> {
            support.requireWritable(projectId);
            requireIssue(projectId, issueId);
            return origins.findByProjectIdAndKindAndImportKey(projectId, ImportOrigin.Kind.ATTACHMENT, upload.importKey())
                    .map(origin -> existing(origin, issueId));
        });
        if (known != null && known.isPresent()) {
            // 다 읽어 준다 — 안 읽고 끊으면 보내던 쪽은 성공 응답 대신 연결 오류를 본다
            body.transferTo(OutputStream.nullOutputStream());
            return known.get();
        }

        byte[] head = body.readNBytes(16);
        String contentType = AttachmentMediaTypes.detect(new ByteArrayInputStream(head));
        MessageDigest digest = sha256();
        // 키를 먼저 정한다 — 저장이 중간에 끊기면 돌려받은 키가 없어 반쪽 오브젝트를 지울 수 없다
        String objectKey = UUID.randomUUID().toString();
        boolean kept = false;
        try (DigestInputStream input = new DigestInputStream(
                new SequenceInputStream(new ByteArrayInputStream(head), body), digest)) {
            AttachmentStorage.StoredObject stored = storage.store(input, upload.size(), contentType, objectKey);
            String actual = HexFormat.of().formatHex(digest.digest());
            if (!actual.equalsIgnoreCase(upload.sha256())) {
                throw new ImportRejectedException(HttpStatus.UNPROCESSABLE_CONTENT, "첨부 내용이 보낸 값과 다릅니다 — 다시 보내 주세요");
            }
            AttachmentResult result = tx.execute(status -> register(projectId, issueId, upload, contentType, stored, actual));
            kept = result != null && result.outcome() == Outcome.CREATED;
            return result;
        } finally {
            if (!kept && !storage.delete(storage.defaultBucket(), objectKey)) {
                log.warn("가져오기 첨부 오브젝트를 정리하지 못했거나 저장되지 않았습니다 key={}", objectKey);
            }
        }
    }

    private AttachmentResult register(long projectId, long issueId, Upload upload, String contentType,
                                      AttachmentStorage.StoredObject stored, String sha256) {
        // 큰 파일을 받는 동안 프로젝트가 보관·휴지통으로 갔을 수 있다 — 쓰기 직전에 잠근 채로 다시 본다
        support.shareWritable(projectId);
        Issue issue = locks.lockIssue(issueId);
        if (issue.getProjectId() != projectId) throw new NotFoundException("이슈를 찾을 수 없습니다: " + issueId);
        // 같은 첨부가 나란히 왔으면 먼저 커밋한 쪽이 이긴다 — 이 요청의 오브젝트는 호출자가 지운다
        Optional<ImportOrigin> raced =
                origins.findByProjectIdAndKindAndImportKey(projectId, ImportOrigin.Kind.ATTACHMENT, upload.importKey());
        if (raced.isPresent()) return existing(raced.get(), issueId);
        IssueAttachment saved = attachments.saveAndFlush(IssueAttachment.of(issue, safeName(upload.filename()), contentType,
                        upload.size(), stored.bucket(), stored.key(), sha256, upload.uploaderId())
                .withImportedUploader(ImportSupport.authorName(upload.uploaderId(), upload.uploaderName())));
        jdbc.update("update issue_attachment set created_at = ? where id = ?",
                ImportSupport.timestamp(upload.createdAt()), saved.getId());
        origins.saveAndFlush(ImportOrigin.of(projectId, upload.source(), ImportOrigin.Kind.ATTACHMENT, upload.importKey(),
                saved.getId(), issueId, "{}", ImportSupport.now()));
        return result(Outcome.CREATED, saved);
    }

    private AttachmentResult existing(ImportOrigin origin, long issueId) {
        ImportSupport.requireSameIssue(origin, issueId);
        return existing(origin);
    }

    private AttachmentResult existing(ImportOrigin origin) {
        return attachments.findById(origin.getTargetId()).map(a -> result(Outcome.UNCHANGED, a))
                .orElseGet(() -> new AttachmentResult(Outcome.DELETED, origin.getTargetId(), null, null, 0, null, false));
    }

    private static AttachmentResult result(Outcome outcome, IssueAttachment a) {
        return new AttachmentResult(outcome, a.getId(), a.getFilename(), a.getContentType(), a.getSizeBytes(),
                a.getChecksumSha256(), a.getContentType().startsWith(IMAGE));
    }

    private void requireIssue(long projectId, long issueId) {
        issues.findById(issueId).filter(i -> i.getProjectId() == projectId)
                .orElseThrow(() -> new NotFoundException("이슈를 찾을 수 없습니다: " + issueId));
    }

    /** 표시용 이름만 남긴다 — 경로·제어문자를 떼고, 길면 확장자를 살려 자른다(저장 경로에는 쓰지 않는다) */
    static String safeName(String raw) {
        String name = raw == null ? "" : raw.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        if (name.isEmpty()) return "unnamed";
        if (name.length() <= 255) return name;
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 && name.length() - dot <= 20 ? name.substring(dot) : "";
        return name.substring(0, 255 - extension.length()) + extension;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
