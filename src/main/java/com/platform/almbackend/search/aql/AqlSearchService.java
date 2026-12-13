package com.platform.almbackend.search.aql;

import com.platform.almbackend.domain.IssueResolution;
import com.platform.almbackend.domain.IssueTypeDef;
import com.platform.almbackend.domain.PriorityDef;
import com.platform.almbackend.domain.Project;
import com.platform.almbackend.issue.IssueResponses;
import com.platform.almbackend.issue.TwoCharSearch;
import com.platform.almbackend.domain.StatusCategory;
import com.platform.almbackend.domain.StatusDef;
import com.platform.almbackend.permission.AccessScope;
import com.platform.almbackend.permission.PermissionClient;
import com.platform.almbackend.repository.ProjectRepository;
import com.platform.almbackend.search.aql.dto.AqlDtos.Candidate;
import com.platform.almbackend.search.aql.dto.AqlDtos.FieldInfo;
import com.platform.almbackend.search.aql.dto.AqlDtos.FieldsResponse;
import com.platform.almbackend.search.aql.dto.AqlDtos.FunctionInfo;
import com.platform.almbackend.search.aql.dto.AqlDtos.QueryResponse;
import com.platform.almbackend.search.aql.dto.AqlDtos.ValidateResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * AQL 실행 — 파싱 → 해석 → Specification → 페이지. 결과는 기존 검색과 같은 이슈 shape이라
 * 프론트 어댑터가 하나로 끝난다.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AqlSearchService {

    private static final int MAX_SIZE = 200;
    private static final int DEFAULT_SIZE = 50;

    private final AqlIssueRowRepository rows;
    private final AqlResolver resolver;
    private final PermissionClient permissions;
    private final ProjectRepository projects;
    private final IssueResponses responses;
    private final TwoCharSearch twoChar;

    public QueryResponse query(long userId, String aql, Integer page, Integer size) {
        int safeSize = Math.max(1, Math.min(size == null ? DEFAULT_SIZE : size, MAX_SIZE));
        int safePage = Math.max(0, page == null ? 0 : page);
        String text = aql == null ? "" : aql;

        AqlAst.Query parsed = AqlParser.parse(text);
        AqlValidation.check(parsed);

        List<Long> scopeIds = scope(userId);
        // 볼 수 있는 프로젝트가 하나도 없으면 질의를 돌릴 필요가 없다
        if (scopeIds != null && scopeIds.isEmpty()) {
            return QueryResponse.of(List.of(), safePage, safeSize, 0, text);
        }
        AqlResolver.Session session = resolver.open(userId, scopeIds);
        // 휴지통 프로젝트는 grant가 남아 있어도 결과에서 뺀다(감사 A-02)
        List<Long> trashed = scopeIds == null ? projects.findTrashedIds() : List.of();
        Specification<AqlIssueRow> spec = new AqlSpecification(session, scopeIds, trashed, twoChar).build(parsed);
        Page<AqlIssueRow> result = rows.findAll(spec, PageRequest.of(safePage, safeSize));
        return QueryResponse.of(
                responses.map(result.getContent(), AqlIssueRow::getId,
                        (row, c) -> row.toResponse(c.labels(), c.componentIds())),
                safePage, safeSize, result.getTotalElements(), text);
    }

    /**
     * 한 프로젝트 안에서 AQL에 맞는 이슈 id — 자동화 조건·예약 대상이 쓴다. 범위는 {@code userId}(규칙의 실행 주체)가
     * 볼 수 있는 프로젝트와 {@code projectId}의 교집합이라, 실행 주체가 권한을 잃으면 아무것도 맞지 않는다.
     * {@code onlyIssueId}를 주면 그 이슈 하나가 맞는지만 본다. 정렬은 질의의 ORDER BY(없으면 최근 수정 순)를 따른다.
     */
    public List<Long> matchingIssueIds(long userId, long projectId, String aql, Long onlyIssueId, int limit) {
        Specification<AqlIssueRow> spec = matchingSpec(userId, projectId, aql);
        if (spec == null) return List.of();
        if (onlyIssueId != null) spec = spec.and((root, query, cb) -> cb.equal(root.get("id"), onlyIssueId));
        return rows.findAll(spec, PageRequest.of(0, Math.max(1, Math.min(limit, MAX_SIZE)))).getContent().stream()
                .map(AqlIssueRow::getId)
                .toList();
    }

    /**
     * 예약 자동화용 — 조건에 맞는 이슈를 <b>id 오름차순</b>으로 {@code afterId} 다음부터 최대 {@code limit}개. 질의의 ORDER BY는
     * 무시한다(커서가 이어지려면 정렬 키가 고정돼야 한다). {@code afterId}가 null이면 처음부터.
     */
    public List<Long> matchingIssueIdsAfter(long userId, long projectId, String aql, Long afterId, int limit) {
        Specification<AqlIssueRow> spec = matchingSpec(userId, projectId, aql);
        if (spec == null) return List.of();
        if (afterId != null) spec = spec.and((root, query, cb) -> cb.greaterThan(root.get("id"), afterId));
        return rows.findAll(spec, PageRequest.of(0, Math.max(1, Math.min(limit, MAX_SIZE)), Sort.by("id").ascending()))
                .getContent().stream()
                .map(AqlIssueRow::getId)
                .toList();
    }

    /** 볼 수 없거나 휴지통 프로젝트면 null */
    private Specification<AqlIssueRow> matchingSpec(long userId, long projectId, String aql) {
        AqlAst.Query parsed = AqlParser.parse(aql == null ? "" : aql);
        AqlValidation.check(parsed);
        List<Long> scopeIds = scope(userId);
        if (scopeIds != null && !scopeIds.contains(projectId)) return null;
        if (projects.findTrashedIds().contains(projectId)) return null;
        List<Long> only = List.of(projectId);
        AqlResolver.Session session = resolver.open(userId, only);
        return new AqlSpecification(session, only, List.of(), twoChar).build(parsed);
    }

    /** 문법·필드·연산자만 본다 — 값이 실재하는지는 실행할 때 확인한다 */
    public ValidateResponse validate(String aql) {
        try {
            AqlAst.Query parsed = AqlParser.parse(aql == null ? "" : aql);
            Set<String> fields = AqlValidation.check(parsed);
            return new ValidateResponse(true, null, null, null, List.copyOf(fields), AqlJson.query(parsed));
        } catch (AqlException e) {
            return new ValidateResponse(false, e.getMessage(), e.position(),
                    e.expected().isEmpty() ? null : e.expected(), null, null);
        }
    }

    /** 자동완성 사전 — 값 후보는 볼 수 있는 범위 안에서만 준다 */
    public FieldsResponse fields(long userId) {
        AqlResolver.Session session = resolver.open(userId, scope(userId));
        List<FieldInfo> infos = new ArrayList<>();
        for (AqlFields.Field field : AqlFields.all()) {
            if (!field.supported()) continue;
            infos.add(new FieldInfo(field.name(), field.aliases(), field.kind().name(), field.operators(),
                    field.sortable(), field.emptyAllowed(), candidates(field, session, userId)));
        }
        return new FieldsResponse(infos, functions(), List.of(
                "AND", "OR", "NOT", "IN", "NOT IN", "IS", "IS NOT", "EMPTY", "ORDER BY", "ASC", "DESC"));
    }

    private List<Candidate> candidates(AqlFields.Field field, AqlResolver.Session session, long userId) {
        return switch (field.name()) {
            case "status" -> session.statusDefs().stream()
                    .map(def -> new Candidate(def.getId(), def.getName())).toList();
            case "statusCategory" -> session.categories().stream()
                    .map(category -> new Candidate(category.getKind(), category.getName())).toList();
            case "type" -> session.typeDefs().stream()
                    .map(def -> new Candidate(def.getId(), def.getName())).toList();
            case "priority" -> session.priorityDefs().stream()
                    .map(def -> new Candidate(def.getId(), def.getName())).toList();
            case "resolution" -> List.of(
                    new Candidate(IssueResolution.DONE.name(), "완료"),
                    new Candidate(IssueResolution.WONT_DO.name(), "하지 않음"),
                    new Candidate(IssueResolution.DUPLICATE.name(), "중복"),
                    new Candidate(IssueResolution.CANNOT_REPRODUCE.name(), "재현 불가"));
            case "project" -> visibleProjects(userId).stream()
                    .map(project -> new Candidate(project.getKey(), project.getName())).toList();
            case "archived" -> List.of(new Candidate("false", "활성"), new Candidate("true", "보관됨"));
            case "flagged" -> List.of(new Candidate("true", "막힘"), new Candidate("false", "막힘 아님"));
            case "triage" -> List.of(new Candidate("true", "트리아지 대기"), new Candidate("false", "워크플로 안"));
            case "hasCommits" -> List.of(new Candidate("true", "커밋 있음"), new Candidate("false", "커밋 없음"));
            default -> List.of();
        };
    }

    private List<Project> visibleProjects(long userId) {
        AccessScope accessScope = permissions.accessibleProjects(userId);
        return accessScope.all()
                ? projects.findAllByOrderByNameAsc()
                : projects.findAllByIdInOrderByNameAsc(accessScope.projectIds());
    }

    private static List<FunctionInfo> functions() {
        return List.of(
                new FunctionInfo("currentUser", "currentUser()", List.of("assignee", "reporter"),
                        "지금 로그인한 사람"),
                new FunctionInfo("openSprints", "openSprints()", List.of("sprint"),
                        "진행 중인 스프린트 전부"),
                new FunctionInfo("now", "now()", dateFields(), "지금"),
                new FunctionInfo("startOfDay", "startOfDay(-1)", dateFields(), "그 날 0시(인자는 일 단위 이동)"),
                new FunctionInfo("endOfDay", "endOfDay()", dateFields(), "그 날의 끝"),
                new FunctionInfo("startOfWeek", "startOfWeek()", dateFields(), "그 주 월요일 0시"),
                new FunctionInfo("endOfWeek", "endOfWeek()", dateFields(), "그 주의 끝"),
                new FunctionInfo("startOfMonth", "startOfMonth(-1)", dateFields(), "그 달 1일 0시"),
                new FunctionInfo("endOfMonth", "endOfMonth()", dateFields(), "그 달의 끝"),
                new FunctionInfo("startOfYear", "startOfYear()", dateFields(), "그 해 1월 1일 0시"),
                new FunctionInfo("endOfYear", "endOfYear()", dateFields(), "그 해의 끝"));
    }

    private static List<String> dateFields() {
        return List.of("created", "updated", "due", "resolved", "startDate");
    }

    /** 볼 수 있는 프로젝트 id(휴지통 제외). {@code null}이면 제한 없음 — 그때는 휴지통을 따로 뺀다 */
    private List<Long> scope(long userId) {
        AccessScope accessScope = permissions.accessibleProjects(userId);
        if (accessScope.all()) return null;
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>(accessScope.projectIds());
        if (!ids.isEmpty()) projects.findTrashedIds().forEach(ids::remove);
        return List.copyOf(ids);
    }
}
