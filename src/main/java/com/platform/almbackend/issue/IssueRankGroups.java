package com.platform.almbackend.issue;

import com.platform.almbackend.domain.Issue;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * 랭크 그룹(프로젝트+스프린트, 상태 무관) 순서열 다루기 — 수정·전환(컬럼 맨 뒤)과 이동·랭크가 같은 계산을 쓴다.
 * 순서는 (sort_order, issue_key) 오름차순이다.
 *
 * <p>그룹을 엔티티로 올리지 않는다(ALM-2 — 5만 건 백로그에서 드래그 한 번이 그룹 전체를 힙에 올렸다). 놓을 자리의 양옆
 * 이웃만 읽고 그 사이 번호를 준다.
 *
 * <p><b>번호는 크기만 뜻이 있다</b>: {@link #GAP}씩 띄워 두므로 빈 번호·0·음수가 있다. 번호는 인덱스에 들어 있어서 행 하나를
 * 고칠 때마다 issue의 모든 인덱스에 다시 들어간다 — 1..n으로 지키면 이동 한 번에 수만 행을 고쳐야 한다.
 *
 * <p><b>다른 이슈의 번호는 프로젝트 전체의 순서를 지키며 고친다</b>: 칸반과 프로젝트 목록은 여러 스프린트를 같은 번호로 섞어
 * 정렬한다. 한 그룹만 다시 매기면 옮기지 않은 카드의 순서가 바뀌므로, 자리가 모자라면 그룹이 아니라 프로젝트의 이슈를 함께 민다.
 * 순서가 바뀐 것이 아니라서 updated_at은 건드리지 않는다.
 *
 * <p>부르는 쪽이 프로젝트 행을 잠근 트랜잭션 안에서만 쓴다 — 이웃을 읽고 고치는 사이에 다른 이동이 끼어들지 못한다.
 */
@Component
public class IssueRankGroups {
    /** 번호 간격 — V50이 기존 이슈도 이만큼 벌려 두었다 */
    static final int GAP = 1024;
    /** 사이가 꽉 찼을 때 한 번에 벌리는 폭 — 같은 자리에 이어서 넣어도 매번 밀지 않게 */
    private static final int WIDEN = 64;

    /** 밀어야 할 이슈가 이보다 많으면 프로젝트 전체를 {@link #GAP}씩 다시 벌린다 */
    private static final int MAX_SHIFT = 1000;

    @PersistenceContext
    private EntityManager em;

    /** 옮기기 전 자리 */
    record Slot(long projectId, Long sprintId, long order) {
        static Slot of(Issue issue) { return new Slot(issue.getProjectId(), issue.getSprintId(), issue.getSortOrder()); }
    }

    private record Neighbor(long order, String key) {}

    /** 밀어야 하는 구간 — 끝 번호와 행 수 */
    private record Run(long until, long count) {}

    /** 맨 뒤에 새로 넣을 번호 — 그룹의 가장 큰 번호가 max일 때 */
    public static long after(long max) {
        return max + GAP;
    }

    /**
     * 컬럼(상태) 안에서 beforeId 앞. beforeId는 그 컬럼의 이슈여야 한다 — 다른 컬럼이거나 이미 사라졌으면 컬럼 맨 뒤다.
     * 드래그 도중 다른 사용자가 그 이슈를 옮겼을 수 있고, 화면은 이동 후 항상 재조회한다.
     */
    void placeInColumn(Issue issue, Slot from, Long beforeId, String status) {
        Neighbor before = beforeId == null ? null : first(issue, "and id = :anchor and status = :status", "asc",
                q -> q.setParameter("anchor", beforeId).setParameter("status", status));
        if (before != null) placeBefore(issue, from, before);
        else placeAtColumnEnd(issue, from, status);
    }

    /** 그 상태의 마지막 이슈 다음 자리. 컬럼이 비었으면 그룹 맨 뒤다 */
    void placeAtColumnEnd(Issue issue, Slot from, String status) {
        Neighbor last = first(issue, "and status = :status", "desc", q -> q.setParameter("status", status));
        if (last == null) {
            placeAtEnd(issue, from);
            return;
        }
        place(issue, from, last, first(issue, "and (sort_order, issue_key) > (:order, :key)", "asc", at(last)));
    }

    /** 그룹 안에서 beforeId 앞. 없거나 다른 그룹의 이슈면 그룹 맨 뒤다 */
    void placeInGroup(Issue issue, Slot from, Long beforeId) {
        Neighbor before = beforeId == null ? null
                : first(issue, "and id = :anchor", "asc", q -> q.setParameter("anchor", beforeId));
        if (before != null) placeBefore(issue, from, before);
        else placeAtEnd(issue, from);
    }

    /**
     * 이슈 {@code count}건을 그룹 맨 앞에 차례로 놓는다(스프린트를 지우면 이슈가 백로그 맨 위로 돌아온다). 옮기는 이슈는 아직 이
     * 그룹에 없어야 한다. {@code assign}은 순서대로 번호를 받는다.
     */
    public void placeOnTop(long projectId, Long sprintId, int count, LongConsumer assign) {
        Neighbor top = first(new Scope(projectId, sprintId, 0), "", "asc", q -> {});
        long first = top == null ? GAP : top.order() - (long) count * GAP;
        for (int i = 0; i < count; i++) assign.accept(first + (long) i * GAP);
    }

    private void placeAtEnd(Issue issue, Slot from) {
        place(issue, from, first(issue, "", "desc", q -> {}), null);
    }

    private void placeBefore(Issue issue, Slot from, Neighbor next) {
        place(issue, from, first(issue, "and (sort_order, issue_key) < (:order, :key)", "desc", at(next)), next);
    }

    /** 이웃 prev와 next 사이에 놓는다(없는 쪽은 그룹의 끝). issue의 스프린트·상태는 이미 대상 값이다 */
    private void place(Issue issue, Slot from, Neighbor prev, Neighbor next) {
        boolean stays = Objects.equals(from.sprintId(), issue.getSprintId())
                && (prev == null || from.order() > prev.order()) && (next == null || from.order() < next.order());
        if (!stays) issue.resequence(between(Scope.of(issue), prev, next));
    }

    /** 두 이웃 사이의 번호 — 떠난 자리의 빈 번호는 그대로 둔다 */
    private long between(Scope group, Neighbor prev, Neighbor next) {
        if (next == null) return after(prev == null ? 0 : prev.order());
        if (prev == null) return next.order() - GAP;
        long low = prev.order();
        long high = next.order();
        if (high - low < 2) {
            // 사이가 꽉 찼다 — 가까운 빈 자리까지의 이슈를 적게 고치는 쪽으로 민다
            long by = WIDEN + 2 - (high - low);
            Run up = run(group, next, by, true);
            Run down = run(group, prev, by, false);
            if (Math.min(up.count(), down.count()) > MAX_SHIFT) {
                // 프로젝트가 통째로 붙어 있다(옛 버전으로 되돌렸다 다시 올린 경우) — 한 번 벌려 두면 다음부터는 안 민다
                spread(group);
                low = orderOf(prev.key());
                high = orderOf(next.key());
            } else if (up.count() <= down.count()) {
                shift(group, next, up, by, true);
                high += by;
            } else {
                shift(group, prev, down, by, false);
                low -= by;
            }
        }
        return low + (high - low) / 2;
    }

    // ── 질의 — 전부 보관된 이슈와 옮기는 이슈 자신을 뺀다 ──

    /** 그룹과, 계산에서 뺄 이슈(없으면 0) */
    private record Scope(long projectId, Long sprintId, long selfId) {
        static Scope of(Issue issue) { return new Scope(issue.getProjectId(), issue.getSprintId(), issue.getId()); }

        String where() {
            return "project_id = :project and " + (sprintId == null ? "sprint_id is null" : "sprint_id = :sprint")
                    + " and archived_at is null and id <> :self";
        }

        Query bind(Query query) {
            query.setParameter("project", projectId).setParameter("self", selfId);
            if (sprintId != null) query.setParameter("sprint", sprintId);
            return query;
        }
    }

    private Neighbor first(Issue issue, String condition, String direction, Consumer<Query> params) {
        return first(Scope.of(issue), condition, direction, params);
    }

    private Neighbor first(Scope group, String condition, String direction, Consumer<Query> params) {
        Query query = group.bind(em.createNativeQuery("select sort_order, issue_key from issue where " + group.where()
                + " " + condition + " order by sort_order " + direction + ", issue_key " + direction + " limit 1"));
        params.accept(query);
        List<?> rows = query.getResultList();
        if (rows.isEmpty()) return null;
        Object[] row = (Object[]) rows.get(0);
        return new Neighbor(((Number) row[0]).longValue(), (String) row[1]);
    }

    private long orderOf(String key) {
        return ((Number) em.createNativeQuery("select sort_order from issue where issue_key = :key")
                .setParameter("key", key).getSingleResult()).longValue();
    }

    // 아래 셋은 그룹이 아니라 프로젝트 전체(보관·트리아지 포함)를 본다 — 섞인 순서를 지킨다. idx_issue_project_sort를 탄다

    private static final String PROJECT = "project_id = :project and id <> :self";

    private Query inProject(Scope group, String sql) {
        return em.createNativeQuery(sql).setParameter("project", group.projectId()).setParameter("self", group.selfId());
    }

    /** 화면의 순서(sort_order, issue_key) 그대로 다시 벌린다 — 번호가 같던 이슈도 갈라진다 */
    private void spread(Scope group) {
        inProject(group, "merge into issue i using ("
                + "select id, row_number() over (order by sort_order, issue_key) * " + GAP + " as n"
                + " from issue where " + PROJECT + ") r on (i.id = r.id)"
                + " when matched and i.sort_order <> r.n then update set sort_order = r.n").executeUpdate();
    }

    /**
     * from(포함)에서 뒤(up)나 앞으로 가며, 그다음 이슈와 need보다 넓게 벌어진 첫 자리까지. {@link #MAX_SHIFT}건 안에 없으면
     * 그만 보고 그보다 큰 건수를 돌려준다.
     */
    private Run run(Scope group, Neighbor from, long need, boolean up) {
        String order = up ? "order by sort_order asc, issue_key asc" : "order by sort_order desc, issue_key desc";
        Query query = inProject(group, "select v, n from (select sort_order as v,"
                + " row_number() over (" + order + ") as n, lead(sort_order) over (" + order + ") as nx"
                + " from (select sort_order, issue_key from issue where " + PROJECT
                + " and (sort_order, issue_key) " + (up ? ">=" : "<=") + " (:order, :key) " + order
                + " limit " + (MAX_SHIFT + 1) + ") near) runs"
                + " where nx is null or " + (up ? "nx - v" : "v - nx") + " > :need order by n limit 1");
        at(from).accept(query);
        Object[] row = (Object[]) query.setParameter("need", need).getSingleResult();
        return new Run(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
    }

    private void shift(Scope group, Neighbor from, Run run, long by, boolean up) {
        Query query = inProject(group, "update issue set sort_order = sort_order + :by where " + PROJECT + (up
                ? " and (sort_order, issue_key) >= (:order, :key) and sort_order <= :until"
                : " and (sort_order, issue_key) <= (:order, :key) and sort_order >= :until"));
        at(from).accept(query);
        query.setParameter("by", up ? by : -by).setParameter("until", run.until()).executeUpdate();
    }

    private static Consumer<Query> at(Neighbor neighbor) {
        return q -> q.setParameter("order", neighbor.order()).setParameter("key", neighbor.key());
    }
}
