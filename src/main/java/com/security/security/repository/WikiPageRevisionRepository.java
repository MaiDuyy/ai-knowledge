package com.security.security.repository;

import com.security.security.entity.WikiPageRevision;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Repository
public interface WikiPageRevisionRepository extends JpaRepository<WikiPageRevision, Long> {

    List<WikiPageRevision> findByWikiPageIdOrderByRevisionNumberDesc(Long wikiPageId);

    Optional<WikiPageRevision> findByWikiPageIdAndRevisionNumber(Long wikiPageId, Integer revisionNumber);

    long countByWikiPageId(Long wikiPageId);

    @Modifying
    @Transactional
    void deleteByWikiPageId(Long wikiPageId);
}

