package com.platform.almbackend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.almbackend.domain.Issue;
import com.platform.almbackend.repository.IssueRepository;
import org.springframework.test.web.servlet.ResultMatcher;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 이슈 응답의 {@code order}는 크기만 뜻이 있다 — 그 값으로 랭크 그룹(프로젝트+스프린트)에서 몇 번째인지 센다(1부터) */
final class TestRank {
    private static final ObjectMapper JSON = new ObjectMapper();

    private TestRank() {}

    static ResultMatcher rank(IssueRepository issues, int expected) {
        return result -> {
            JsonNode dto = JSON.readTree(result.getResponse().getContentAsString());
            Long sprintId = dto.path("sprintId").isNumber() ? dto.get("sprintId").asLong() : null;
            List<Issue> group = issues.findRankGroup(dto.get("projectId").asLong(), sprintId);
            assertThat(group.stream().map(Issue::getSortOrder)).doesNotHaveDuplicates();
            assertThat(group.stream().filter(i -> i.getSortOrder() <= dto.get("order").asLong()).count())
                    .as("순서 " + group.stream().map(i -> i.getKey() + "=" + i.getSortOrder()).toList()).isEqualTo(expected);
        };
    }
}
