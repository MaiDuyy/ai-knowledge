package com.security.security.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(name = "wiki_page_revisions", indexes = {
    @Index(name = "idx_wiki_page_rev_page_id", columnList = "wiki_page_id"),
    @Index(name = "idx_wiki_page_rev_slug", columnList = "slug"),
    @Index(name = "idx_wiki_page_rev_page_num", columnList = "wiki_page_id, revision_number")
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WikiPageRevision {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "wiki_page_id", nullable = false)
    private Long wikiPageId;

    @Column(name = "revision_number", nullable = false)
    private Integer revisionNumber;

    @Column(nullable = false, length = 255)
    private String title;

    @Column(nullable = false, length = 255)
    private String slug;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String content;

    @Column(columnDefinition = "TEXT")
    private String summary;

    @Column(name = "change_summary", columnDefinition = "TEXT")
    private String changeSummary;

    @Column(name = "revised_by", length = 100)
    private String revisedBy;

    @Column(name = "workspace_id", length = 50)
    private String workspaceId;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;
}

