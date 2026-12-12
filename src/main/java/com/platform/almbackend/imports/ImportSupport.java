package com.platform.almbackend.imports;

import com.platform.almbackend.domain.ImportOrigin;
import com.platform.almbackend.domain.Project;
import com.platform.almbackend.issue.IssueLocks;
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
    private final IssueLocks locks;

    /** 휴지통이면 404, 보관이면 409 — 보관은 읽기 전용이다 */
    Project requireWritable(long projectId) {
        return writable(projects.findById(projectId)
                .orElseThrow(() -> new NotFoundException("프로젝트를 찾을 수 없습니다: " + projectId)));
    }

    /**
     * 쓰기 트랜잭션의 첫 줄 — 프로젝트 행을 잠근 <b>뒤의</b> 값으로 판정한다. 잠그기 전에 보면 기다리는 사이 끝난 보관·휴지통
     * 이동을 놓친다. 잠금 순서는 화면 경로와 같은 프로젝트 → 이슈 → 항목이다(원장 INSERT의 외래 키도 프로젝트 행을 잡으므로,
     * 이슈를 먼저 잠그면 화면의 정렬·수정과 서로 물린다).
     */
    Project lockWritable(long projectId) { return writable(locks.lockProject(projectId)); }

    /** 이슈 하나 안에서 끝나는 쓰기용 — 다른 이슈로 가는 묶음과 나란히 돈다 */
    Project shareWritable(long projectId) { return writable(locks.shareProject(projectId)); }

    private static Project writable(Project project) {
        if (project.getDeletedAt() != null) throw new NotFoundException("프로젝트를 찾을 수 없습니다: " + project.getId());
        if (project.isArchived()) throw new ConflictException("보관된 프로젝트에는 가져올 수 없습니다");
        return project;
    }

    /** 원본 항목은 처음 붙은 이슈에 남는다 — 다른 이슈 주소로 온 같은 키는 남의 항목을 고치는 길이 된다 */
    static void requireSameIssue(ImportOrigin origin, long issueId) {
        if (origin.getIssueId() != issueId) {
            throw new ConflictException("다른 이슈로 가져온 항목입니다: " + origin.getImportKey());
        }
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
