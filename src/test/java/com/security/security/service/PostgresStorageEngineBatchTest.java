package com.security.security.service;

import com.security.security.dto.StorageSearchHit;
import com.security.security.dtorequest.RAGQueryPayload.UserPermissionContext;
import com.security.security.entity.Document;
import com.security.security.entity.Embedding;
import com.security.security.entity.enumeration.SecurityClassification;
import com.security.security.repository.DocumentRepository;
import com.security.security.repository.EmbeddingRepository;
import com.security.security.repository.WikiLinkRepository;
import com.security.security.repository.WikiPageRepository;
import com.security.security.service.impl.PostgresStorageEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PostgresStorageEngineBatchTest {

    @Mock
    private DocumentRepository documentRepository;
    @Mock
    private EmbeddingRepository embeddingRepository;
    @Mock
    private WikiPageRepository wikiPageRepository;
    @Mock
    private WikiLinkRepository wikiLinkRepository;

    private PostgresStorageEngine postgresStorageEngine;

    @BeforeEach
    void setUp() {
        postgresStorageEngine = new PostgresStorageEngine(
                documentRepository, embeddingRepository, wikiPageRepository, wikiLinkRepository
        );
    }

    @Test
    @DisplayName("similaritySearch eliminates N+1 queries by calling findByDocumentIdIn once for all accessible documents")
    void testSimilaritySearchBatchRetrieval() {
        // Setup 3 accessible documents
        Document doc1 = Document.builder().id(101L).workspaceId("ws-1").securityClassification(SecurityClassification.PUBLIC).build();
        Document doc2 = Document.builder().id(102L).workspaceId("ws-1").securityClassification(SecurityClassification.PUBLIC).build();
        Document doc3 = Document.builder().id(103L).workspaceId("ws-1").securityClassification(SecurityClassification.PUBLIC).build();

        when(documentRepository.findAll()).thenReturn(List.of(doc1, doc2, doc3));

        Embedding emb1 = Embedding.builder().id(1L).documentId(101L).chunkIndex(0).chunkTitle("Title 1").chunkText("Text 1").embedding("[1.0, 0.0]").tokenCount(10).build();
        Embedding emb2 = Embedding.builder().id(2L).documentId(102L).chunkIndex(0).chunkTitle("Title 2").chunkText("Text 2").embedding("[0.8, 0.6]").tokenCount(10).build();
        Embedding emb3 = Embedding.builder().id(3L).documentId(103L).chunkIndex(0).chunkTitle("Title 3").chunkText("Text 3").embedding("[0.0, 1.0]").tokenCount(10).build();

        when(embeddingRepository.findByDocumentIdIn(any(Collection.class)))
                .thenReturn(List.of(emb1, emb2, emb3));

        UserPermissionContext context = new UserPermissionContext();
        context.setWorkspaceId("ws-1");
        context.setRoles(List.of("ADMIN"));
        context.setRoleLevel(1);

        List<Double> queryVector = List.of(1.0, 0.0);
        List<StorageSearchHit> hits = postgresStorageEngine.similaritySearch("test query", queryVector, 10, context);

        assertNotNull(hits);
        assertEquals(3, hits.size());
        assertEquals(101L, hits.get(0).getDocumentId()); // Cosine sim 1.0
        assertEquals(1.0, hits.get(0).getScore(), 0.001);

        // Verify batch method was called exactly once and N+1 method was NEVER called
        verify(embeddingRepository, times(1)).findByDocumentIdIn(any(Collection.class));
        verify(embeddingRepository, never()).findByDocumentId(anyLong());
    }
}

