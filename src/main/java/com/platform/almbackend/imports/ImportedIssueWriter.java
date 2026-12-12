package com.platform.almbackend.imports;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.almbackend.collab.IssueActivityService;
import com.platform.almbackend.domain.Component;
import com.platform.almbackend.domain.ImportOrigin;
import com.platform.almbackend.domain.Issue;
import com.platform.almbackend.domain.IssueLink;
import com.platform.almbackend.domain.IssueResolution;
import com.platform.almbackend.domain.LinkTypeDef;
import com.platform.almbackend.domain.Project;
import com.platform.almbackend.domain.ProjectVersion;
import com.platform.almbackend.history.IssueChangeLogService;
import com.platform.almbackend.imports.ImportDtos.IssueRequest;
import com.platform.almbackend.imports.ImportDtos.IssueResult;
import com.platform.almbackend.imports.ImportDtos.LinkItem;
import com.platform.almbackend.imports.ImportDtos.LinkResult;
import com.platform.almbackend.imports.ImportDtos.Outcome;
import com.platform.almbackend.imports.ImportDtos.ParentItem;
import com.platform.almbackend.imports.ImportDtos.ParentResult;
import com.platform.almbackend.imports.ImportDtos.RelationOutcome;
import com.platform.almbackend.imports.ImportDtos.RelationsRequest;
import com.platform.almbackend.imports.ImportDtos.RelationsResponse;
import com.platform.almbackend.issue.IssueLocks;
import com.platform.almbackend.repository.ComponentRepository;
import com.platform.almbackend.repository.ImportOriginRepository;
import com.platform.almbackend.repository.IssueLinkRepository;
import com.platform.almbackend.repository.IssueRepository;
import com.platform.almbackend.repository.LinkTypeDefRepository;
import com.platform.almbackend.repository.ProjectVersionRepository;
import com.platform.almbackend.settings.SchemeService;
import com.platform.almbackend.settings.SettingsBody;
import com.platform.common.error.ConflictException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 가져온 이슈 쓰기. 화면의 생성·수정 경로({@code IssueService})를 타지 않는다 — 그쪽은 필수 필드·전환 규칙을 검사하고
 * 알림·메일·이벤트·자동화를 낸다. 여기서는 값이 <b>실재하는지</b>(타입·상태·우선순위)만 보고 아무것도 발화하지 않는다.
 *
 * <p>다시 가져올 때는 필드마다 셋을 견준다: 원본의 새 값, 지금 값, 마지막에 가져온 값. 지금 값이 마지막에 가져온 값과 다르면
 * 사람이 고친 것이므로 그대로 둔다.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class ImportedIssueWriter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final BigDecimal MIN_HOURS = new BigDecimal("0.01");
    private static final String PARENT = "parentId";
    private static final String TYPE = "type";
    private static final String STATUS = "status";
    private static final String DESCRIPTION = "description";

    private final ImportSupport support;
    private final ImportOriginRepository origins;
    private final IssueRepository issues;
    private final IssueLocks locks;
    private final SchemeService schemes;
    private final ComponentRepository components;
    private final ProjectVersionRepository versions;
    private final IssueLinkRepository links;
    private final LinkTypeDefRepository linkTypes;
    private final IssueChangeLogService changeLog;
    private final IssueActivityService activity;
    private final JdbcTemplate jdbc;

    public IssueResult upsert(long actorId, long projectId, String source, String importKey, IssueRequest request) {
        support.requireWritable(projectId);
        // 프로젝트 행 잠금 — 번호·정렬 순서와 "같은 원본 키가 동시에 두 번"을 한 줄로 세운다
        Project project = locks.lockProject(projectId);
        Optional<ImportOrigin> known =
                origins.findByProjectIdAndKindAndImportKey(projectId, ImportOrigin.Kind.ISSUE, importKey);
        return known.isPresent()
                ? update(actorId, project, known.get(), request)
                : create(actorId, project, source, importKey, request);
    }

    private IssueResult create(long actorId, Project project, String source, String importKey, IssueRequest request) {
        long projectId = project.getId();
        String key = project.getKey() + "-" + request.number();
        if (issues.existsKeyIncludingArchived(key)) throw new ConflictException("이미 있는 이슈 키입니다: " + key);
        Values next = values(projectId, request);
        schemes.assertTypeEnabled(projectId, next.type);
        SchemeService.assertValidStatus(schemes.body(projectId), next.type, next.status);
        schemes.resolvePriority(projectId, next.priority);
        project.reserveIssueNumber(request.number());

        String description = request.description() == null ? "" : ImportedHtml.sanitize(request.description());
        Issue issue = Issue.of(projectId, request.number(), key, next.title, description, next.type, next.status,
                next.priority, next.assigneeId, request.reporterId(), null, null, next.dueDate, next.estimateHours,
                next.labels, issues.findMaxSortOrderByProjectId(projectId) + 1);
        issue.markImported(ImportSupport.authorName(request.reporterId(), request.reporterName()), request.sourceUrl());
        issue.changeResolution(next.resolution);
        issue.replaceComponents(next.componentIds);
        issue.assignFixVersion(next.fixVersionId);
        issues.saveAndFlush(issue);

        Instant now = ImportSupport.now();
        changeLog.recordCreated(actorId, issue);
        activity.record(issue.getId(), actorId, "imported", "외부에서 가져옴: " + key, now);
        Map<String, String> remembered = next.canonical();
        if (request.description() != null) remembered.put(DESCRIPTION, digest(description));
        origins.saveAndFlush(ImportOrigin.of(projectId, source, ImportOrigin.Kind.ISSUE, importKey,
                issue.getId(), issue.getId(), write(remembered), now));
        // 원본 시각 보존 — @CreationTimestamp·@UpdateTimestamp가 넣은 값을 flush 뒤에 되돌린다
        jdbc.update("update issue set created_at = ?, updated_at = ?, resolved_at = ? where id = ?",
                ImportSupport.timestamp(request.createdAt()), ImportSupport.timestamp(request.updatedAt()),
                resolvedAt(issue.getResolution(), request), issue.getId());
        return new IssueResult(Outcome.CREATED, issue.getId(), key, List.of());
    }

    private IssueResult update(long actorId, Project project, ImportOrigin origin, IssueRequest request) {
        long projectId = project.getId();
        long issueId = origin.getTargetId();
        if (issues.findById(issueId).isEmpty()) {
            boolean archived = issues.findArchivedById(issueId).isPresent();
            return new IssueResult(archived ? Outcome.ARCHIVED : Outcome.DELETED, issueId,
                    project.getKey() + "-" + request.number(), List.of());
        }
        Issue issue = locks.lockIssue(issueId);
        Instant previousUpdatedAt = issue.getUpdatedAt();
        Instant previousResolvedAt = issue.getResolvedAt();
        String previousStatus = issue.getStatus();
        Map<String, String> base = read(origin.getLastValues());
        Map<String, String> current = Values.of(issue).canonical();
        Values next = values(projectId, request);
        Map<String, String> incoming = next.canonical();
        String description = request.description() == null ? null : ImportedHtml.sanitize(request.description());
        if (description != null) {
            incoming.put(DESCRIPTION, digest(description));
            current.put(DESCRIPTION, digest(issue.getDescription()));
            // 첫 요청에는 설명이 없었다 — 그때 저장한 빈 설명이 "마지막에 가져온 값"이다
            base.putIfAbsent(DESCRIPTION, digest(""));
        }

        Set<String> apply = new LinkedHashSet<>();
        List<String> kept = new ArrayList<>();
        for (Map.Entry<String, String> field : incoming.entrySet()) {
            String name = field.getKey();
            String now = current.get(name);
            if (Objects.equals(field.getValue(), now)) {
                base.put(name, now);
            } else if (Objects.equals(now, base.get(name))) {
                apply.add(name);
            } else if (!Objects.equals(field.getValue(), base.get(name))) {
                kept.add(name);
            }
        }
        checkWorkflow(projectId, issue, next, apply, kept);
        if (apply.contains("priority")) schemes.resolvePriority(projectId, next.priority);
        if (!apply.isEmpty()) {
            write(actorId, issue, next, description, apply, previousStatus);
            for (String name : apply) base.put(name, incoming.get(name));
        }
        origin.remember(write(base), ImportSupport.now());
        origins.saveAndFlush(origin);
        if (!apply.isEmpty()) {
            Instant updatedAt = previousUpdatedAt.isAfter(request.updatedAt()) ? previousUpdatedAt : request.updatedAt();
            jdbc.update("update issue set updated_at = ?, resolved_at = ? where id = ?", ImportSupport.timestamp(updatedAt),
                    apply.contains(STATUS) ? resolvedAt(issue.getResolution(), request)
                            : ImportSupport.timestamp(previousResolvedAt), issueId);
        }
        return new IssueResult(apply.isEmpty() ? Outcome.UNCHANGED : Outcome.UPDATED, issueId, issue.getKey(), kept);
    }

    /** 타입과 상태는 함께 맞아야 한다 — 한쪽만 사람이 고쳐 짝이 깨지면 둘 다 그대로 두고, 아니면 없는 값이라 거부한다 */
    private void checkWorkflow(long projectId, Issue issue, Values next, Set<String> apply, List<String> kept) {
        if (!apply.contains(TYPE) && !apply.contains(STATUS)) return;
        String type = apply.contains(TYPE) ? next.type : issue.getType();
        String status = apply.contains(STATUS) ? next.status : issue.getStatus();
        SettingsBody body = schemes.body(projectId);
        boolean editedHere = kept.contains(TYPE) || kept.contains(STATUS)
                || !apply.contains(TYPE) && !type.equals(next.type) || !apply.contains(STATUS) && !status.equals(next.status);
        if (editedHere && !body.workflowFor(type).has(status)) {
            for (String name : List.of(TYPE, STATUS)) {
                if (apply.remove(name)) kept.add(name);
            }
            return;
        }
        if (apply.contains(TYPE)) schemes.assertTypeEnabled(projectId, type);
        SchemeService.assertValidStatus(body, type, status);
    }

    private void write(long actorId, Issue issue, Values next, String description, Set<String> apply, String previousStatus) {
        boolean workflow = apply.contains(STATUS);
        issue.edit(
                apply.contains("title") ? next.title : issue.getTitle(),
                apply.contains(DESCRIPTION) ? description : issue.getDescription(),
                apply.contains(TYPE) ? next.type : issue.getType(),
                workflow ? next.status : issue.getStatus(),
                apply.contains("priority") ? next.priority : issue.getPriority(),
                apply.contains("assigneeId") ? next.assigneeId : issue.getAssigneeId(),
                issue.getParentId(), issue.getSprintId(),
                apply.contains("dueDate") ? next.dueDate : issue.getDueDate(),
                apply.contains("estimateHours") ? next.estimateHours : issue.getEstimateHours(),
                workflow ? next.resolution : issue.getResolution(),
                apply.contains("fixVersionId") ? next.fixVersionId : issue.getFixVersionId(),
                apply.contains("labels") ? next.labels : List.copyOf(issue.getLabels()),
                issue.getSortOrder());
        if (apply.contains("componentIds")) issue.replaceComponents(next.componentIds);
        issues.saveAndFlush(issue);
        if (workflow) changeLog.recordChanges(actorId, issue, previousStatus, issue.getSprintId());
    }

    // ── 상위 이슈·링크 ──

    /** 모든 이슈를 만든 뒤에 잇는다 — 원본에서 온 순서와 무관하게 */
    public RelationsResponse relate(long projectId, String source, RelationsRequest request) {
        support.requireWritable(projectId);
        locks.lockProject(projectId);
        List<ParentResult> parents = new ArrayList<>();
        for (ParentItem item : request.parents()) {
            parents.add(new ParentResult(item.childKey(), parent(projectId, item)));
        }
        List<LinkResult> linked = new ArrayList<>();
        for (LinkItem item : request.links()) {
            linked.add(new LinkResult(item.importKey(), link(projectId, source, item)));
        }
        return new RelationsResponse(parents, linked);
    }

    private RelationOutcome parent(long projectId, ParentItem item) {
        Optional<ImportOrigin> child =
                origins.findByProjectIdAndKindAndImportKey(projectId, ImportOrigin.Kind.ISSUE, item.childKey());
        Optional<ImportOrigin> parent =
                origins.findByProjectIdAndKindAndImportKey(projectId, ImportOrigin.Kind.ISSUE, item.parentKey());
        if (child.isEmpty() || parent.isEmpty()) return RelationOutcome.MISSING;
        Optional<Issue> childIssue = issues.findById(child.get().getTargetId());
        Optional<Issue> parentIssue = issues.findById(parent.get().getTargetId());
        if (childIssue.isEmpty() || parentIssue.isEmpty()) return RelationOutcome.DELETED;
        long issueId = childIssue.get().getId();
        long parentId = parentIssue.get().getId();
        Long current = childIssue.get().getParentId();
        Map<String, String> base = read(child.get().getLastValues());
        RelationOutcome outcome = RelationOutcome.UNCHANGED;
        if (!Objects.equals(current, parentId)) {
            // 마지막에 이은 상위와 다르면 사람이 옮긴 것이다
            if (!String.valueOf(current).equals(base.getOrDefault(PARENT, "null"))) return RelationOutcome.KEPT;
            if (issueId == parentId || issues.ancestorChainCheck(parentId, issueId) != 0) return RelationOutcome.REJECTED;
            // 열려 있던 편집 폼이 낡은 값을 되돌리지 않게 version은 올리되, 원본 수정 시각은 건드리지 않는다
            jdbc.update("update issue set parent_id = ?, version = version + 1 where id = ?", parentId, issueId);
            outcome = RelationOutcome.CREATED;
        }
        base.put(PARENT, String.valueOf(parentId));
        child.get().remember(write(base), ImportSupport.now());
        origins.saveAndFlush(child.get());
        return outcome;
    }

    private RelationOutcome link(long projectId, String source, LinkItem item) {
        Optional<ImportOrigin> known =
                origins.findByProjectIdAndKindAndImportKey(projectId, ImportOrigin.Kind.LINK, item.importKey());
        if (known.isPresent()) {
            return links.existsById(known.get().getTargetId()) ? RelationOutcome.UNCHANGED : RelationOutcome.DELETED;
        }
        LinkTypeDef type = linkTypes.findById(item.type())
                .orElseThrow(() -> new IllegalArgumentException("없는 링크 종류입니다: " + item.type()));
        Long from = linkedIssue(projectId, item.sourceKey());
        Long to = linkedIssue(projectId, item.targetKey());
        if (from == null || to == null) return RelationOutcome.MISSING;
        if (from.equals(to)) return RelationOutcome.REJECTED;
        Optional<IssueLink> existing = links.findBySourceIdOrTargetId(from, from).stream()
                .filter(l -> l.getType().equals(type.getId()))
                .filter(l -> l.getSourceId().equals(from) && l.getTargetId().equals(to)
                        || type.isSymmetric() && l.getSourceId().equals(to) && l.getTargetId().equals(from))
                .findFirst();
        IssueLink link = existing.orElseGet(() -> links.saveAndFlush(IssueLink.of(from, to, type.getId())));
        origins.saveAndFlush(ImportOrigin.of(projectId, source, ImportOrigin.Kind.LINK, item.importKey(),
                link.getId(), from, "{}", ImportSupport.now()));
        return existing.isEmpty() ? RelationOutcome.CREATED : RelationOutcome.UNCHANGED;
    }

    /** 같은 프로젝트로 온 이슈가 먼저다. 다른 프로젝트로 온 이슈는 하나로 정해질 때만 잇는다 */
    private Long linkedIssue(long projectId, String importKey) {
        List<ImportOrigin> found = origins.findByKindAndImportKeyIn(ImportOrigin.Kind.ISSUE, List.of(importKey));
        ImportOrigin origin = found.stream().filter(o -> o.getProjectId() == projectId).findFirst()
                .orElse(found.size() == 1 ? found.get(0) : null);
        return origin == null || issues.findById(origin.getTargetId()).isEmpty() ? null : origin.getTargetId();
    }

    // ── 값 풀기 ──

    private Values values(long projectId, IssueRequest request) {
        Values v = new Values();
        v.title = request.title().strip();
        v.type = request.type();
        v.status = request.status();
        v.priority = request.priority();
        v.assigneeId = request.assigneeId();
        v.dueDate = request.dueDate();
        // DB는 0보다 큰 값만 받는다 — 0시간은 "예상 없음", 30초 같은 아주 작은 값은 최소 단위로
        v.estimateHours = request.estimateHours() == null || request.estimateHours().signum() == 0 ? null
                : request.estimateHours().setScale(2, RoundingMode.HALF_UP).max(MIN_HOURS);
        v.labels = request.labels() == null ? List.of()
                : new ArrayList<>(new LinkedHashSet<>(request.labels().stream().map(String::strip).toList()));
        // 해결 규칙은 화면과 같다: 완료 상태에는 반드시 있고, 완료가 아니면 없다
        boolean complete = SchemeService.isComplete(schemes.body(projectId), v.status);
        v.resolution = !complete ? null : request.resolution() == null ? IssueResolution.DONE : request.resolution();
        v.componentIds = componentIds(projectId, request.components());
        v.fixVersionId = fixVersionId(projectId, request.fixVersion());
        return v;
    }

    /** 이름으로 찾고 없으면 만든다 — 이름은 프로젝트 안에서 유일하다 */
    private List<Long> componentIds(long projectId, List<String> names) {
        if (names == null || names.isEmpty()) return List.of();
        Map<String, Long> byName = new HashMap<>();
        for (Component c : components.findByProjectIdOrderByNameAsc(projectId)) {
            byName.putIfAbsent(c.getName().toLowerCase(Locale.ROOT), c.getId());
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (String raw : names) {
            String name = raw.strip();
            ids.add(byName.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> components.saveAndFlush(
                    Component.of(projectId, name, "", null, null, ImportSupport.now())).getId()));
        }
        return new ArrayList<>(ids);
    }

    private Long fixVersionId(long projectId, ImportDtos.FixVersion version) {
        if (version == null) return null;
        String raw = version.name().strip();
        String name = raw.length() > 120 ? raw.substring(0, 120) : raw;
        for (ProjectVersion existing : versions.findByProjectIdOrderByCreatedAtAscIdAsc(projectId)) {
            if (existing.getName().equalsIgnoreCase(name)) return existing.getId();
        }
        ProjectVersion created = ProjectVersion.of(projectId, name, null, null, version.releaseDate());
        if (version.released()) {
            created.release(version.releaseDate() == null ? ImportSupport.now()
                    : version.releaseDate().atStartOfDay(ZoneOffset.UTC).toInstant());
        }
        if (version.archived()) created.archive();
        return versions.saveAndFlush(created).getId();
    }

    private static Timestamp resolvedAt(IssueResolution resolution, IssueRequest request) {
        if (resolution == null) return null;
        return ImportSupport.timestamp(request.resolvedAt() == null ? request.updatedAt() : request.resolvedAt());
    }

    static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String write(Map<String, String> values) {
        try {
            return JSON.writeValueAsString(values);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> read(String json) {
        try {
            return new LinkedHashMap<>(JSON.readValue(json, new TypeReference<Map<String, String>>() {}));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("가져오기 기록을 읽지 못했습니다", e);
        }
    }

    /** 견줄 수 있는 모양의 필드 값 — 상태와 해결은 한 몸이라 같이 움직인다 */
    private static final class Values {
        String title;
        String type;
        String status;
        String priority;
        Long assigneeId;
        LocalDate dueDate;
        BigDecimal estimateHours;
        List<String> labels;
        IssueResolution resolution;
        List<Long> componentIds;
        Long fixVersionId;

        static Values of(Issue issue) {
            Values v = new Values();
            v.title = issue.getTitle();
            v.type = issue.getType();
            v.status = issue.getStatus();
            v.priority = issue.getPriority();
            v.assigneeId = issue.getAssigneeId();
            v.dueDate = issue.getDueDate();
            v.estimateHours = issue.getEstimateHours();
            v.labels = List.copyOf(issue.getLabels());
            v.resolution = issue.getResolution();
            v.componentIds = List.copyOf(issue.getComponentIds());
            v.fixVersionId = issue.getFixVersionId();
            return v;
        }

        Map<String, String> canonical() {
            Map<String, String> map = new LinkedHashMap<>();
            map.put("title", title);
            map.put(TYPE, type);
            map.put(STATUS, status + "|" + resolution);
            map.put("priority", priority);
            map.put("assigneeId", String.valueOf(assigneeId));
            map.put("dueDate", String.valueOf(dueDate));
            map.put("estimateHours", estimateHours == null ? "null" : estimateHours.stripTrailingZeros().toPlainString());
            map.put("labels", String.join("\n", labels));
            map.put("componentIds", componentIds.stream().sorted().toList().toString());
            map.put("fixVersionId", String.valueOf(fixVersionId));
            return map;
        }
    }
}
