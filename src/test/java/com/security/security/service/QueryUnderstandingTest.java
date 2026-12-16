package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.client.WorkspaceServiceClient;
import com.security.security.repository.EmbeddingRepository;
import com.security.security.repository.WikiLinkRepository;
import com.security.security.repository.WikiPageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class QueryUnderstandingTest {

    @Mock
    private VectorStore vectorStore;

    @Mock
    private ChatClient chatClient;

    @Mock
    private DocumentService documentService;

    @Mock
    private ConversationService conversationService;

    @Mock
    private ChatMemory chatMemory;

    @Mock
    private WorkspaceServiceClient workspaceServiceClient;

    @Mock
    private WikiPageRepository wikiPageRepository;

    @Mock
    private WikiLinkRepository wikiLinkRepository;

    @Mock
    private EmbeddingRepository embeddingRepository;

    @Mock
    private KeywordSearchService keywordSearchService;

    @Mock
    private RerankService rerankService;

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
    @DisplayName("Short-circuit: understandQuery returns fastPath for greeting without calling LLM")
    void testShortCircuitGreeting() {
        RAGService.QueryUnderstandingResult result = ragService.understandQuery("Xin chào bạn!", null);

        assertThat(result).isNotNull();
        assertThat(result.intent()).isEqualTo(QueryIntent.GREETING);
        assertThat(result.fastPath()).isTrue();
        assertThat(result.effectiveQuery()).isEqualTo("Xin chào bạn!");
    }
}
