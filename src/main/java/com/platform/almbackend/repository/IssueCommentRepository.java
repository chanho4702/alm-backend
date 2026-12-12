package com.platform.almbackend.repository;

import com.platform.almbackend.domain.IssueComment;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface IssueCommentRepository extends JpaRepository<IssueComment, Long> {
    List<IssueComment> findByIssueIdOrderByCreatedAtAscIdAsc(long issueId);

    /** 이 트랜잭션에서 처음 읽는 댓글에만 쓴다 — 이미 읽어 둔 엔티티의 값은 다시 채워지지 않는다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from IssueComment c where c.id = :id")
    Optional<IssueComment> findByIdForUpdate(@Param("id") long id);
}
