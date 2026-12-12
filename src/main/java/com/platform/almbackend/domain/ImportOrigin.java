package com.platform.almbackend.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 외부 원본 항목 하나가 우리 쪽 무엇이 되었는가(V48). (프로젝트, 종류, 원본 키)가 유일하므로 같은 원본을 두 번 보내도
 * 새로 생기지 않는다. {@code lastValues}는 <b>마지막에 가져온 값</b>이다 — 지금 값이 이와 다르면 사람이 고친 것이라
 * 다시 가져와도 덮지 않는다. 항목을 지워도 이 행은 남는다: 사람이 지운 것을 재실행이 되살리지 않게.
 */
@Entity
@Table(name = "alm_import_origin",
        uniqueConstraints = @UniqueConstraint(columnNames = {"project_id", "kind", "import_key"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ImportOrigin {
    public enum Kind { ISSUE, COMMENT, ATTACHMENT, WORKLOG, LINK, WATCHER }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false, updatable = false)
    private Long projectId;

    /** 어느 원본 프로젝트에서 왔는가 — 대조 집계의 묶음 */
    @Column(nullable = false, length = 200, updatable = false)
    private String source;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    private Kind kind;

    @Column(name = "import_key", nullable = false, length = 200, updatable = false)
    private String importKey;

    @Column(name = "target_id", nullable = false, updatable = false)
    private Long targetId;

    @Column(name = "issue_id", nullable = false, updatable = false)
    private Long issueId;

    @Column(name = "last_values", nullable = false, columnDefinition = "text")
    private String lastValues;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public static ImportOrigin of(long projectId, String source, Kind kind, String importKey,
                                  long targetId, long issueId, String lastValues, Instant now) {
        ImportOrigin origin = new ImportOrigin();
        origin.projectId = projectId;
        origin.source = source;
        origin.kind = kind;
        origin.importKey = importKey;
        origin.targetId = targetId;
        origin.issueId = issueId;
        origin.lastValues = lastValues;
        origin.createdAt = now;
        origin.updatedAt = now;
        return origin;
    }

    public void remember(String lastValues, Instant now) {
        if (this.lastValues.equals(lastValues)) return;
        this.lastValues = lastValues;
        this.updatedAt = now;
    }
}
