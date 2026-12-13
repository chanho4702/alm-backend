package com.platform.almbackend.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.almbackend.TestConfig;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.platform.almbackend.TestAuth.asUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 보드 이동·랭크의 순서 의미와 비용(ALM-2) — 실제 Postgres. 그룹 전체를 올려 1..n으로 다시 매기던 때의 순서를 목록으로
 * 흉내 내고, 작은 그룹·큰 그룹 모두 HTTP 결과의 순서가 그 목록과 같은지 본다.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.test.database.replace=none"
})
@ActiveProfiles("test")
@Import(TestConfig.class)
@Testcontainers
class IssueRankScaleTest {
    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger KEYS = new AtomicInteger();
    private static final List<String> STATUSES = List.of("todo", "inprogress", "done");

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestConfig.FakePermissionClient permissions;
    @Autowired EntityManagerFactory emf;
    MockMvc mvc;
    long project;

    /** 예전 방식의 순서열 */
    private final List<Row> model = new ArrayList<>();

    private static final class Row {
        final long id;
        String status;
        Long sprint;

        Row(long id, String status, Long sprint) {
            this.id = id;
            this.status = status;
            this.sprint = sprint;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        permissions.reset();
        String key = "RK" + KEYS.incrementAndGet();
        project = call(post("/api/alm/projects"), "{\"key\":\"" + key + "\",\"name\":\"" + key + "\",\"description\":\"\"}")
                .get("id").asLong();
    }

    @AfterEach
    void tearDown() {
        permissions.reset();
        statistics().setStatisticsEnabled(false);
    }

    @Test
    void 이동은_예전과_같은_순서이고_옮기지_않은_카드의_섞인_순서는_그대로다() throws Exception {
        randomMoves(25, 120, 1);       // 번호가 붙어 있던 프로젝트(옛 버전으로 되돌렸다 다시 올린 경우)
        randomMoves(25, 120, 1024);    // V50이 벌려 둔 프로젝트
        randomMoves(320, 120, 1);
        randomMoves(320, 80, 1024);
    }

    @Test
    void 큰_그룹의_이동은_이웃만_읽고_다른_이슈를_거의_고치지_않는다() throws Exception {
        seed(1000, 1024);
        java.util.Map<Long, Long> before = orders();
        Row last = model.get(999);
        Row middle = model.get(500);

        Statistics statistics = statistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        call(post("/api/alm/issues/{id}/rank", last.id), "{\"beforeId\":" + middle.id + "}");
        call(post("/api/alm/issues/{id}/move", last.id), "{\"status\":\"done\"}");
        call(post("/api/alm/issues/{id}/rank", middle.id), "{\"beforeId\":" + model.get(0).id + "}");
        assertThat(statistics.getEntityStatistics(com.platform.almbackend.domain.Issue.class.getName()).getLoadCount())
                .isLessThan(20);
        assertThat(changedSince(before)).isEqualTo(2);

        // 같은 자리에 계속 끼워 넣으면 간격이 바닥난다 — 그때도 가까운 몇 건만 고친다
        model.remove(last);
        model.remove(middle);
        for (int i = 0; i < 40; i++) {
            Row moved = model.get(900 - i);
            call(post("/api/alm/issues/{id}/rank", moved.id), "{\"beforeId\":" + model.get(100).id + "}");
            model.remove(moved);
            model.add(100, moved);
            assertThat(orderOf(moved.id)).isLessThan(orderOf(model.get(101).id)).isGreaterThan(orderOf(model.get(99).id));
        }
        assertThat(changedSince(before)).isLessThan(60);
    }

    @Test
    void 맨_앞_맨_뒤_중간으로_옮긴다() throws Exception {
        for (int size : new int[]{30, 300}) {
            for (int gap : new int[]{1, 1024}) {
                seed(size, gap);
                rankBefore(model.get(size - 1), model.get(0));         // 맨 앞
                rankBefore(model.get(size - 1), model.get(0));         // 0 이하 번호가 생긴 뒤 다시 맨 앞
                rankBefore(model.get(3), null);                        // 맨 뒤
                rankBefore(model.get(2), model.get(size / 2));         // 중간
                rankBefore(model.get(size - 2), model.get(size / 2));  // 같은 자리에 한 번 더
            }
        }
    }

    @Test
    void 같은_번호가_둘인_기존_데이터도_키_순서로_보고_그_사이에_놓는다() throws Exception {
        for (int size : new int[]{30, 300}) {
            for (int gap : new int[]{1, 1024}) {
                seed(size, gap);
                // 11·12·13번째가 같은 번호, 맨 앞 둘도 같은 번호 — 사이에 놓으면 빈 번호를 만들어야 한다
                jdbc.update("update issue set sort_order = ? where id in (?, ?)", orderOf(model.get(10).id), model.get(11).id, model.get(12).id);
                jdbc.update("update issue set sort_order = ? where id = ?", orderOf(model.get(0).id), model.get(1).id);
                reloadModel();
                rankBefore(model.get(20), model.get(11));
                rankBefore(model.get(25), model.get(1));
                rankBefore(model.get(12), model.get(14));
                rankBefore(model.get(1), null);
                assertThat(orderOf(model.get(11).id)).isLessThan(orderOf(model.get(12).id));
            }
        }
    }

    @Test
    void 통째로_붙은_큰_그룹은_한_번만_벌린다() throws Exception {
        seed(2600, 1);
        rankBefore(model.get(2590), model.get(1300));
        java.util.Map<Long, Long> before = orders();
        rankBefore(model.get(2580), model.get(1200));
        rankBefore(model.get(5), model.get(1400));
        assertThat(changedSince(before)).isEqualTo(2);
    }

    @Test
    void 동시에_옮겨도_유실과_번호_중복이_없다() throws Exception {
        for (int size : new int[]{40, 300}) {
            seed(size, 1);
            List<Callable<Integer>> moves = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                Row moved = model.get(size - 1 - i);
                Row anchor = model.get(i % 3);
                MockHttpServletRequestBuilder request = i % 2 == 0
                        ? post("/api/alm/issues/{id}/rank", moved.id).content("{\"beforeId\":" + anchor.id + "}")
                        : post("/api/alm/issues/{id}/move", moved.id).content("{\"status\":\"" + anchor.status + "\",\"beforeId\":" + anchor.id + "}");
                moves.add(() -> mvc.perform(request.with(asUser(1, "Alice")).contentType(MediaType.APPLICATION_JSON))
                        .andReturn().getResponse().getStatus());
            }
            try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
                for (Future<Integer> result : pool.invokeAll(moves)) assertThat(result.get()).isEqualTo(200);
            }
            List<Long> ids = actual(null);
            assertThat(ids).hasSize(size);
            assertThat(jdbc.queryForObject("select count(distinct sort_order) from issue where project_id = ?", Long.class, project))
                    .isEqualTo(size);
            // 옮긴 24건은 전부 셋째 기준 이슈보다 앞이다
            assertThat(ids.indexOf(model.get(2).id)).isEqualTo(26);
            for (int i = 0; i < 24; i++) assertThat(ids.indexOf(model.get(size - 1 - i).id)).isLessThan(26);
        }
    }

    @Test
    void 스프린트를_지우면_큰_백로그에서도_맨_위로_돌아가고_백로그는_고치지_않는다() throws Exception {
        seed(300, 1024);
        long sprint = createSprint();
        List<Long> moved = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            moved.add(model.get(i * 10).id);
            call(post("/api/alm/issues/{id}/rank", moved.get(i)), "{\"sprintId\":" + sprint + "}");
        }
        model.removeIf(row -> moved.contains(row.id));
        java.util.Map<Long, Long> before = orders();
        mvc.perform(delete("/api/alm/sprints/{id}", sprint).with(asUser(1, "Alice"))).andExpect(status().isNoContent());

        List<Long> expected = new ArrayList<>(moved);
        model.forEach(row -> expected.add(row.id));
        assertThat(actual(null)).isEqualTo(expected);
        assertThat(changedSince(before)).isEqualTo(3);
    }

    // ── 예전 방식과 나란히 돌리기 ──

    private void rankBefore(Row row, Row anchor) throws Exception {
        call(post("/api/alm/issues/{id}/rank", row.id), "{\"beforeId\":" + (anchor == null ? "null" : String.valueOf(anchor.id)) + "}");
        model.remove(row);
        model.add(anchor == null ? model.size() : model.indexOf(anchor), row);
        assertThat(actual(null)).isEqualTo(expected(null));
    }

    private void reloadModel() {
        List<Long> ids = actual(null);
        model.sort(java.util.Comparator.comparingInt(row -> ids.indexOf(row.id)));
    }

    private void randomMoves(int size, int steps, int gap) throws Exception {
        seed(size, gap);
        Long sprint = createSprint();
        // 셋 중 하나는 스프린트 — 그룹마다 1번부터라 두 그룹의 번호가 겹치고, 칸반에서는 섞여 보인다
        for (int i = 0; i < size; i++) {
            Row row = model.get(i);
            if (i % 3 == 0) row.sprint = sprint;
            jdbc.update("update issue set sprint_id = ?, sort_order = ? where id = ?", row.sprint,
                    (i % 3 == 0 ? i / 3 + 1 : i - i / 3) * (long) gap, row.id);
        }
        Random random = new Random(size + gap);
        for (int step = 0; step < steps; step++) {
            Row row = model.get(random.nextInt(model.size()));
            Row anchor = random.nextInt(5) == 0 ? null : model.get(random.nextInt(model.size()));
            if (anchor == row) anchor = null;
            String beforeId = anchor == null ? "null" : String.valueOf(anchor.id);
            String what;
            List<Long> mixed = mixed(row.id);
            switch (random.nextInt(4)) {
                case 0 -> {
                    // 상태 전환(수정) — 컬럼 맨 뒤. 상태가 그대로면 자리도 그대로다
                    String status = STATUSES.get(random.nextInt(3));
                    what = "update " + status;
                    JsonNode now = JSON.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get("/api/alm/issues/{id}", row.id).with(asUser(1, "Alice"))).andReturn().getResponse().getContentAsString());
                    call(put("/api/alm/issues/{id}", row.id), "{\"title\":\"t\",\"description\":\"\",\"type\":\"task\",\"status\":\"" + status
                            + "\",\"priority\":\"medium\",\"details\":{\"sprintId\":" + row.sprint + "},\"expectedVersion\":"
                            + now.get("version").asInt() + "}");
                    if (!status.equals(row.status)) {
                        model.remove(row);
                        row.status = status;
                        insertAtColumnEnd(row);
                    }
                }
                case 1, 2 -> {
                    String status = random.nextBoolean() && anchor != null ? anchor.status : STATUSES.get(random.nextInt(3));
                    what = "move " + status + " before " + beforeId;
                    call(post("/api/alm/issues/{id}/move", row.id), "{\"status\":\"" + status + "\",\"beforeId\":" + beforeId + "}");
                    model.remove(row);
                    row.status = status;
                    if (anchor != null && anchor.status.equals(status) && Objects.equals(anchor.sprint, row.sprint)) {
                        model.add(model.indexOf(anchor), row);
                    } else {
                        insertAtColumnEnd(row);
                    }
                }
                default -> {
                    Long target = random.nextInt(4) == 0 ? sprint : null;
                    what = "rank sprint " + target + " before " + beforeId;
                    call(post("/api/alm/issues/{id}/rank", row.id), "{\"sprintId\":" + target + ",\"beforeId\":" + beforeId + "}");
                    model.remove(row);
                    row.sprint = target;
                    if (anchor != null && Objects.equals(anchor.sprint, target)) model.add(model.indexOf(anchor), row);
                    else model.add(row);
                }
            }
            assertThat(mixed(row.id)).as(step + " " + what + " (옮기지 않은 카드의 섞인 순서)").isEqualTo(mixed);
            assertThat(actual(null)).as(step + " " + what + " (백로그)").isEqualTo(expected(null));
            assertThat(actual(sprint)).as(step + " " + what + " (스프린트)").isEqualTo(expected(sprint));
        }
    }

    private void insertAtColumnEnd(Row row) {
        for (int i = model.size() - 1; i >= 0; i--) {
            Row other = model.get(i);
            if (Objects.equals(other.sprint, row.sprint) && other.status.equals(row.status)) {
                model.add(i + 1, row);
                return;
            }
        }
        model.add(row);
    }

    private List<Long> expected(Long sprint) {
        return model.stream().filter(row -> Objects.equals(row.sprint, sprint)).map(row -> row.id).toList();
    }

    private List<Long> actual(Long sprint) {
        return jdbc.queryForList("select id from issue where project_id = ? and sprint_id is not distinct from ?::bigint"
                + " order by sort_order, issue_key", Long.class, project, sprint);
    }

    /** 칸반·프로젝트 목록처럼 스프린트를 섞은 순서 — 옮긴 이슈는 뺀다 */
    private List<Long> mixed(long movedId) {
        return jdbc.queryForList("select id from issue where project_id = ? and id <> ? order by sort_order, issue_key",
                Long.class, project, movedId);
    }

    private java.util.Map<Long, Long> orders() {
        java.util.Map<Long, Long> orders = new java.util.HashMap<>();
        jdbc.query("select id, sort_order from issue where project_id = ?", rs -> { orders.put(rs.getLong(1), rs.getLong(2)); }, project);
        return orders;
    }

    private long changedSince(java.util.Map<Long, Long> before) {
        return orders().entrySet().stream().filter(e -> !e.getValue().equals(before.get(e.getKey()))).count();
    }

    private long orderOf(long id) {
        return jdbc.queryForObject("select sort_order from issue where id = ?", Long.class, id);
    }

    private void seed(int size, int gap) {
        jdbc.update("delete from issue where project_id = ?", project);
        model.clear();
        jdbc.query("""
                insert into issue (project_id, issue_number, issue_key, title, description, issue_type, status, priority,
                                   reporter_id, sort_order, version, created_at, updated_at)
                select ?, n, ? || '-R' || n, 't', '', 'task', (array['todo','inprogress','done'])[1 + n %% 3], 'medium',
                       1, n * ?, 1, now(), now() from generate_series(1, ?) n
                returning id, status
                """.replace("%%", "%"), rs -> {
            model.add(new Row(rs.getLong(1), rs.getString(2), null));
        }, project, String.valueOf(project), gap, size);
    }

    private long createSprint() throws Exception {
        return call(post("/api/alm/projects/{id}/sprints", project), "{\"name\":\"S\"}").get("id").asLong();
    }

    private JsonNode call(MockHttpServletRequestBuilder request, String body) throws Exception {
        return JSON.readTree(mvc.perform(request.with(asUser(1, "Alice")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString());
    }

    private Statistics statistics() {
        return emf.unwrap(SessionFactory.class).getStatistics();
    }
}
