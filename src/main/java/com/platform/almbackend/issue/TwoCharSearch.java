package com.platform.almbackend.issue;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.hibernate.query.criteria.HibernateCriteriaBuilder;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * 두 글자 부분일치를 인덱스로 — V51 {@code issue_text_gram}(이어진 두 글자 배열 + GIN)을 탄다. pg_trgm(V42)은 세 글자부터라
 * "결제" 같은 검색어에는 전체를 읽는다. 서버 검색({@code text})과 AQL({@code ~})이 같이 쓴다.
 *
 * <p>{@code lower(col) like '%ab%'}와 고르는 행이 정확히 같다. 검색어가 두 글자가 아니거나 테이블이 없으면(H2 테스트)
 * null을 돌려주고, 부르는 쪽은 예전 LIKE 조건을 쓴다.
 */
@Component
@RequiredArgsConstructor
public class TwoCharSearch {

    public enum Field {
        TITLE("title_grams"), DESCRIPTION("description_grams"), KEY("key_grams");

        private final String column;

        Field(String column) { this.column = column; }
    }

    private final JdbcTemplate jdbc;
    /** 한 번 확인한 값 — 스키마는 떠 있는 동안 바뀌지 않는다(Flyway는 기동 때만 돈다) */
    private volatile Boolean available;

    /**
     * @param issueId 이슈 id 경로
     * @param term    앞뒤 공백을 자르고 소문자로 바꾼 검색어(LIKE 이스케이프 전)
     * @param fields  하나라도 맞으면 참인 필드들
     */
    public Predicate contains(CriteriaBuilder cb, Expression<Long> issueId, String term, Field... fields) {
        // 이모지처럼 char 둘짜리 글자가 있어 코드포인트로 센다 — Postgres도 그렇게 센다
        if (term.codePointCount(0, term.length()) != 2 || !available()) return null;
        String match = Arrays.stream(fields)
                .map(f -> "g." + f.column + " @> array[cast(? as text)]")
                .collect(Collectors.joining(" or "));
        HibernateCriteriaBuilder hcb = (HibernateCriteriaBuilder) cb;
        Expression<?>[] args = new Expression<?>[fields.length + 1];
        args[0] = issueId;
        Arrays.fill(args, 1, args.length, hcb.value(term));
        return cb.isTrue(hcb.sql("(? in (select g.issue_id from issue_text_gram g where " + match + "))",
                Boolean.class, args));
    }

    private boolean available() {
        Boolean known = available;
        if (known == null) {
            known = jdbc.execute((ConnectionCallback<Boolean>) connection -> {
                if (!"PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) return false;
                try (var statement = connection.createStatement();
                     var row = statement.executeQuery("select to_regclass('issue_text_gram') is not null")) {
                    return row.next() && row.getBoolean(1);
                }
            });
            available = known;
        }
        return known;
    }
}
