package com.platform.almbackend.imports;

import com.platform.almbackend.domain.Project;
import com.platform.almbackend.repository.ProjectRepository;
import com.platform.common.error.ConflictException;
import com.platform.common.error.NotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;

/** 가져오기 쓰기 경로가 함께 쓰는 작은 규칙 */
@Component
@RequiredArgsConstructor
class ImportSupport {
    static final String UNKNOWN_AUTHOR = "알 수 없는 사용자";
    private static final Pattern PRINTABLE = Pattern.compile("[\\x21-\\x7e]{1,200}");

    private final ProjectRepository projects;

    /** 휴지통이면 404, 보관이면 409 — 보관은 읽기 전용이다 */
    Project requireWritable(long projectId) {
        Project project = projects.findById(projectId)
                .orElseThrow(() -> new NotFoundException("프로젝트를 찾을 수 없습니다: " + projectId));
        if (project.isArchived()) throw new ConflictException("보관된 프로젝트에는 가져올 수 없습니다");
        return project;
    }

    /** 원본 키·출처는 공백 없는 ASCII 200자까지 — 헤더·로그·인덱스에 그대로 실린다 */
    static String requireKey(String value, String what) {
        if (value == null || !PRINTABLE.matcher(value).matches()) {
            throw new IllegalArgumentException(what + " 값이 올바르지 않습니다");
        }
        return value;
    }

    /** 짝지은 구성원이 있으면 이름을 저장하지 않는다 — 화면은 구성원 이름을 쓴다 */
    static String authorName(long memberId, String name) {
        if (memberId > 0) return null;
        String trimmed = name == null ? "" : name.strip();
        if (trimmed.isEmpty()) return UNKNOWN_AUTHOR;
        return trimmed.length() > 200 ? trimmed.substring(0, 200) : trimmed;
    }

    static Instant now() { return micros(Instant.now()); }

    /** DB(timestamptz)가 담는 정밀도까지만 */
    static Instant micros(Instant at) { return at == null ? null : at.truncatedTo(ChronoUnit.MICROS); }

    static Timestamp timestamp(Instant at) { return at == null ? null : Timestamp.from(micros(at)); }
}
