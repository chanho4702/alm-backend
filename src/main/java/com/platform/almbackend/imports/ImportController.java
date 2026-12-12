package com.platform.almbackend.imports;

import com.platform.almbackend.config.InternalApiSecurityConfig;
import com.platform.almbackend.imports.ImportDtos.AttachmentResult;
import com.platform.almbackend.imports.ImportDtos.CommentsRequest;
import com.platform.almbackend.imports.ImportDtos.CompleteRequest;
import com.platform.almbackend.imports.ImportDtos.IssueRequest;
import com.platform.almbackend.imports.ImportDtos.IssueResult;
import com.platform.almbackend.imports.ImportDtos.ItemsResponse;
import com.platform.almbackend.imports.ImportDtos.KeyCheckRequest;
import com.platform.almbackend.imports.ImportDtos.KeyCheckResponse;
import com.platform.almbackend.imports.ImportDtos.ProjectInfo;
import com.platform.almbackend.imports.ImportDtos.RelationsRequest;
import com.platform.almbackend.imports.ImportDtos.RelationsResponse;
import com.platform.almbackend.imports.ImportDtos.Stats;
import com.platform.almbackend.imports.ImportDtos.WatchersRequest;
import com.platform.almbackend.imports.ImportDtos.WorklogsRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * 이관 엔진(migration-service)만 부르는 쓰기 API. 공유 비밀({@link InternalApiSecurityConfig})이 유일한 문이고,
 * {@code X-Actor-Id}는 이관을 실행한 관리자다(감사·변경 이력의 주체). 실행해도 되는 사람인지는 엔진이 먼저 확인한다.
 */
@RestController
@RequestMapping("/internal/alm/import/projects/{projectId}")
@RequiredArgsConstructor
public class ImportController {
    private static final String ACTOR = InternalApiSecurityConfig.ACTOR_HEADER;
    /** 원본 프로젝트 — 대조 집계의 묶음 */
    private static final String SOURCE = "X-Import-Source";
    /** 원본 항목 — 멱등 키 */
    private static final String KEY = "X-Import-Key";

    private final ImportProjectService projects;
    private final ImportedIssueWriter issues;
    private final ImportedItemWriter items;
    private final ImportedAttachmentWriter attachments;

    public record AttachmentLookupRequest(
            @NotNull(message = "importKeys가 필요합니다") @Size(max = 1000, message = "한 번에 1000개까지 확인합니다") List<@NotNull(message = "빈 원본 키가 있습니다") String> importKeys) {}
    public record AttachmentLookupResponse(Map<String, AttachmentResult> items) {}

    @GetMapping
    public ProjectInfo info(@PathVariable long projectId) {
        return projects.info(projectId);
    }

    @PostMapping("/issue-keys")
    public KeyCheckResponse checkKeys(@PathVariable long projectId, @Valid @RequestBody KeyCheckRequest request) {
        return projects.checkKeys(projectId, request);
    }

    @PutMapping("/issues")
    public IssueResult issue(@PathVariable long projectId, @RequestHeader(ACTOR) String actor,
                             @RequestHeader(SOURCE) String source, @RequestHeader(KEY) String key,
                             @Valid @RequestBody IssueRequest request) {
        return issues.upsert(actor(actor), projectId, source(source), key(key), request);
    }

    @PutMapping("/issues/{issueId}/comments")
    public ItemsResponse comments(@PathVariable long projectId, @PathVariable long issueId,
                                  @RequestHeader(SOURCE) String source, @Valid @RequestBody CommentsRequest request) {
        return items.comments(projectId, issueId, source(source), request.items());
    }

    @PutMapping("/issues/{issueId}/worklogs")
    public ItemsResponse worklogs(@PathVariable long projectId, @PathVariable long issueId,
                                  @RequestHeader(SOURCE) String source, @Valid @RequestBody WorklogsRequest request) {
        return items.worklogs(projectId, issueId, source(source), request.items());
    }

    @PutMapping("/issues/{issueId}/watchers")
    public ItemsResponse watchers(@PathVariable long projectId, @PathVariable long issueId,
                                  @RequestHeader(SOURCE) String source, @RequestHeader(KEY) String key,
                                  @Valid @RequestBody WatchersRequest request) {
        return items.watchers(projectId, issueId, source(source), key(key), request.userIds());
    }

    @PostMapping("/attachments/lookup")
    public AttachmentLookupResponse lookup(@PathVariable long projectId, @Valid @RequestBody AttachmentLookupRequest request) {
        return new AttachmentLookupResponse(attachments.lookup(projectId, request.importKeys()));
    }

    /** 본문이 곧 파일이다(multipart 아님) — Content-Length와 X-Content-Sha256이 있어야 한다 */
    @PutMapping(path = "/issues/{issueId}/attachments", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public AttachmentResult attachment(@PathVariable long projectId, @PathVariable long issueId,
                                       @RequestHeader(SOURCE) String source, @RequestHeader(KEY) String key,
                                       @RequestHeader("X-Content-Sha256") String sha256,
                                       @RequestHeader("X-Filename") String filename,
                                       @RequestHeader("X-Author-Id") String authorId,
                                       @RequestHeader(name = "X-Author-Name", required = false) String authorName,
                                       @RequestHeader("X-Created-At") String createdAt,
                                       HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() < 0) throw new IllegalArgumentException("Content-Length가 필요합니다");
        if (!sha256.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("X-Content-Sha256 값이 올바르지 않습니다");
        return attachments.store(projectId, issueId, new ImportedAttachmentWriter.Upload(
                source(source), key(key), decode(filename), request.getContentLengthLong(), sha256,
                number(authorId, "X-Author-Id", 0), decode(authorName), instant(createdAt)), request.getInputStream());
    }

    @PutMapping("/relations")
    public RelationsResponse relations(@PathVariable long projectId, @RequestHeader(ACTOR) String actor,
                                       @RequestHeader(SOURCE) String source,
                                       @Valid @RequestBody RelationsRequest request) {
        return issues.relate(actor(actor), projectId, source(source), request);
    }

    @GetMapping("/stats")
    public Stats stats(@PathVariable long projectId, @RequestParam String source) {
        return projects.stats(projectId, source(source));
    }

    @PostMapping("/complete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void complete(@PathVariable long projectId, @RequestHeader(ACTOR) String actor,
                         @Valid @RequestBody CompleteRequest request) {
        projects.complete(actor(actor), projectId, request);
    }

    @ExceptionHandler(ImportRejectedException.class)
    public ResponseEntity<Map<String, String>> rejected(ImportRejectedException e) {
        return ResponseEntity.status(e.status()).body(Map.of("error", e.getMessage()));
    }

    private static long actor(String value) { return number(value, ACTOR, 1); }
    private static String source(String value) { return ImportSupport.requireKey(value, SOURCE); }
    private static String key(String value) { return ImportSupport.requireKey(value, KEY); }

    private static long number(String value, String header, long min) {
        try {
            long number = Long.parseLong(value.trim());
            if (number >= min) return number;
        } catch (NumberFormatException ignored) {
            // 아래에서 같은 문구로 거부한다
        }
        throw new IllegalArgumentException(header + " 값이 올바르지 않습니다");
    }

    /** 이름은 한글·공백이 흔해 퍼센트 인코딩(UTF-8)으로 온다 */
    private static String decode(String value) {
        if (value == null) return null;
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("헤더 값의 인코딩이 올바르지 않습니다");
        }
    }

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("X-Created-At 값이 올바르지 않습니다");
        }
    }
}
