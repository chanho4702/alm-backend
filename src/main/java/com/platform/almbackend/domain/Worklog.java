package com.platform.almbackend.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

@Entity
@Table(name = "worklog")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Worklog {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "issue_id", nullable = false, updatable = false)
    private Long issueId;

    @Column(name = "author_id", nullable = false, updatable = false)
    private Long authorId;

    @Column(nullable = false, precision = 8, scale = 2)
    private BigDecimal hours;

    @Column(nullable = false, length = 500)
    private String comment;

    @Column(name = "worked_on", nullable = false)
    private LocalDate workedOn;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** 외부 이관 — 우리 구성원과 짝지어지지 않은 원래 작성자 이름(V48). 있으면 authorId는 0이다 */
    @Column(name = "imported_author_name", length = 200, updatable = false)
    private String importedAuthorName;

    public Worklog withImportedAuthor(String name) {
        this.importedAuthorName = name;
        return this;
    }

    public static Worklog of(long issueId, long authorId, BigDecimal hours, String comment,
                             LocalDate workedOn, Instant createdAt) {
        Worklog worklog = new Worklog();
        worklog.issueId = issueId;
        worklog.authorId = authorId;
        worklog.hours = hours;
        worklog.comment = comment == null ? "" : comment;
        worklog.workedOn = workedOn;
        worklog.createdAt = createdAt;
        return worklog;
    }
}
