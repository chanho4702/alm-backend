package com.platform.almbackend.imports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.almbackend.TestConfig;
import com.platform.almbackend.realtime.RealtimeBus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.platform.almbackend.TestAuth.asUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 내부 import API 계약(V48) — 실제 PostgreSQL 16 + Flyway에서 돈다. 요청은 migration-service와 같은 픽스처
 * ({@code fixtures/alm-import-api})로 보내고, 응답은 같은 픽스처와 필드 모양을 견준다.
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.test.database.replace=none"
})
@ActiveProfiles("test")
@Import(TestConfig.class)
@Testcontainers
class ImportApiTest {
    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String SOURCE = "jira:test.example:10000";
    private static final String ISSUE_1 = "jira:test.example:issue:10001";
    private static final String ISSUE_2 = "jira:test.example:issue:10002";
    private static final String PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestConfig.FakePermissionClient permissions;
    @Autowired TestConfig.FakeMemberDirectory directory;
    @Autowired TestConfig.RecordingEventPublisher events;
    @Autowired RealtimeBus realtime;
    MockMvc mvc;
    String key;
    long project;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        permissions.reset();
        directory.reset();
        events.clear();
        key = "IM" + SEQ.incrementAndGet();
        project = read(mvc.perform(post("/api/alm/projects").with(asUser(1, "Alice")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"key\":\"" + key + "\",\"name\":\"" + key + "\",\"description\":\"\"}")).andReturn().getResponse())
                .get("id").asLong();
    }

    // ── 문지기 ──

    @Test
    void 토큰이_없거나_틀리거나_사용자_JWT면_403이고_두_토큰은_모두_통과한다() throws Exception {
        String path = path("");
        JsonNode denied = fixture("error-403.json");
        for (MockHttpServletRequestBuilder request : List.of(
                get(path), get(path).header("X-Internal-Token", "wrong"), get(path).header("X-Internal-Token", ""),
                get(path).header("X-Internal-Token", "new-import-token, old-import-token"), get(path).with(asUser(1, "Alice")))) {
            MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(read(response)).isEqualTo(denied);
        }
        for (String token : List.of("new-import-token", "old-import-token")) {
            assertThat(mvc.perform(get(path).header("X-Internal-Token", token)).andReturn().getResponse().getStatus()).isEqualTo(200);
        }
        // 이 토큰으로 사용자 API가 열리지는 않는다
        assertThat(mvc.perform(get("/api/alm/projects").header("X-Internal-Token", "new-import-token"))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    // ── 계약 모양 ──

    @Test
    void 응답_필드는_공유_픽스처와_같다() throws Exception {
        sameShape(ok(get(path(""))), fixture("project-response.json"));

        MockHttpServletResponse created = upsert(ISSUE_1, issue(12));
        assertThat(created.getStatus()).isEqualTo(200);
        sameShape(read(created), fixture("issue-response.json"));
        long issueId = read(created).get("issueId").asLong();
        mvc.perform(post("/api/alm/projects/" + project + "/issues").with(asUser(1, "Alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"사람이 만듦\",\"description\":\"\",\"type\":\"task\",\"priority\":\"medium\"}"));
        ObjectNode check = (ObjectNode) fixture("key-check-request.json");
        check.putArray("numbers").add(12).add(13).add(14);
        JsonNode keys = ok(json(post(path("/issue-keys")), check));
        assertThat(keys.get("taken")).hasSize(2);
        assertThat(keys.get("taken").get(0).get("importKey").asText()).isEqualTo(ISSUE_1);
        assertThat(keys.get("taken").get(1).get("importKey").isNull()).isTrue();
        assertThat(keys.get("imported").get(0).get("issueId").asLong()).isEqualTo(issueId);
        sameShape(keys.get("taken").get(1), fixture("key-check-response.json").get("taken").get(0));
        sameShape(keys.get("imported").get(0), fixture("key-check-response.json").get("imported").get(0));

        sameShape(ok(json(put(path("/issues/" + issueId + "/comments")), fixture("comments-request.json"))), fixture("items-response.json"));
        sameShape(ok(json(put(path("/issues/" + issueId + "/worklogs")), fixture("worklogs-request.json"))), fixture("items-response.json"));
        sameShape(ok(json(put(path("/issues/" + issueId + "/watchers")).header("X-Import-Key", ISSUE_1),
                fixture("watchers-request.json"))), fixture("items-response.json"));
        String attachmentKey = fixture("attachment-lookup-request.json").get("importKeys").get(0).asText();
        sameShape(read(attach(issueId, attachmentKey, png(), "shot.png")), fixture("attachment-response.json"));
        sameShape(ok(json(post(path("/attachments/lookup")), fixture("attachment-lookup-request.json"))),
                fixture("attachment-lookup-response.json"));

        upsert(ISSUE_2, issue(14));
        sameShape(ok(json(put(path("/relations")), fixture("relations-request.json"))), fixture("relations-response.json"));
        JsonNode stats = ok(get(path("/stats")).param("source", SOURCE));
        sameShape(stats, fixture("stats-response.json"));
        assertThat(stats.get("issues").asLong()).isEqualTo(2);
        assertThat(stats.get("comments").asLong()).isEqualTo(1);
        assertThat(stats.get("attachments").asLong()).isEqualTo(1);
        assertThat(stats.get("attachmentBytes").asLong()).isEqualTo(png().length);
        assertThat(stats.get("worklogs").asLong()).isEqualTo(1);
        assertThat(stats.get("links").asLong()).isEqualTo(1);
        assertThat(stats.get("watchers").asLong()).isEqualTo(1);
        assertThat(call(json(post(path("/complete")), fixture("complete-request.json"))).getStatus()).isEqualTo(204);
    }

    // ── 이슈 ──

    @Test
    void 이슈의_키_시각_보고자_이름_해결일을_그대로_남긴다() throws Exception {
        long issueId = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();

        JsonNode seen = read(mvc.perform(get("/api/alm/issues/" + issueId).with(asUser(1, "Alice"))).andReturn().getResponse());
        assertThat(seen.get("key").asText()).isEqualTo(key + "-12");
        assertThat(seen.get("createdAt").asText()).isEqualTo("2026-09-01T09:00:00Z");
        assertThat(seen.get("updatedAt").asText()).isEqualTo("2026-09-12T01:02:03Z");
        assertThat(seen.get("resolvedAt").asText()).isEqualTo("2026-09-10T04:12:00Z");
        assertThat(seen.get("resolution").asText()).isEqualTo("DONE");
        assertThat(seen.get("assigneeId").asLong()).isEqualTo(42);
        assertThat(seen.get("reporterId").asLong()).isZero();
        assertThat(seen.get("importedReporterName").asText()).isEqualTo("Mia Krystof");
        assertThat(seen.get("importedSourceUrl").asText()).isEqualTo("https://test.example/browse/DEMO-12");
        assertThat(seen.get("estimateHours").decimalValue()).isEqualByComparingTo("3.5");
        assertThat(seen.get("componentIds")).hasSize(1);
        assertThat(seen.get("fixVersionId").asLong()).isPositive();
        assertThat(jdbc.queryForObject("select status from project_version where project_id = ?", String.class, project)).isEqualTo("RELEASED");
        // 사람이 다음 이슈를 만들면 가져온 번호 다음이다
        JsonNode next = read(mvc.perform(post("/api/alm/projects/" + project + "/issues").with(asUser(1, "Alice"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"다음\",\"description\":\"\",\"type\":\"task\",\"priority\":\"medium\"}")).andReturn().getResponse());
        assertThat(next.get("key").asText()).isEqualTo(key + "-13");
    }

    @Test
    void 같은_이슈를_다시_보내도_하나이고_동시에_와도_하나다() throws Exception {
        JsonNode first = read(upsert(ISSUE_1, issue(12)));
        JsonNode second = read(upsert(ISSUE_1, issue(12)));
        assertThat(second.get("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(second.get("issueId")).isEqualTo(first.get("issueId"));

        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 6; i++) calls.add(() -> upsert(ISSUE_2, issue(20)).getStatus());
            for (Future<Integer> call : pool.invokeAll(calls)) assertThat(call.get()).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("issue", "project_id = " + project)).isEqualTo(2);
        assertThat(count("alm_import_origin", "project_id = " + project + " and kind = 'ISSUE'")).isEqualTo(2);
    }

    @Test
    void 이미_있는_키는_409이고_없는_상태_타입_우선순위는_400이며_아무것도_남지_않는다() throws Exception {
        mvc.perform(post("/api/alm/projects/" + project + "/issues").with(asUser(1, "Alice")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"사람\",\"description\":\"\",\"type\":\"task\",\"priority\":\"medium\"}"));
        MockHttpServletResponse conflict = upsert(ISSUE_1, issue(1));
        assertThat(conflict.getStatus()).isEqualTo(409);
        assertThat(read(conflict).get("error").asText()).isEqualTo("이미 있는 이슈 키입니다: " + key + "-1");
        for (String field : List.of("status", "type", "priority")) {
            MockHttpServletResponse rejected = upsert(ISSUE_1, issue(12).put(field, "nope"));
            assertThat(rejected.getStatus()).as(field).isEqualTo(400);
            assertThat(read(rejected).get("error").asText()).contains("nope");
        }
        assertThat(count("alm_import_origin", "project_id = " + project)).isZero();
        assertThat(count("component", "project_id = " + project)).isZero();
    }

    @Test
    void 워크플로_전환과_필수_필드에_막히지_않는다() throws Exception {
        // 마감일을 필수로, 전환은 "진행 중 → 완료" 하나만 둔다 — 화면 생성은 400이지만 가져오기는 통과해야 한다
        mvc.perform(put("/api/alm/projects/" + project + "/settings/custom").with(asUser(1, "Alice"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"custom\":true}"));
        String settings = """
                {"statuses":[{"id":"todo","name":"할 일","category":"todo","order":1},
                             {"id":"inprogress","name":"진행 중","category":"inprogress","order":2},
                             {"id":"done","name":"완료","category":"done","order":3}],
                 "transitions":[{"id":"t1","name":"끝내기","from":["inprogress"],"to":"done"}],
                 "fields":[{"id":"dueDate","visible":true,"required":true}],
                 "layout":{},"enabledTypes":["task","story","bug","epic","subtask"]}""";
        MockHttpServletResponse saved = mvc.perform(put("/api/alm/projects/" + project + "/settings/custom-body").with(asUser(1, "Alice"))
                .contentType(MediaType.APPLICATION_JSON).content(settings)).andReturn().getResponse();
        assertThat(saved.getStatus()).as(saved.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        assertThat(mvc.perform(post("/api/alm/projects/" + project + "/issues").with(asUser(1, "Alice")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"사람\",\"description\":\"\",\"type\":\"task\",\"priority\":\"medium\"}"))
                .andReturn().getResponse().getStatus()).isEqualTo(400);

        ObjectNode bare = issue(12);
        bare.putNull("dueDate");
        bare.putNull("estimateHours");
        assertThat(upsert(ISSUE_1, bare).getStatus()).isEqualTo(200);
        assertThat(upsert(ISSUE_1, ((ObjectNode) bare.deepCopy()).put("status", "todo")).getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("select resolution from issue where project_id = ?", String.class, project)).isNull();
    }

    @Test
    void 사람이_고친_필드는_덮지_않고_안_고친_필드만_따라간다() throws Exception {
        long issueId = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        jdbc.update("update issue set title = '사람이 고친 제목' where id = ?", issueId);

        ObjectNode changed = issue(12).put("title", "원본 새 제목").put("priority", "low").put("updatedAt", "2026-10-01T00:00:00Z");
        JsonNode result = read(upsert(ISSUE_1, changed));

        assertThat(result.get("outcome").asText()).isEqualTo("UPDATED");
        assertThat(result.get("keptFields")).extracting(JsonNode::asText).containsExactly("title");
        assertThat(jdbc.queryForMap("select title, priority, updated_at from issue where id = ?", issueId))
                .containsEntry("title", "사람이 고친 제목").containsEntry("priority", "low")
                .containsEntry("updated_at", Timestamp.from(Instant.parse("2026-10-01T00:00:00Z")));
        // 원본이 그대로면 고친 값은 건너뜀으로도 세지 않는다
        jdbc.update("update issue set priority = 'high' where id = ?", issueId);
        JsonNode again = read(upsert(ISSUE_1, changed));
        assertThat(again.get("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(again.get("keptFields")).extracting(JsonNode::asText).containsExactly("title");
    }

    @Test
    void 설명_없이_먼저_만들고_나중에_채우며_사람이_쓴_설명은_지킨다() throws Exception {
        ObjectNode first = issue(12);
        first.putNull("description");
        long issueId = read(upsert(ISSUE_1, first)).get("issueId").asLong();
        assertThat(read(upsert(ISSUE_1, issue(12))).get("outcome").asText()).isEqualTo("UPDATED");
        assertThat(description(issueId)).isEqualTo("<p>재현 순서</p>");

        jdbc.update("update issue set description = '<p>사람</p>' where id = ?", issueId);
        JsonNode kept = read(upsert(ISSUE_1, issue(12).put("description", "<p>원본이 바뀜</p>")));
        assertThat(kept.get("keptFields")).extracting(JsonNode::asText).containsExactly("description");
        assertThat(description(issueId)).isEqualTo("<p>사람</p>");
    }

    @Test
    void 사람이_지우거나_보관한_이슈는_되살리지_않는다() throws Exception {
        long deleted = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        long archived = read(upsert(ISSUE_2, issue(13))).get("issueId").asLong();
        assertThat(mvc.perform(delete("/api/alm/issues/" + deleted).with(asUser(1, "Alice"))).andReturn().getResponse().getStatus()).isEqualTo(204);
        jdbc.update("update issue set archived_at = now(), archived_by = 1 where id = ?", archived);

        assertThat(read(upsert(ISSUE_1, issue(12))).get("outcome").asText()).isEqualTo("DELETED");
        assertThat(read(upsert(ISSUE_2, issue(13))).get("outcome").asText()).isEqualTo("ARCHIVED");
        assertThat(count("issue", "project_id = " + project)).isEqualTo(1);
        assertThat(ok(get(path("/stats")).param("source", SOURCE)).get("missing").get("issues").asLong()).isEqualTo(1);
    }

    // ── 댓글·작업 기록·감시자 ──

    @Test
    void 댓글은_작성자_이름과_시각과_순서를_지키고_다시_보내도_늘지_않는다() throws Exception {
        long issueId = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        ObjectNode request = JSON.createObjectNode();
        var list = request.putArray("items");
        for (int i = 1; i <= 3; i++) {
            ObjectNode item = (ObjectNode) fixture("comments-request.json").get("items").get(0).deepCopy();
            item.put("importKey", "jira:test.example:comment:" + i).put("body", "<p>" + i + "</p>")
                    .put("createdAt", "2026-09-0" + i + "T00:00:00Z");
            if (i == 2) item.put("authorId", 42);
            list.insert(0, item);
        }
        ok(json(put(path("/issues/" + issueId + "/comments")), request));
        ok(json(put(path("/issues/" + issueId + "/comments")), request));

        JsonNode seen = read(mvc.perform(get("/api/alm/issues/" + issueId + "/comments").with(asUser(1, "Alice"))).andReturn().getResponse());
        assertThat(seen).hasSize(3);
        assertThat(seen).extracting(c -> c.get("body").asText()).containsExactly("<p>1</p>", "<p>2</p>", "<p>3</p>");
        assertThat(seen.get(0).get("authorId").asLong()).isZero();
        assertThat(seen.get(0).get("importedAuthorName").asText()).isEqualTo("Mia Krystof");
        assertThat(seen.get(0).get("createdAt").asText()).isEqualTo("2026-09-01T00:00:00Z");
        assertThat(seen.get(1).get("authorId").asLong()).isEqualTo(42);
        assertThat(seen.get(1).get("importedAuthorName").isNull()).isTrue();

        // 원본이 바뀐 댓글은 따라가고, 사람이 고치거나 지운 댓글은 그대로다
        jdbc.update("update issue_comment set body = '<p>사람</p>' where id = ?", seen.get(1).get("id").asLong());
        jdbc.update("delete from issue_comment where id = ?", seen.get(2).get("id").asLong());
        list.forEach(item -> ((ObjectNode) item).put("body", "<p>새 원본</p>").put("updatedAt", "2026-09-20T00:00:00Z"));
        JsonNode results = ok(json(put(path("/issues/" + issueId + "/comments")), request)).get("items");
        assertThat(results).extracting(r -> r.get("outcome").asText()).containsExactly("DELETED", "UNCHANGED", "UPDATED");
        assertThat(count("issue_comment", "issue_id = " + issueId)).isEqualTo(2);
    }

    @Test
    void 작업_기록과_감시자도_한_번씩만_들어간다() throws Exception {
        long issueId = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        for (int i = 0; i < 2; i++) {
            ok(json(put(path("/issues/" + issueId + "/worklogs")), fixture("worklogs-request.json")));
            ok(json(put(path("/issues/" + issueId + "/watchers")).header("X-Import-Key", ISSUE_1), fixture("watchers-request.json")));
            // 감시자가 스스로 뺐으면 다시 넣지 않는다
            if (i == 0) jdbc.update("delete from issue_watcher where issue_id = ?", issueId);
        }
        assertThat(count("worklog", "issue_id = " + issueId)).isEqualTo(1);
        assertThat(count("issue_watcher", "issue_id = " + issueId)).isZero();
    }

    // ── 첨부 ──

    @Test
    void 첨부는_한_번만_저장되고_내용이_다르면_422이며_파일이_남지_않는다() throws Exception {
        long issueId = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        String attachmentKey = "jira:test.example:attachment:1";
        long before = storedFiles();

        MockHttpServletResponse broken = call(attachRequest(issueId, attachmentKey, png(), "화면 1.png", "0".repeat(64)));
        assertThat(broken.getStatus()).isEqualTo(422);
        assertThat(storedFiles()).isEqualTo(before);

        JsonNode saved = read(attach(issueId, attachmentKey, png(), "화면 1.png"));
        assertThat(saved.get("outcome").asText()).isEqualTo("CREATED");
        assertThat(saved.get("inlineImage").asBoolean()).isTrue();
        JsonNode again = read(attach(issueId, attachmentKey, png(), "화면 1.png"));
        assertThat(again.get("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(again.get("attachmentId")).isEqualTo(saved.get("attachmentId"));
        assertThat(storedFiles()).isEqualTo(before + 1);

        JsonNode seen = read(mvc.perform(get("/api/alm/issues/" + issueId + "/attachments").with(asUser(1, "Alice"))).andReturn().getResponse()).get(0);
        assertThat(seen.get("filename").asText()).isEqualTo("화면 1.png");
        assertThat(seen.get("importedUploaderName").asText()).isEqualTo("박 민");
        assertThat(seen.get("uploadedBy").asLong()).isZero();
        assertThat(seen.get("createdAt").asText()).isEqualTo("2026-09-02T00:00:00Z");
        byte[] bytes = mvc.perform(get("/api/alm/attachments/" + saved.get("attachmentId").asLong() + "/inline").with(asUser(1, "Alice")))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(bytes).isEqualTo(png());
    }

    @Test
    void 상한을_넘는_첨부는_413이고_사람이_지운_첨부는_되살리지_않는다() throws Exception {
        long issueId = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        assertThat(attach(issueId, "jira:test.example:attachment:big", new byte[65_537], "큰 파일.bin").getStatus()).isEqualTo(413);
        // 화면 업로드 상한(20MB)과 무관하게 이관 상한만 본다
        assertThat(attach(issueId, "jira:test.example:attachment:fit", new byte[65_536], "딱 맞음.bin").getStatus()).isEqualTo(200);

        String gone = "jira:test.example:attachment:gone";
        long id = read(attach(issueId, gone, png(), "a.png")).get("attachmentId").asLong();
        mvc.perform(delete("/api/alm/attachments/" + id).with(asUser(1, "Alice")));
        assertThat(read(attach(issueId, gone, png(), "a.png")).get("outcome").asText()).isEqualTo("DELETED");
    }

    // ── 관계 ──

    @Test
    void 상위와_링크를_잇고_순환은_거부하며_사람이_옮긴_상위는_그대로_둔다() throws Exception {
        long first = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        long second = read(upsert(ISSUE_2, issue(13))).get("issueId").asLong();
        JsonNode created = ok(json(put(path("/relations")), fixture("relations-request.json")));
        assertThat(created.get("parents").get(0).get("outcome").asText()).isEqualTo("CREATED");
        assertThat(created.get("links").get(0).get("outcome").asText()).isEqualTo("CREATED");
        assertThat(jdbc.queryForObject("select parent_id from issue where id = ?", Long.class, second)).isEqualTo(first);
        JsonNode again = ok(json(put(path("/relations")), fixture("relations-request.json")));
        assertThat(again.get("links").get(0).get("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(count("issue_link", "source_id = " + first)).isEqualTo(1);

        ObjectNode cycle = JSON.createObjectNode();
        cycle.putArray("links");
        cycle.putArray("parents").addObject().put("childKey", ISSUE_1).put("parentKey", ISSUE_2);
        cycle.withArray("parents").addObject().put("childKey", ISSUE_1).put("parentKey", "jira:test.example:issue:999");
        assertThat(ok(json(put(path("/relations")), cycle)).get("parents"))
                .extracting(p -> p.get("outcome").asText()).containsExactly("REJECTED", "MISSING");

        jdbc.update("update issue set parent_id = null where id = ?", second);
        assertThat(ok(json(put(path("/relations")), fixture("relations-request.json"))).get("parents").get(0).get("outcome").asText())
                .isEqualTo("KEPT");
        // 이슈를 다시 보내도 이어 둔 상위 기록이 사라지지 않는다
        upsert(ISSUE_2, issue(13));
        assertThat(ok(json(put(path("/relations")), fixture("relations-request.json"))).get("parents").get(0).get("outcome").asText())
                .isEqualTo("KEPT");
    }

    // ── 발화 없음·마감 ──

    @Test
    void 가져오는_동안_알림_이벤트_자동화가_하나도_나가지_않고_마감_때_신호_한_번과_감사_한_줄만_남는다() throws Exception {
        // 이슈가 만들어지거나 바뀌면 댓글을 다는 규칙 — 가져오기에는 돌면 안 된다
        MockHttpServletResponse rule = mvc.perform(post("/api/alm/projects/" + project + "/automation/rules").with(asUser(1, "Alice"))
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"name":"모든 이슈에 댓글","enabled":true,"trigger":{"type":"ISSUE_CREATED"},"conditions":[],
                         "actions":[{"type":"COMMENT","body":"자동"}]}""")).andReturn().getResponse();
        assertThat(rule.getStatus()).as(rule.getContentAsString()).isEqualTo(201);
        List<String> signals = new ArrayList<>();
        realtime.onReceive(signal -> { if (signal.projectId() == project) signals.add(signal.event() + "." + signal.kind()); });
        long outbox = count("event_outbox", "true");
        long notified = count("notification", "true");

        long issueId = read(upsert(ISSUE_1, issue(12))).get("issueId").asLong();
        upsert(ISSUE_1, issue(12).put("status", "todo").put("assigneeId", 7));
        ok(json(put(path("/issues/" + issueId + "/comments")), fixture("comments-request.json")));
        attach(issueId, "jira:test.example:attachment:1", png(), "a.png");

        assertThat(count("event_outbox", "true")).isEqualTo(outbox);
        assertThat(events.events()).isEmpty();
        assertThat(count("notification", "true")).isEqualTo(notified);
        assertThat(count("issue_comment", "issue_id = " + issueId)).isEqualTo(1);
        assertThat(count("automation_run", "true")).isZero();
        assertThat(signals).isEmpty();
        // 규칙 자체는 살아 있다 — 사람이 만들면 돈다(위의 0건이 규칙 고장 때문이 아님을 확인한다)
        mvc.perform(post("/api/alm/projects/" + project + "/issues").with(asUser(1, "Alice")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"사람\",\"description\":\"\",\"type\":\"task\",\"priority\":\"medium\"}"));
        assertThat(count("automation_run", "true")).isPositive();
        assertThat(count("event_outbox", "true")).isGreaterThan(outbox);

        ObjectNode done = ((ObjectNode) fixture("complete-request.json")).put("runId", "t-" + project);
        assertThat(call(json(post(path("/complete")), done)).getStatus()).isEqualTo(204);
        assertThat(call(json(post(path("/complete")), done)).getStatus()).isEqualTo(204);
        assertThat(signals).contains("issue.imported");
        assertThat(count("audit_log", "event_type = 'ISSUES_IMPORTED' and project_id = " + project)).isEqualTo(1);
    }

    @Test
    void 보관된_프로젝트는_409_휴지통은_404() throws Exception {
        jdbc.update("update project set archived_at = now() where id = ?", project);
        assertThat(upsert(ISSUE_1, issue(12)).getStatus()).isEqualTo(409);
        jdbc.update("update project set archived_at = null, deleted_at = now() where id = ?", project);
        assertThat(upsert(ISSUE_1, issue(12)).getStatus()).isEqualTo(404);
    }

    @Test
    void 저장하는_본문에는_실행되는_것이_남지_않는다() throws Exception {
        long issueId = read(upsert(ISSUE_1, issue(12).put("description",
                "<p onclick=\"x()\">가</p><script>alert(1)</script><a href=\"javascript:alert(1)\">나</a>"
                        + "<img src=\"https://evil.example/x.png\" onerror=\"x()\"><img src=\"/api/alm/attachments/5/inline\" alt=\"다\">")))
                .get("issueId").asLong();
        assertThat(description(issueId)).isEqualTo("<p>가</p>나<img src=\"/api/alm/attachments/5/inline\" alt=\"다\">");
    }

    // ── 도우미 ──

    private String path(String rest) { return "/internal/alm/import/projects/" + project + rest; }

    private static JsonNode fixture(String name) throws Exception {
        try (InputStream in = ImportApiTest.class.getResourceAsStream("/fixtures/alm-import-api/" + name)) {
            return JSON.readTree(in);
        }
    }

    private static ObjectNode issue(long number) throws Exception {
        return ((ObjectNode) fixture("issue-request.json")).put("number", number);
    }

    private MockHttpServletResponse upsert(String importKey, JsonNode body) throws Exception {
        return call(json(put(path("/issues")), body).header("X-Import-Key", importKey));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, JsonNode body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body.toString());
    }

    private MockHttpServletResponse call(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mvc.perform(request.header("X-Internal-Token", "new-import-token")
                .header("X-Actor-Id", "9").header("X-Import-Source", SOURCE)).andReturn().getResponse();
        response.setCharacterEncoding("UTF-8");
        return response;
    }

    private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = call(request);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return read(response);
    }

    private MockHttpServletResponse attach(long issueId, String importKey, byte[] bytes, String filename) throws Exception {
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        return call(attachRequest(issueId, importKey, bytes, filename, sha));
    }

    private MockHttpServletRequestBuilder attachRequest(long issueId, String importKey, byte[] bytes, String filename, String sha) {
        return put(path("/issues/" + issueId + "/attachments")).contentType(MediaType.APPLICATION_OCTET_STREAM).content(bytes)
                .header("X-Import-Key", importKey).header("X-Content-Sha256", sha)
                .header("X-Filename", encode(filename)).header("X-Author-Id", "0")
                .header("X-Author-Name", encode("박 민")).header("X-Created-At", "2026-09-02T00:00:00Z");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static byte[] png() { return java.util.Base64.getDecoder().decode(PNG_BASE64); }

    private static JsonNode read(MockHttpServletResponse response) throws Exception {
        return JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private String description(long issueId) {
        return jdbc.queryForObject("select description from issue where id = ?", String.class, issueId);
    }

    private long count(String table, String where) {
        Long n = jdbc.queryForObject("select count(*) from " + table + " where " + where, Long.class);
        return n == null ? 0 : n;
    }

    private static long storedFiles() throws Exception {
        Path dir = Path.of("build/test-attachments");
        if (!Files.exists(dir)) return 0;
        try (var files = Files.walk(dir)) { return files.filter(Files::isRegularFile).count(); }
    }

    /** 필드 이름이 같고, 값의 종류(수·글·묶음)가 같다. null은 어느 쪽이든 허용한다 */
    private static void sameShape(JsonNode actual, JsonNode expected) {
        sameShape("$", actual, expected);
    }

    private static void sameShape(String at, JsonNode actual, JsonNode expected) {
        if (actual.isNull() || expected.isNull()) return;
        assertThat(actual.getNodeType()).as(at).isEqualTo(expected.getNodeType());
        if (expected.isObject() && !at.endsWith("statusIdsByType")) {
            assertThat(names(actual)).as(at).isEqualTo(names(expected));
            expected.fieldNames().forEachRemaining(n -> sameShape(at + "." + n, actual.get(n), expected.get(n)));
        }
        if (expected.isArray() && !expected.isEmpty() && !actual.isEmpty()) sameShape(at + "[0]", actual.get(0), expected.get(0));
    }

    private static TreeSet<String> names(JsonNode node) {
        TreeSet<String> names = new TreeSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
