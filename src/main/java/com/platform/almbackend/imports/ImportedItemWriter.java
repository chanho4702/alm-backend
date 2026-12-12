package com.platform.almbackend.imports;

import com.platform.almbackend.domain.ImportOrigin;
import com.platform.almbackend.domain.Issue;
import com.platform.almbackend.domain.IssueComment;
import com.platform.almbackend.domain.IssueWatcher;
import com.platform.almbackend.domain.Worklog;
import com.platform.almbackend.imports.ImportDtos.CommentItem;
import com.platform.almbackend.imports.ImportDtos.ItemResult;
import com.platform.almbackend.imports.ImportDtos.ItemsResponse;
import com.platform.almbackend.imports.ImportDtos.Outcome;
import com.platform.almbackend.imports.ImportDtos.WorklogItem;
import com.platform.almbackend.issue.IssueLocks;
import com.platform.almbackend.repository.ImportOriginRepository;
import com.platform.almbackend.repository.IssueCommentRepository;
import com.platform.almbackend.repository.IssueRepository;
import com.platform.almbackend.repository.IssueWatcherRepository;
import com.platform.almbackend.repository.WorklogRepository;
import com.platform.common.error.NotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 가져온 댓글·작업 기록·감시자. 알림·활동·자동화를 내지 않는다(화면 경로는 {@code CollaborationService}).
 * 같은 원본 키는 한 번만 만들고, 사람이 고치거나 지운 것은 다시 가져와도 그대로 둔다.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class ImportedItemWriter {
    private static final int WORKLOG_COMMENT = 500;

    private final ImportSupport support;
    private final ImportOriginRepository origins;
    private final IssueRepository issues;
    private final IssueLocks locks;
    private final IssueCommentRepository comments;
    private final WorklogRepository worklogs;
    private final IssueWatcherRepository watchers;
    private final JdbcTemplate jdbc;

    public ItemsResponse comments(long projectId, long issueId, String source, List<CommentItem> items) {
        Issue issue = lock(projectId, issueId);
        Map<String, ImportOrigin> known = known(projectId, ImportOrigin.Kind.COMMENT, items, CommentItem::importKey);
        List<ItemResult> results = new ArrayList<>();
        for (CommentItem item : items) {
            String key = ImportSupport.requireKey(item.importKey(), "importKey");
            String body = ImportedHtml.sanitize(item.body());
            String digest = ImportedIssueWriter.digest(body);
            ImportOrigin origin = known.get(key);
            if (origin == null) {
                IssueComment saved = comments.save(IssueComment.imported(issue.getId(), item.authorId(),
                        ImportSupport.authorName(item.authorId(), item.authorName()), body,
                        ImportSupport.micros(item.createdAt()), ImportSupport.micros(item.updatedAt())));
                known.put(key, remember(projectId, source, ImportOrigin.Kind.COMMENT, key, saved.getId(), issueId, digest));
                results.add(new ItemResult(key, Outcome.CREATED, saved.getId()));
                continue;
            }
            ImportSupport.requireSameIssue(origin, issueId);
            Outcome outcome = Outcome.UNCHANGED;
            // 화면의 댓글 수정은 이슈를 잠그지 않는다 — 댓글 행을 잠그고 읽어야 그 사이 저장된 글을 덮지 않는다
            IssueComment comment = comments.findByIdForUpdate(origin.getTargetId()).orElse(null);
            if (comment == null) {
                outcome = Outcome.DELETED;
            } else if (!digest.equals(origin.getLastValues())
                    && ImportedIssueWriter.digest(comment.getBody()).equals(origin.getLastValues())) {
                comment.edit(body, ImportSupport.micros(item.updatedAt() == null ? item.createdAt() : item.updatedAt()));
                origin.remember(digest, ImportSupport.now());
                outcome = Outcome.UPDATED;
            }
            results.add(new ItemResult(key, outcome, origin.getTargetId()));
        }
        return new ItemsResponse(results);
    }

    public ItemsResponse worklogs(long projectId, long issueId, String source, List<WorklogItem> items) {
        lock(projectId, issueId);
        Map<String, ImportOrigin> known = known(projectId, ImportOrigin.Kind.WORKLOG, items, WorklogItem::importKey);
        List<ItemResult> results = new ArrayList<>();
        for (WorklogItem item : items) {
            String key = ImportSupport.requireKey(item.importKey(), "importKey");
            var hours = item.hours().setScale(2, RoundingMode.HALF_UP);
            String comment = item.comment() == null ? "" : item.comment().strip();
            if (comment.length() > WORKLOG_COMMENT) comment = comment.substring(0, WORKLOG_COMMENT);
            String value = describe(hours, item.workedOn(), comment);
            ImportOrigin origin = known.get(key);
            if (origin == null) {
                Worklog saved = worklogs.save(Worklog.of(issueId, item.authorId(), hours, comment, item.workedOn(),
                                ImportSupport.micros(item.createdAt()))
                        .withImportedAuthor(ImportSupport.authorName(item.authorId(), item.authorName())));
                known.put(key, remember(projectId, source, ImportOrigin.Kind.WORKLOG, key, saved.getId(), issueId, value));
                results.add(new ItemResult(key, Outcome.CREATED, saved.getId()));
                continue;
            }
            ImportSupport.requireSameIssue(origin, issueId);
            Outcome outcome = Outcome.UNCHANGED;
            Worklog current = worklogs.findById(origin.getTargetId()).orElse(null);
            if (current == null) {
                outcome = Outcome.DELETED;
            } else if (!value.equals(origin.getLastValues())
                    && describe(current.getHours(), current.getWorkedOn(), current.getComment()).equals(origin.getLastValues())) {
                // 작업 기록은 화면에서 고칠 수 없고 지울 수만 있다 — 읽은 뒤 지워졌으면 0행이다
                int updated = jdbc.update("update worklog set hours = ?, comment = ?, worked_on = ? where id = ?",
                        hours, comment, item.workedOn(), origin.getTargetId());
                if (updated == 1) origin.remember(value, ImportSupport.now());
                outcome = updated == 1 ? Outcome.UPDATED : Outcome.DELETED;
            }
            results.add(new ItemResult(key, outcome, origin.getTargetId()));
        }
        return new ItemsResponse(results);
    }

    /** 감시자 — 한 번 넣은 사람이 스스로 뺐으면 다시 넣지 않는다 */
    public ItemsResponse watchers(long projectId, long issueId, String source, String issueKey, List<Long> userIds) {
        lock(projectId, issueId);
        Map<Long, String> keys = new HashMap<>();
        for (Long userId : userIds) keys.put(userId, ImportSupport.requireKey(issueKey + ":w" + userId, "importKey"));
        Map<String, ImportOrigin> known = known(projectId, ImportOrigin.Kind.WATCHER, List.copyOf(keys.values()), k -> k);
        List<ItemResult> results = new ArrayList<>();
        for (Map.Entry<Long, String> entry : keys.entrySet()) {
            Outcome outcome = Outcome.UNCHANGED;
            if (!known.containsKey(entry.getValue())) {
                if (!watchers.existsByIssueIdAndUserId(issueId, entry.getKey())) {
                    watchers.save(IssueWatcher.of(issueId, entry.getKey(), ImportSupport.now()));
                    outcome = Outcome.CREATED;
                }
                remember(projectId, source, ImportOrigin.Kind.WATCHER, entry.getValue(), entry.getKey(), issueId, "{}");
            }
            results.add(new ItemResult(entry.getValue(), outcome, entry.getKey()));
        }
        return new ItemsResponse(results);
    }

    /** 이슈 행을 잠근다 — 같은 이슈의 묶음이 겹쳐 와도 원본 키 확인과 저장이 한 줄로 선다 */
    private Issue lock(long projectId, long issueId) {
        support.shareWritable(projectId);
        Issue issue = locks.lockIssue(issueId);
        if (issue.getProjectId() != projectId) throw new NotFoundException("이슈를 찾을 수 없습니다: " + issueId);
        return issue;
    }

    private <T> Map<String, ImportOrigin> known(long projectId, ImportOrigin.Kind kind, List<T> items, Function<T, String> key) {
        Map<String, ImportOrigin> byKey = new HashMap<>();
        if (items.isEmpty()) return byKey;
        for (ImportOrigin origin : origins.findByProjectIdAndKindAndImportKeyIn(projectId, kind, items.stream().map(key).toList())) {
            byKey.put(origin.getImportKey(), origin);
        }
        return byKey;
    }

    private ImportOrigin remember(long projectId, String source, ImportOrigin.Kind kind, String key, long targetId,
                                  long issueId, String value) {
        Instant now = ImportSupport.now();
        return origins.save(ImportOrigin.of(projectId, source, kind, key, targetId, issueId, value, now));
    }

    private static String describe(java.math.BigDecimal hours, java.time.LocalDate workedOn, String comment) {
        return hours.stripTrailingZeros().toPlainString() + "|" + workedOn + "|" + comment;
    }
}
