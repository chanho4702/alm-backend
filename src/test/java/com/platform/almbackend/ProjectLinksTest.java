package com.platform.almbackend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;

import static com.platform.almbackend.TestAuth.asUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** {@code GET /api/alm/projects/{id}/links} — 프로젝트의 이슈 연결을 한 번에(ALM-2). 규칙은 이슈별 조회와 같다. */
@SpringBootTest
@ActiveProfiles("test")
@Import(TestConfig.class)
class ProjectLinksTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestConfig.FakePermissionClient permissions;
    @Autowired EntityManagerFactory emf;
    MockMvc mvc;
    long project;
    long other;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        permissions.reset();
        for (String table : List.of("notification", "issue_change_log", "issue_link", "issue_label", "issue_component", "issue",
                "sprint", "project_version", "board", "project")) jdbc.update("delete from " + table);
        project = createProject("LNK");
        other = createProject("OTH");
    }

    @AfterEach
    void tearDown() {
        permissions.reset();
        statistics().setStatisticsEnabled(false);
    }

    @Test
    void 출발이나_도착이_이_프로젝트인_연결을_한_번씩_id_순으로_준다() throws Exception {
        long a = createIssue(project, "가");
        long b = createIssue(project, "나");
        long x = createIssue(other, "남의 이슈");
        long y = createIssue(other, "남의 이슈 2");
        long outgoing = link(a, x, "relates");
        long inside = link(a, b, "blocks");
        long incoming = link(y, b, "blocks");
        link(x, y, "blocks");

        mvc.perform(get("/api/alm/projects/{id}/links", project).with(asUser(1, "Alice")))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Total-Count", "3"))
                .andExpect(jsonPath("$[*].id", contains((int) outgoing, (int) inside, (int) incoming)))
                .andExpect(jsonPath("$[1].sourceId").value(a))
                .andExpect(jsonPath("$[1].targetId").value(b))
                .andExpect(jsonPath("$[1].type").value("blocks"))
                .andExpect(jsonPath("$[2].sourceId").value(y))
                .andExpect(jsonPath("$[2].targetId").value(b));
    }

    @Test
    void 볼_수_없는_프로젝트는_막고_상대_이슈의_제목과_키는_싣지_않는다() throws Exception {
        long a = createIssue(project, "가");
        long secret = createIssue(other, "비밀 제목");
        link(a, secret, "relates");
        String key = jdbc.queryForObject("select issue_key from issue where id = ?", String.class, secret);

        permissions.grantAdminOnly(1, project);
        String body = mvc.perform(get("/api/alm/projects/{id}/links", project).with(asUser(1, "Alice")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode item = JSON.readTree(body).get(0);
        assertThat(item.size()).isEqualTo(4);
        assertThat(item.get("targetId").asLong()).isEqualTo(secret);
        assertThat(body).doesNotContain("비밀").doesNotContain(key);

        permissions.setAllowed(false);
        mvc.perform(get("/api/alm/projects/{id}/links", project).with(asUser(2, "Bob"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/alm/projects/{id}/links", 999_999).with(asUser(2, "Bob"))).andExpect(status().isForbidden());
        // 권한이 없으면 없는 프로젝트도 403 — 존재 여부를 알려 주지 않는다. 404는 볼 수 있는 사람에게만
        permissions.setAllowed(true);
        mvc.perform(get("/api/alm/projects/{id}/links", 999_999).with(asUser(1, "Alice"))).andExpect(status().isNotFound());
    }

    @Test
    void 한쪽이라도_보관된_이슈면_이슈별_조회처럼_빠진다() throws Exception {
        long a = createIssue(project, "가");
        long b = createIssue(project, "나");
        long c = createIssue(project, "다");
        link(a, b, "blocks");
        link(c, a, "blocks");
        jdbc.update("update issue set archived_at = current_timestamp where id = ?", b);

        mvc.perform(get("/api/alm/issues/{id}/links", a).with(asUser(1, "Alice"))).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/alm/projects/{id}/links", project).with(asUser(1, "Alice")))
                .andExpect(header().string("X-Total-Count", "1"))
                .andExpect(jsonPath("$[0].sourceId").value(c));
    }

    @Test
    void 만_건까지_주고_전체_건수를_알리며_질의_수는_건수와_무관하다() throws Exception {
        long a = createIssue(project, "가");
        long b = createIssue(project, "나");
        link(a, b, "blocks");
        long one = statements();
        jdbc.update("""
                insert into issue (project_id, issue_number, issue_key, title, description, issue_type, status, priority,
                                   reporter_id, sort_order, version, created_at, updated_at, flagged)
                select project_id, 1000 + x, 'LNK-' || (1000 + x), title, description, issue_type, status, priority,
                       reporter_id, sort_order, version, created_at, updated_at, flagged
                  from issue cross join system_range(1, 10001) where id = ?
                """, a);
        jdbc.update("insert into issue_link (source_id, target_id, link_type) "
                + "select id, ?, 'relates' from issue where issue_number > 1000 and project_id = ?", a, project);

        mvc.perform(get("/api/alm/projects/{id}/links", project).with(asUser(1, "Alice")))
                .andExpect(header().string("X-Total-Count", "10002"))
                .andExpect(jsonPath("$.length()").value(10_000));
        // 상한에 닿았을 때만 세는 질의 하나가 더 나간다
        assertThat(statements()).isEqualTo(one + 1);
    }

    private long statements() throws Exception {
        Statistics statistics = statistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        mvc.perform(get("/api/alm/projects/{id}/links", project).with(asUser(1, "Alice"))).andExpect(status().isOk());
        return statistics.getPrepareStatementCount();
    }

    private Statistics statistics() {
        return emf.unwrap(SessionFactory.class).getStatistics();
    }

    private long link(long source, long target, String type) throws Exception {
        return id("/api/alm/issues/" + source + "/links", "{\"targetId\":" + target + ",\"type\":\"" + type + "\"}");
    }

    private long createProject(String key) throws Exception {
        return id("/api/alm/projects", "{\"key\":\"" + key + "\",\"name\":\"" + key + "\",\"description\":\"\"}");
    }

    private long createIssue(long projectId, String title) throws Exception {
        return id("/api/alm/projects/" + projectId + "/issues", "{\"title\":\"" + title
                + "\",\"description\":\"\",\"type\":\"task\",\"status\":\"todo\",\"priority\":\"medium\",\"details\":{}}");
    }

    private long id(String url, String body) throws Exception {
        return JSON.readTree(mvc.perform(post(url).with(asUser(1, "Alice")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asLong();
    }
}
