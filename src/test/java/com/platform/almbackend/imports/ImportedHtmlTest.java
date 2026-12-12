package com.platform.almbackend.imports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 정화 사례는 migration-service와 같은 파일(html-cases.json)을 본다 — 엔진이 만드는 모양을 ALM이 깎아내지 않는지까지 */
class ImportedHtmlTest {
    @Test
    void 공유_사례를_그대로_지킨다() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/alm-import-api/html-cases.json")) {
            JsonNode cases = new ObjectMapper().readTree(in);
            for (JsonNode c : cases) {
                assertThat(ImportedHtml.sanitize(c.get("html").asText())).as(c.get("name").asText())
                        .isEqualTo(c.get("sanitized").asText());
            }
            assertThat(cases).hasSizeGreaterThan(10);
        }
    }

    @Test
    void 정화는_두_번_해도_같다() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/alm-import-api/html-cases.json")) {
            for (JsonNode c : new ObjectMapper().readTree(in)) {
                String once = ImportedHtml.sanitize(c.get("html").asText());
                assertThat(ImportedHtml.sanitize(once)).isEqualTo(once);
            }
        }
    }
}
