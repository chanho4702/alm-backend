package com.platform.almbackend.schema;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V51(두 글자 검색 곁테이블) — V48 시점의 행을 푼 결과와 트리거가 채운 결과가 둘 다, 어떤 두 글자에 대해서도
 * {@code lower(col) LIKE '%ab%'}와 정확히 같은 행을 고르는지 실제 Postgres에서 본다.
 */
@Testcontainers
class IssueTextGramTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    /** 한글·영문 대소문자·LIKE 와일드카드·줄바꿈·탭·구분자 chr(1)·이모지(서로게이트 쌍)·합자 */
    private static final String[] ALPHABET = {"결", "제", "가", "A", "a", "b", "%", "_", "\\", " ", "\n", "\t", "\u0001",
            "\"", "{", ",", "é", "😀", "1", "-"};

    @Test
    void 두_글자_검색은_기존_행에도_새_행에도_LIKE와_같은_행을_고른다() throws Exception {
        Flyway at48 = flyway("48");
        at48.clean();
        at48.migrate();
        Random random = new Random(49);
        try (Connection db = connect()) {
            long project = insertProject(db);
            insertIssue(db, project, 1, "제", "");
            insertIssue(db, project, 2, "결제", "결");
            insertIssue(db, project, 3, "이관", "첫 줄 끝결\n제 시작");
            insertIssue(db, project, 4, "QA Db 점검", "x".repeat(20_000) + "결제");
            for (int i = 5; i < 60; i++) insertIssue(db, project, i, text(random, 12), text(random, 60));

            flyway("51").migrate();

            assertThat(count(db, "select count(*) from issue_text_gram")).isEqualTo(59);
            assertSameAsLike(db);

            // 트리거 — 새 행, 글이 바뀐 행
            for (int i = 60; i < 90; i++) insertIssue(db, project, i, text(random, 12), text(random, 60));
            for (int i = 5; i < 20; i++) {
                update(db, "update issue set title = ?, description = ? where issue_number = " + i, text(random, 12), text(random, 60));
            }
            assertSameAsLike(db);

            // 삭제는 곁테이블까지 간다
            update(db, "delete from issue where issue_number > 80");
            assertThat(count(db, "select count(*) from issue_text_gram")).isEqualTo(80);
        }
    }

    @Test
    void 순서_번호를_벌려도_스프린트를_섞은_순서는_그대로다() throws Exception {
        Flyway at48 = flyway("48");
        at48.clean();
        at48.migrate();
        try (Connection db = connect()) {
            long project = insertProject(db);
            List<Long> sprints = ids(db, "insert into sprint (project_id, sprint_number, name, state, created_at, updated_at) select "
                    + project + ", n, 'S' || n, 'PLANNED', now(), now() from generate_series(1, 2) n returning id");
            // 큰 백로그 하나와 작은 스프린트 둘 — 그룹마다 1번부터라 번호가 겹친다
            for (int i = 1; i <= 250; i++) insertIssue(db, project, i, "이슈", "");
            for (int s = 0; s < 2; s++) {
                update(db, "update issue set sprint_id = " + sprints.get(s) + ", sort_order = issue_number - " + (220 + s * 15)
                        + " where issue_number > " + (220 + s * 15) + " and issue_number <= " + (235 + s * 15));
            }
            String mixed = "select id from issue order by sort_order, issue_key";
            List<Long> before = ids(db, mixed);

            flyway("50").migrate();

            assertThat(ids(db, mixed)).isEqualTo(before);
            assertThat(ids(db, "select min(b.sort_order - a.sort_order) from issue a join issue b on b.sort_order > a.sort_order"))
                    .containsExactly(1024L);
            assertThat(count(db, "select count(*) from issue where updated_at <> created_at")).isZero();
        }
    }

    @Test
    void 오래_걸리는_마이그레이션이_도는_동안에도_이슈를_읽을_수_있다() throws Exception {
        Flyway at49 = flyway("49");
        at49.clean();
        at49.migrate();
        try (Connection db = connect(); Connection reader = connect()) {
            insertIssue(db, insertProject(db), 1, "결제", "본문");
            update(reader, "set lock_timeout = '2s'");
            db.setAutoCommit(false);
            for (String file : List.of("V50__issue_sort_order_gap.sql", "V51__issue_text_gram.sql")) {
                try (var in = getClass().getResourceAsStream("/db/migration/" + file); var st = db.createStatement()) {
                    st.execute(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
                // 아직 커밋하지 않았다 — 이 파일이 issue에 건 잠금이 전부 살아 있다
                assertThat(count(reader, "select count(*) from issue where title = '결제'")).as(file).isEqualTo(1);
                db.commit();
            }
        }
    }

    @Test
    void 글이_안_바뀐_수정은_곁테이블을_건드리지_않는다() throws Exception {
        Flyway latest = flyway("51");
        latest.clean();
        latest.migrate();
        try (Connection db = connect()) {
            insertIssue(db, insertProject(db), 1, "결제 실패", "본문");
            String before = rowVersion(db);
            // Hibernate처럼 값이 같은 컬럼도 함께 싣는다
            update(db, "update issue set title = title, description = description, issue_key = issue_key, sort_order = 99");
            assertThat(rowVersion(db)).isEqualTo(before);
            update(db, "update issue set title = '결재 실패'");
            assertThat(rowVersion(db)).isNotEqualTo(before);
        }
    }

    private static void assertSameAsLike(Connection db) throws SQLException {
        Set<String> terms = new TreeSet<>(List.of("결제", "없음", "qa", "db", "gr", "r-", "첫 ", "xx", "끝결"));
        for (String a : ALPHABET) for (String b : ALPHABET) terms.add((a + b).toLowerCase(Locale.ROOT));
        int found = 0;
        for (String column : List.of("title", "description", "issue_key")) {
            String grams = (column.equals("issue_key") ? "key" : column) + "_grams";
            for (String term : terms) {
                // 구분자는 검색어에 올 수 없다 — 검색은 앞뒤의 공백·제어 문자를 자른 뒤 두 글자인지 본다
                if (term.indexOf('\u0001') >= 0) continue;
                String like = "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                List<Long> expected = ids(db, "select id from issue where lower(" + column + ") like ? escape '\\' order by id", like);
                assertThat(ids(db, "select issue_id from issue_text_gram where " + grams + " @> array[?::text] order by issue_id", term))
                        .as(column + " ~ [" + term + "]").isEqualTo(expected);
                found += expected.size();
            }
        }
        assertThat(found).isGreaterThan(1000);
    }

    private static String text(Random random, int length) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < length; i++) out.append(ALPHABET[random.nextInt(ALPHABET.length)]);
        return out.toString();
    }

    private static String rowVersion(Connection db) throws SQLException {
        try (var st = db.createStatement(); ResultSet rs = st.executeQuery("select xmin::text || ctid::text from issue_text_gram")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static long insertProject(Connection db) throws SQLException {
        return ids(db, "insert into project (project_key, name, description, created_at, updated_at) "
                + "values ('GR', 'GR', '', now(), now()) returning id").get(0);
    }

    private static void insertIssue(Connection db, long project, int number, String title, String description) throws SQLException {
        update(db, "insert into issue (project_id, issue_number, issue_key, title, description, issue_type, status, priority, "
                + "reporter_id, sort_order, created_at, updated_at) values (" + project + ", " + number + ", 'GR-" + number
                + "', ?, ?, 'task', 'todo', 'medium', 1, " + number + ", now(), now())", title, description);
    }

    private static void update(Connection db, String sql, String... args) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            ps.executeUpdate();
        }
    }

    private static long count(Connection db, String sql) throws SQLException {
        return ids(db, sql).get(0);
    }

    private static List<Long> ids(Connection db, String sql, String... args) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setString(i + 1, args[i]);
            List<Long> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getLong(1));
            }
            return out;
        }
    }

    private static Flyway flyway(String version) {
        return Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .target(MigrationVersion.fromVersion(version)).cleanDisabled(false).load();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }
}
