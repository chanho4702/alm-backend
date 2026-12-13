package com.platform.almbackend.repository;

import com.platform.almbackend.domain.Worklog;
import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;

public interface WorklogRepository extends JpaRepository<Worklog, Long> {
    List<Worklog> findByIssueIdOrderByWorkedOnAscIdAsc(long issueId);

    /** [Worklog, 이슈 키] — 프로젝트의 활성 이슈에 남긴 기록(양 끝 포함). 이슈는 올리지 않고 키만 조인으로 붙인다 */
    @Query("""
            select w, i.key from Worklog w join Issue i on i.id = w.issueId
             where i.projectId = :projectId and i.archivedAt is null and w.workedOn between :since and :until
             order by w.workedOn asc, w.id asc
            """)
    List<Object[]> findProjectRows(@Param("projectId") long projectId, @Param("since") LocalDate since,
                                   @Param("until") LocalDate until);
}
