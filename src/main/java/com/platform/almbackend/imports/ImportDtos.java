package com.platform.almbackend.imports;

import com.platform.almbackend.domain.IssueResolution;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 내부 import API의 요청·응답. 필드 이름은 fixtures/alm-import-api와 migration-service가 함께 지킨다 */
public final class ImportDtos {
    /** 본문 한 개의 상한(글자) — 화면 편집 상한(50,000)보다 넉넉하되 무한은 아니다 */
    public static final int MAX_BODY = 1_000_000;

    private ImportDtos() {}

    /** CREATED 새로 만듦 · UPDATED 바뀐 값 반영 · UNCHANGED 바뀐 것 없음 · DELETED 사람이 지워서 건드리지 않음 · ARCHIVED 보관돼 건드리지 않음 */
    public enum Outcome { CREATED, UPDATED, UNCHANGED, DELETED, ARCHIVED }

    public record NamedId(String id, String name) {}
    public record StatusInfo(String id, String name, String kind) {}
    public record LinkTypeInfo(String id, String name, String outward, String inward) {}

    /** storageFreeBytes는 알 수 없으면 null(S3) */
    public record ProjectInfo(long id, String key, String name, long issueCount, long lastIssueNumber,
                              List<NamedId> types, List<StatusInfo> statuses, Map<String, List<String>> statusIdsByType,
                              List<NamedId> priorities, List<LinkTypeInfo> linkTypes, List<String> resolutions,
                              long maxAttachmentBytes, Long storageFreeBytes) {}

    public record KeyCheckRequest(
            @NotNull(message = "numbers가 필요합니다") @Size(max = 1000, message = "한 번에 1000개까지 확인합니다") List<@NotNull(message = "빈 번호가 있습니다") Long> numbers,
            @NotNull(message = "importKeys가 필요합니다") @Size(max = 1000, message = "한 번에 1000개까지 확인합니다") List<@NotNull(message = "빈 원본 키가 있습니다") String> importKeys) {}
    /** importKey는 이관으로 생긴 이슈일 때만 있다 */
    public record Taken(long number, String key, String importKey) {}
    public record Imported(String importKey, long issueId) {}
    public record KeyCheckResponse(List<Taken> taken, List<Imported> imported) {}

    public record FixVersion(@NotBlank(message = "버전 이름이 필요합니다") String name, boolean released, boolean archived,
                             LocalDate releaseDate) {}

    /** description이 null이면 설명을 건드리지 않는다 — 첨부 주소가 정해지기 전의 첫 요청이 이렇게 온다 */
    public record IssueRequest(
            @NotNull(message = "이슈 번호가 필요합니다") @Min(value = 1, message = "이슈 번호는 1 이상이어야 합니다")
            @Max(value = 999_999_999, message = "이슈 번호가 너무 큽니다") Long number,
            @NotBlank(message = "이슈 제목이 필요합니다") @Size(max = 300, message = "이슈 제목은 300자 이하여야 합니다") String title,
            @Size(max = MAX_BODY, message = "이슈 설명이 너무 깁니다") String description,
            @NotBlank(message = "이슈 타입이 필요합니다") String type,
            @NotBlank(message = "상태가 필요합니다") String status,
            @NotBlank(message = "우선순위가 필요합니다") String priority,
            Long assigneeId,
            @NotNull(message = "보고자가 필요합니다") @Min(value = 0, message = "보고자 id가 올바르지 않습니다") Long reporterId,
            String reporterName,
            @Size(max = 1000, message = "원본 주소가 너무 깁니다") String sourceUrl,
            LocalDate dueDate,
            @DecimalMin(value = "0", message = "예상 시간은 0보다 커야 합니다")
            @DecimalMax(value = "99999999", message = "예상 시간이 너무 큽니다") BigDecimal estimateHours,
            @Size(max = 50, message = "라벨은 50개까지입니다") List<@NotBlank @Size(max = 80, message = "라벨은 80자 이하여야 합니다") String> labels,
            IssueResolution resolution,
            Instant resolvedAt,
            @Size(max = 100, message = "컴포넌트가 너무 많습니다") List<@NotBlank @Size(max = 80, message = "컴포넌트 이름은 80자 이하여야 합니다") String> components,
            @Valid FixVersion fixVersion,
            @NotNull(message = "생성 시각이 필요합니다") Instant createdAt,
            @NotNull(message = "수정 시각이 필요합니다") Instant updatedAt) {}

    /** keptFields — 원본도 바뀌었지만 우리 쪽에서 사람이 고쳐 그대로 둔 필드 */
    public record IssueResult(Outcome outcome, long issueId, String key, List<String> keptFields) {}

    public record CommentItem(
            @NotBlank(message = "importKey가 필요합니다") @Size(max = 200, message = "importKey가 너무 깁니다") String importKey,
            @NotNull(message = "작성자가 필요합니다") @Min(value = 0, message = "작성자 id가 올바르지 않습니다") Long authorId,
            String authorName,
            @NotNull(message = "댓글 본문이 필요합니다") @Size(max = MAX_BODY, message = "댓글이 너무 깁니다") String body,
            @NotNull(message = "작성 시각이 필요합니다") Instant createdAt,
            Instant updatedAt) {}
    public record CommentsRequest(
            @NotNull(message = "items가 필요합니다") @Size(max = 100, message = "한 번에 100개까지 보냅니다") List<@NotNull(message = "빈 항목이 있습니다") @Valid CommentItem> items) {}

    public record WorklogItem(
            @NotBlank(message = "importKey가 필요합니다") @Size(max = 200, message = "importKey가 너무 깁니다") String importKey,
            @NotNull(message = "작성자가 필요합니다") @Min(value = 0, message = "작성자 id가 올바르지 않습니다") Long authorId,
            String authorName,
            @NotNull(message = "시간이 필요합니다") @DecimalMin(value = "0.01", message = "시간은 0보다 커야 합니다")
            @DecimalMax(value = "999999.99", message = "시간이 너무 큽니다") BigDecimal hours,
            String comment,
            @NotNull(message = "작업일이 필요합니다") LocalDate workedOn,
            @NotNull(message = "기록 시각이 필요합니다") Instant createdAt) {}
    public record WorklogsRequest(
            @NotNull(message = "items가 필요합니다") @Size(max = 100, message = "한 번에 100개까지 보냅니다") List<@NotNull(message = "빈 항목이 있습니다") @Valid WorklogItem> items) {}

    public record ItemResult(String importKey, Outcome outcome, long targetId) {}
    public record ItemsResponse(List<ItemResult> items) {}

    public record WatchersRequest(
            @NotNull(message = "userIds가 필요합니다") @Size(max = 1000, message = "감시자가 너무 많습니다")
            List<@NotNull @Min(value = 1, message = "감시자 id가 올바르지 않습니다") Long> userIds) {}

    /** inlineImage — 본문에 그림으로 넣어도 되는 형식인가 */
    public record AttachmentResult(Outcome outcome, long attachmentId, String filename, String contentType, long sizeBytes,
                                   String sha256, boolean inlineImage) {}

    public record ParentItem(@NotBlank(message = "childKey가 필요합니다") String childKey,
                             @NotBlank(message = "parentKey가 필요합니다") String parentKey) {}
    public record LinkItem(
            @NotBlank(message = "importKey가 필요합니다") @Size(max = 200, message = "importKey가 너무 깁니다") String importKey,
            @NotBlank(message = "sourceKey가 필요합니다") String sourceKey,
            @NotBlank(message = "targetKey가 필요합니다") String targetKey,
            @NotBlank(message = "링크 종류가 필요합니다") String type) {}
    public record RelationsRequest(
            @NotNull(message = "parents가 필요합니다") @Size(max = 500, message = "한 번에 500개까지 보냅니다") List<@NotNull(message = "빈 항목이 있습니다") @Valid ParentItem> parents,
            @NotNull(message = "links가 필요합니다") @Size(max = 500, message = "한 번에 500개까지 보냅니다") List<@NotNull(message = "빈 항목이 있습니다") @Valid LinkItem> links) {}

    /** MISSING 한쪽이 아직 없음 · REJECTED 순환처럼 규칙에 걸림 · KEPT 사람이 고쳐 그대로 둠 · DELETED 사람이 지움 */
    public enum RelationOutcome { CREATED, UNCHANGED, MISSING, REJECTED, KEPT, DELETED }
    public record ParentResult(String childKey, RelationOutcome outcome) {}
    public record LinkResult(String importKey, RelationOutcome outcome) {}
    public record RelationsResponse(List<ParentResult> parents, List<LinkResult> links) {}

    /** 가져온 뒤 사라진 것(사람이 지운 것)의 수 */
    public record Missing(long issues, long comments, long attachments) {}
    public record Stats(long issues, long comments, long attachments, long attachmentBytes, long worklogs, long links,
                        long watchers, Missing missing) {}

    public record CompleteRequest(
            @NotBlank(message = "runId가 필요합니다") @Size(max = 50, message = "runId가 너무 깁니다") String runId,
            long issues, long comments, long attachments, long failed) {}
}
