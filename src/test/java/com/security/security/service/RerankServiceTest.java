package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("RerankService Overhaul & MMR Tests")
class RerankServiceTest {

    @Mock
    private ChatModel chatModel;

    private ObjectMapper objectMapper = new ObjectMapper();

    private RerankService rerankService;

    @BeforeEach
    void setUp() {
        rerankService = new RerankService(chatModel, objectMapper);
        ReflectionTestUtils.setField(rerankService, "rerankEnabled", true);
        ReflectionTestUtils.setField(rerankService, "rerankTopN", 2);
        ReflectionTestUtils.setField(rerankService, "rerankThreshold", 0.25);
        ReflectionTestUtils.setField(rerankService, "wikiBoost", 1.3);
        ReflectionTestUtils.setField(rerankService, "mmrLambda", 0.7);
    }

    @Test
    @DisplayName("cleanPassageForRerank removes Context header, reformats image markers and preserves up to 1500 chars")
    void testCleanPassageForRerank() {
        String longText = "[Context: Workspace: IT | Dept: Sec | Path: /policies] "
                + "Overview of system.\n"
                + "![Network Diagram](image://550e8400-e29b-41d4-a716-446655440000)\n"
                + "A".repeat(1200) + " TARGET_CHAR_1200 " + "B".repeat(200);

        Document doc = Document.builder()
                .text(longText)
                .metadata(Map.of("chunkTitle", "Security Architecture"))
                .build();

        String cleaned = rerankService.cleanPassageForRerank(doc);

        assertThat(cleaned).doesNotContain("[Context: Workspace: IT");
        assertThat(cleaned).contains("[Ảnh: Network Diagram]");
        assertThat(cleaned).contains("TARGET_CHAR_1200");
        assertThat(cleaned.length()).isLessThanOrEqualTo(1550);
    }

    @Test
    @DisplayName("WikiBoost boosts wiki pages by 1.3x over raw text chunks with same LLM score")
    void testWikiBoostRanksWikiHigher() {
        // Mock LLM returning equal score [8, 8, 8]
        when(chatModel.call(anyString())).thenReturn("[8, 8, 8]");

        Document textDoc = Document.builder()
                .id("doc-raw")
                .text("Raw source document text about firewall rules")
                .metadata(new HashMap<>(Map.of("chunkType", "TEXT", "effectiveScore", 0.70)))
                .score(0.70)
                .build();

        Document wikiDoc = Document.builder()
                .id("doc-wiki")
                .text("Curated Wiki knowledge base page on firewall configuration")
                .metadata(new HashMap<>(Map.of("type", "wiki", "wikiPageId", "101", "effectiveScore", 0.70)))
                .score(0.70)
                .build();

        Document otherDoc = Document.builder()
                .id("doc-other")
                .text("Miscellaneous server log notes")
                .metadata(new HashMap<>(Map.of("chunkType", "TEXT", "effectiveScore", 0.50)))
                .score(0.50)
                .build();

        List<Document> reranked = rerankService.rerank("firewall setup", List.of(textDoc, wikiDoc, otherDoc));

        assertThat(reranked).isNotEmpty();
        // Wiki document should be ranked #1 due to 1.3x boost
        assertThat(reranked.get(0).getId()).isEqualTo("doc-wiki");
        assertThat(reranked.get(0).getScore()).isGreaterThan(reranked.get(1).getScore());
    }

    @Test
    @DisplayName("Greedy MMR penalizes near-duplicate content and chooses diverse candidate")
    void testMMRSelectionPenalizesDuplicates() {
        // 3 candidates: doc1 and doc2 are 95% identical. doc3 is distinct.
        // LLM gives: doc1 = 9, doc2 = 9, doc3 = 7.
        when(chatModel.call(anyString())).thenReturn("[9, 9, 7]");

        String identicalContent = "PostgreSQL pgvector supports IVFFlat and HNSW indexes for approximate nearest neighbor search.";
        Document doc1 = Document.builder()
                .id("doc-1")
                .text(identicalContent + " Variant alpha.")
                .metadata(new HashMap<>(Map.of("effectiveScore", 0.85)))
                .score(0.85)
                .build();

        Document doc2 = Document.builder()
                .id("doc-2")
                .text(identicalContent + " Variant beta.")
                .metadata(new HashMap<>(Map.of("effectiveScore", 0.84)))
                .score(0.84)
                .build();

        Document doc3 = Document.builder()
                .id("doc-3")
                .text("MongoDB Atlas Search uses Lucene engine with BM25 keyword matching.")
                .metadata(new HashMap<>(Map.of("effectiveScore", 0.72)))
                .score(0.72)
                .build();

        // TopN is 2
        List<Document> reranked = rerankService.rerank("indexing engines", List.of(doc1, doc2, doc3));

        assertThat(reranked).hasSize(2);
        // doc1 is picked first (highest score)
        assertThat(reranked.get(0).getId()).isEqualTo("doc-1");
        // doc3 should be picked second instead of duplicate doc2 due to MMR diversity
        assertThat(reranked.get(1).getId()).isEqualTo("doc-3");
    }
}

