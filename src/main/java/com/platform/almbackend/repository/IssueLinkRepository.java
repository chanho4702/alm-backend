package com.platform.almbackend.repository;

import com.platform.almbackend.domain.IssueLink;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface IssueLinkRepository extends JpaRepository<IssueLink, Long> {
    List<IssueLink> findBySourceIdOrTargetId(long sourceId, long targetId);
    long countByType(String type);

    /**
     * 프로젝트에 걸린 링크 — 출발이나 도착이 이 프로젝트이고 양쪽 다 보관되지 않은 것. 두 갈래를 UNION으로 나눠야
     * 출발·도착 인덱스를 각각 탄다(OR면 링크 전체를 훑는다). 프로젝트 안 링크는 양쪽에 걸리므로 UNION이 하나로 합친다.
     */
    String PROJECT_LINKS = """
            select l.id, l.source_id, l.target_id, l.link_type
              from issue s join issue_link l on l.source_id = s.id join issue t on t.id = l.target_id
             where s.project_id = :projectId and s.archived_at is null and t.archived_at is null
            union
            select l.id, l.source_id, l.target_id, l.link_type
              from issue t join issue_link l on l.target_id = t.id join issue s on s.id = l.source_id
             where t.project_id = :projectId and s.archived_at is null and t.archived_at is null
            """;

    @Query(value = PROJECT_LINKS + " order by id limit :max", nativeQuery = true)
    List<IssueLink> findByProject(@Param("projectId") long projectId, @Param("max") int max);

    @Query(value = "select count(*) from (" + PROJECT_LINKS + ") project_links", nativeQuery = true)
    long countByProject(@Param("projectId") long projectId);
}
