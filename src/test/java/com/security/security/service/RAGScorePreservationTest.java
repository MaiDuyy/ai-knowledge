package com.security.security.service;

import com.security.security.entity.Embedding;
import com.security.security.entity.enumeration.ChunkType;
import com.security.security.repository.EmbeddingRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.document.Document;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("RAG Score Preservation & Parent-Child Deduplication Tests")
class RAGScorePreservationTest {

    @Mock
    private EmbeddingRepository embeddingRepository;

    @InjectMocks
    private RAGService ragService;

    @Test
    @DisplayName("Child chunk expanded to PARENT_TEXT preserves effectiveScore and doc score")
    void testChildExpandedToParentPreservesScore() throws Exception {
        Long parentId = 999L;
        Embedding parentEmbedding = Embedding.builder()
                .id(parentId)
                .documentId(50L)
                .chunkIndex(-1)
                .chunkTitle("Parent Section Title")
                .chunkText("This is the full comprehensive parent section text covering all topics.")
                .chunkType(ChunkType.PARENT_TEXT)
                .build();

        when(embeddingRepository.findById(parentId)).thenReturn(Optional.of(parentEmbedding));

        Map<String, Object> meta = new HashMap<>();
        meta.put("documentId", "50");
        meta.put("chunkIndex", "2");
        meta.put("parentId", parentId.toString());
        meta.put("vectorScore", 0.82);
        meta.put("effectiveScore", 0.82);

        Document childDoc = Document.builder()
                .text("Child snippet")
                .metadata(meta)
                .score(0.82)
                .build();

        Method expandMethod = RAGService.class.getDeclaredMethod("expandParentChildContext", List.class);
        expandMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> expanded = (List<Document>) expandMethod.invoke(ragService, List.of(childDoc));

        assertThat(expanded).hasSize(1);
        Document resultDoc = expanded.get(0);
        assertThat(resultDoc.getText()).isEqualTo("This is the full comprehensive parent section text covering all topics.");
        assertThat(resultDoc.getScore()).isEqualTo(0.82);
        assertThat(resultDoc.getMetadata().get("effectiveScore")).isEqualTo(0.82);
        assertThat(resultDoc.getMetadata().get("chunkType")).isEqualTo(ChunkType.PARENT_TEXT.name());
        assertThat(resultDoc.getMetadata().get("chunkTitle")).isEqualTo("Parent Section Title");
    }

    @Test
    @DisplayName("Multiple child chunks with same parentId are deduplicated into 1 parent with max score")
    void testMultipleChildrenSameParentDeduplicatedWithMaxScore() throws Exception {
        Long parentId = 888L;
        Embedding parentEmbedding = Embedding.builder()
                .id(parentId)
                .documentId(60L)
                .chunkIndex(-1)
                .chunkTitle("Unified Parent Section")
                .chunkText("Full parent text content.")
                .chunkType(ChunkType.PARENT_TEXT)
                .build();

        when(embeddingRepository.findById(parentId)).thenReturn(Optional.of(parentEmbedding));

        Map<String, Object> meta1 = new HashMap<>();
        meta1.put("documentId", "60");
        meta1.put("chunkIndex", "1");
        meta1.put("parentId", parentId.toString());
        meta1.put("effectiveScore", 0.75);

        Document child1 = Document.builder()
                .text("Child snippet 1")
                .metadata(meta1)
                .score(0.75)
                .build();

        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("documentId", "60");
        meta2.put("chunkIndex", "2");
        meta2.put("parentId", parentId.toString());
        meta2.put("effectiveScore", 0.88);

        Document child2 = Document.builder()
                .text("Child snippet 2")
                .metadata(meta2)
                .score(0.88)
                .build();

        Method expandMethod = RAGService.class.getDeclaredMethod("expandParentChildContext", List.class);
        expandMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> expanded = (List<Document>) expandMethod.invoke(ragService, List.of(child1, child2));

        // Deduplication check: exactly 1 parent document instead of 2
        assertThat(expanded).hasSize(1);
        Document resultDoc = expanded.get(0);
        assertThat(resultDoc.getText()).isEqualTo("Full parent text content.");
        // Score preservation check: max(0.75, 0.88) = 0.88
        assertThat(resultDoc.getScore()).isEqualTo(0.88);
        assertThat(resultDoc.getMetadata().get("effectiveScore")).isEqualTo(0.88);
    }

    @Test
    @DisplayName("computeConfidence reads effectiveScore and excludes wiki-graph-extension from dilution")
    void testComputeConfidenceWithEffectiveScoreAndGraphFilter() throws Exception {
        Map<String, Object> metaDirect1 = new HashMap<>();
        metaDirect1.put("effectiveScore", 0.85);

        Document directDoc1 = Document.builder()
                .text("Direct Doc 1")
                .metadata(metaDirect1)
                .score(0.85)
                .build();

        Map<String, Object> metaDirect2 = new HashMap<>();
        metaDirect2.put("effectiveScore", 0.78);

        Document directDoc2 = Document.builder()
                .text("Direct Doc 2")
                .metadata(metaDirect2)
                .score(0.78)
                .build();

        // Graph extension document with low score (should NOT pull down confidence)
        Map<String, Object> metaGraph = new HashMap<>();
        metaGraph.put("type", "wiki-graph-extension");
        metaGraph.put("effectiveScore", 0.10);

        Document graphDoc = Document.builder()
                .text("Graph extension doc")
                .metadata(metaGraph)
                .score(0.10)
                .build();

        Method confMethod = RAGService.class.getDeclaredMethod("computeConfidence", List.class);
        confMethod.setAccessible(true);

        Object confResult = confMethod.invoke(ragService, List.of(directDoc1, directDoc2, graphDoc));
        assertThat(confResult).isNotNull();

        // Level should be HIGH (blended >= 0.65 with 2 direct docs)
        Method levelMethod = confResult.getClass().getMethod("level");
        Method scoreMethod = confResult.getClass().getMethod("score");

        String level = (String) levelMethod.invoke(confResult);
        double score = (double) scoreMethod.invoke(confResult);

        assertThat(level).isEqualTo("HIGH");
        assertThat(score).isGreaterThanOrEqualTo(0.75);
    }

    @Test
    @DisplayName("mergeAdjacentSiblingChunks merges consecutive chunks without parentId from same document")
    void testMergeAdjacentSiblingChunks() throws Exception {
        Map<String, Object> meta1 = new HashMap<>();
        meta1.put("documentId", "77");
        meta1.put("chunkIndex", "2");
        meta1.put("effectiveScore", 0.70);

        Document chunk1 = Document.builder()
                .id("c-1")
                .text("First section of flat text.")
                .metadata(meta1)
                .score(0.70)
                .build();

        Map<String, Object> meta2 = new HashMap<>();
        meta2.put("documentId", "77");
        meta2.put("chunkIndex", "3");
        meta2.put("effectiveScore", 0.86);

        Document chunk2 = Document.builder()
                .id("c-2")
                .text("Second adjacent section of flat text.")
                .metadata(meta2)
                .score(0.86)
                .build();

        Map<String, Object> meta3 = new HashMap<>();
        meta3.put("documentId", "99");
        meta3.put("chunkIndex", "0");
        meta3.put("effectiveScore", 0.65);

        Document chunk3 = Document.builder()
                .id("c-3")
                .text("Unrelated document content.")
                .metadata(meta3)
                .score(0.65)
                .build();

        Method mergeMethod = RAGService.class.getDeclaredMethod("mergeAdjacentSiblingChunks", List.class);
        mergeMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<Document> merged = (List<Document>) mergeMethod.invoke(ragService, List.of(chunk1, chunk2, chunk3));

        assertThat(merged).hasSize(2);
        Document mergedDoc = merged.get(0);
        assertThat(mergedDoc.getText()).isEqualTo("First section of flat text.\n\nSecond adjacent section of flat text.");
        assertThat(mergedDoc.getScore()).isEqualTo(0.86);
        assertThat(mergedDoc.getMetadata().get("effectiveScore")).isEqualTo(0.86);
        assertThat(mergedDoc.getMetadata().get("chunkIndex")).isEqualTo("2-3");
    }
}

