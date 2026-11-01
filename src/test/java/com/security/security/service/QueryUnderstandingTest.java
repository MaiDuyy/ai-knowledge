package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.dtorequest.RAGQueryPayload;
import com.security.security.dto.RAGResponseDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class QueryUnderstandingTest {

    @Mock
    private VectorStore vectorStore;

    @Mock
    private ChatClient chatClient;

    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private RAGService ragService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(ragService, "objectMapper", objectMapper);
    }

    @Test
    @DisplayName("Fast-path: Greeting and chitchat detected instantly without LLM or vectorStore")
    void testDetectFastPathIntent() {
        assertThat(ragService.detectFastPathIntent("Xin chào")).isEqualTo(QueryIntent.GREETING);
        assertThat(ragService.detectFastPathIntent("chào bạn!")).isEqualTo(QueryIntent.GREETING);
        assertThat(ragService.detectFastPathIntent("Hello")).isEqualTo(QueryIntent.GREETING);
        assertThat(ragService.detectFastPathIntent("cảm ơn bạn nhé")).isEqualTo(QueryIntent.CHITCHAT);
        assertThat(ragService.detectFastPathIntent("bạn là ai?")).isEqualTo(QueryIntent.CHITCHAT);

        // Factual domain queries should return null (pass through to RAG)
        assertThat(ragService.detectFastPathIntent("Chính sách mật khẩu công ty là gì?")).isNull();
        assertThat(ragService.detectFastPathIntent("Quy trình xin nghỉ phép")).isNull();
    }

    @Test
    @DisplayName("Heuristic intent classification correctly routes query intent")
    void testClassifyIntentHeuristically() {
        assertThat(ragService.classifyIntentHeuristically("Tóm tắt chính sách làm việc từ xa"))
                .isEqualTo(QueryIntent.SUMMARIZATION);
        assertThat(ragService.classifyIntentHeuristically("So sánh hợp đồng lao động thử việc và chính thức"))
                .isEqualTo(QueryIntent.COMPARISON);
        assertThat(ragService.classifyIntentHeuristically("Lỗi không kết nối được mạng VPN nội bộ, cách khắc phục"))
                .isEqualTo(QueryIntent.TROUBLESHOOTING);
        assertThat(ragService.classifyIntentHeuristically("Định mức công tác phí quý 3"))
                .isEqualTo(QueryIntent.FACTUAL_RAG);
    }

    @Test
    @DisplayName("Salvage structured query output restores truncated or malformed JSON")
    void testSalvageStructuredQueryOutput() {
        // 1. Well-formed JSON
        String validJson = "{\"rewriteQuery\": \"Chính sách bảo mật VPN\", \"intent\": \"TROUBLESHOOTING\"}";
        RAGService.QueryUnderstandingResult res1 = ragService.salvageStructuredQueryOutput(validJson, "VPN");
        assertThat(res1.effectiveQuery()).isEqualTo("Chính sách bảo mật VPN");
        assertThat(res1.intent()).isEqualTo(QueryIntent.TROUBLESHOOTING);

        // 2. Truncated JSON without closing brace
        String truncatedJson = "{\"rewriteQuery\": \"Quy trình phê duyệt ngân sách\", \"intent\": \"FACTUAL_RAG\"";
        RAGService.QueryUnderstandingResult res2 = ragService.salvageStructuredQueryOutput(truncatedJson, "ngân sách");
        assertThat(res2.effectiveQuery()).isEqualTo("Quy trình phê duyệt ngân sách");
        assertThat(res2.intent()).isEqualTo(QueryIntent.FACTUAL_RAG);

        // 3. Complete failure fallback to original query
        RAGService.QueryUnderstandingResult res3 = ragService.salvageStructuredQueryOutput("Plain text error from model", "câu hỏi gốc");
        assertThat(res3.effectiveQuery()).isEqualTo("câu hỏi gốc");
    }

    @Test
    @DisplayName("Zero-LLM heuristic query expansion splits conjunctions and extracts quoted phrases")
    void testExpandQueryHeuristically() {
        String complexQuery = "Chính sách \"mật khẩu VPN\" và quy trình cấp quyền truy cập sản xuất là gì?";
        List<String> subQueries = ragService.expandQueryHeuristically(complexQuery);

        assertThat(subQueries).isNotEmpty();
        assertThat(subQueries).anyMatch(s -> s.contains("mật khẩu VPN"));
        assertThat(subQueries).anyMatch(s -> s.contains("quy trình cấp quyền truy cập sản xuất"));
    }

    @Test
    @DisplayName("performRAGQuery short-circuits on Greeting with 0 vector searches")
    void testPerformRAGQuery_GreetingShortCircuit() {
        RAGQueryPayload payload = RAGQueryPayload.builder()
                .query("Xin chào!")
                .userId("user-123")
                .build();

        RAGResponseDTO response = ragService.performRAGQuery(payload);

        assertThat(response).isNotNull();
        assertThat(response.getConfidence()).isEqualTo("HIGH");
        assertThat(response.getConfidenceScore()).isEqualTo(1.0);
        assertThat(response.getSources()).isEmpty();
        assertThat(response.getMetadata()).containsEntry("fast_path", true);
        assertThat(response.getMetadata()).containsEntry("intent", "GREETING");

        // Verify vector store was NEVER invoked
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }
}
