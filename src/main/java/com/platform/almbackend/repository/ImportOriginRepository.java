package com.platform.almbackend.repository;

import com.platform.almbackend.domain.ImportOrigin;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ImportOriginRepository extends JpaRepository<ImportOrigin, Long> {
    Optional<ImportOrigin> findByProjectIdAndKindAndImportKey(long projectId, ImportOrigin.Kind kind, String importKey);

    List<ImportOrigin> findByProjectIdAndKindAndImportKeyIn(long projectId, ImportOrigin.Kind kind, Collection<String> importKeys);

    /** 링크 반대편은 다른 프로젝트로 가져온 이슈일 수 있다 */
    List<ImportOrigin> findByProjectIdNotAndKindAndImportKeyIn(long projectId, ImportOrigin.Kind kind, Collection<String> importKeys);

    List<ImportOrigin> findByProjectIdAndKindAndTargetIdIn(long projectId, ImportOrigin.Kind kind, Collection<Long> targetIds);
}
