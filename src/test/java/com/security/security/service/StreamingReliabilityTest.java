package com.security.security.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.ai.config.GeminiOptionsHelper;
import com.security.security.client.MessagingServiceClient;
import com.security.security.client.WorkspaceServiceClient;
import com.security.security.dtorequest.RAGQueryPayload;
import com.security.security.provider.GeminiProvider;
import com.security.security.provider.LlmFactory;
import com.security.security.provider.LlmProvider;
import com.security.security.provider.LlmStreamTruncatedException;
import com.security.security.repository.WikiPageDraftRepository;
import com.security.security.repository.WikiPageRepository;
import com.security.security.resource.SseStreamHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("AI Streaming Reliability & FinishReason Validation Tests")
class StreamingReliabilityTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ChatResponse responseChunk(String text, String finishReason) {
        ChatGenerationMetadata meta = finishReason != null
                ? ChatGenerationMetadata.builder().finishReason(finishReason).build()
                : ChatGenerationMetadata.NULL;
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text), meta)));
    }

    @Test
    @DisplayName("extractTextAndValidateFinishReason completes normally on STOP and errors on MAX_TOKENS")
    void extractTextValidatesFinishReason() {
        Flux<ChatResponse> normal = Flux.just(
                responseChunk("{\"summary\":\"Xin ", null),
                responseChunk("chào\"}", "STOP")
        );
        List<String> okTokens = GeminiOptionsHelper
                .extractTextAndValidateFinishReason(normal, "test")
                .collectList()
                .block();
        assertThat(okTokens).containsExactly("{\"summary\":\"Xin ", "chào\"}");

        Flux<ChatResponse> truncated = Flux.just(
                responseChunk("{\"summary\":\"Đứt giữa", null),
                responseChunk(" chừng", "MAX_TOKENS")
        );
        List<String> receivedBeforeError = new ArrayList<>();
        assertThatThrownBy(() -> GeminiOptionsHelper
                .extractTextAndValidateFinishReason(truncated, "test")
                .doOnNext(receivedBeforeError::add)
                .collectList()
                .block())
                .isInstanceOf(LlmStreamTruncatedException.class)
                .extracting(e -> ((LlmStreamTruncatedException) e).getFinishReason())
                .isEqualTo("MAX_TOKENS");
        assertThat(receivedBeforeError).containsExactly("{\"summary\":\"Đứt giữa", " chừng");
    }

    @Test
    @DisplayName("GeminiProvider propagates stream errors instead of swallowing into Flux.empty() and configures maxOutputTokens + thinking")
    void geminiProviderPropagatesErrorsAndConfiguresOptions() {
        AtomicReference<GoogleGenAiChatOptions> capturedOpts = new AtomicReference<>();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.getOptions()).thenReturn(GoogleGenAiChatOptions.builder().model("gemini-3.1-flash-lite").build());
        when(chatModel.stream(any(Prompt.class))).thenAnswer(inv -> {
            Prompt p = inv.getArgument(0);
            capturedOpts.set((GoogleGenAiChatOptions) p.getOptions());
            return Flux.concat(
                    Flux.just(responseChunk("{\"summary\":\"partial", null)),
                    Flux.error(new RuntimeException("503 Service Unavailable"))
            );
        });

        ChatClient chatClient = ChatClient.builder(chatModel).build();
        ChatMemory chatMemory = mock(ChatMemory.class);
        when(chatMemory.get(anyString())).thenReturn(List.of());
        AppConfigService configService = mock(AppConfigService.class);
        when(configService.getOrNull(AppConfigService.LLM_MODEL_KEY)).thenReturn("gemini-3.1-flash-lite");

        GeminiProvider provider = new GeminiProvider(chatClient, chatMemory, configService);

        assertThatThrownBy(() -> provider.streamChat("sys", "hi", null, "conv-1")
                .collectList()
                .block())
                .hasMessageContaining("503 Service Unavailable");

        assertThat(capturedOpts.get()).isNotNull();
        assertThat(capturedOpts.get().getModel()).isEqualTo("gemini-3.1-flash-lite");
        assertThat(capturedOpts.get().getMaxOutputTokens()).isEqualTo(8192);
        assertThat(capturedOpts.get().getThinkingLevel()).isEqualTo(GoogleGenAiThinkingLevel.LOW);
        assertThat(capturedOpts.get().getThinkingBudget()).isNull();
    }

    @Test
    @DisplayName("AgentService does NOT persist partial assistant message when stream errors mid-way")
    void agentServiceSkipsPersistenceOnMidStreamError() {
        LlmFactory llmFactory = mock(LlmFactory.class);
        LlmProvider provider = mock(LlmProvider.class);
        ConversationService conversationService = mock(ConversationService.class);
        AgentSkillService skillService = mock(AgentSkillService.class);
        VectorStore vectorStore = mock(VectorStore.class);
        MessagingServiceClient messagingClient = mock(MessagingServiceClient.class);
        WikiPageRepository wikiPageRepo = mock(WikiPageRepository.class);
        WikiPageDraftRepository wikiDraftRepo = mock(WikiPageDraftRepository.class);
        RAGService ragService = mock(RAGService.class);
        WikiIssueService wikiIssueService = mock(WikiIssueService.class);
        WorkspaceServiceClient workspaceClient = mock(WorkspaceServiceClient.class);

        when(llmFactory.getProvider(any())).thenReturn(provider);
        when(provider.streamChat(anyString(), anyString(), any(), anyString())).thenReturn(
                Flux.concat(
                        Flux.just("{\"summary\":\"Bị cắt ngang"),
                        Flux.error(new LlmStreamTruncatedException("MAX_TOKENS", "Vượt quá độ dài"))
                )
        );

        AgentService agentService = new AgentService(
                llmFactory, conversationService, skillService, vectorStore, messagingClient,
                wikiPageRepo, wikiDraftRepo, ragService, wikiIssueService, workspaceClient);

        RAGQueryPayload.UserPermissionContext perms = RAGQueryPayload.UserPermissionContext.builder()
                .workspaceId("ws-1")
                .roles(List.of("MEMBER"))
                .build();

        assertThatThrownBy(() -> agentService.runAgent(42L, "Giải thích quy trình", "u1", "c1", "gemini", null, perms)
                .collectList()
                .block())
                .isInstanceOf(LlmStreamTruncatedException.class);

        // User message saved, but broken assistant message MUST NOT be saved
        verify(conversationService).saveMessage(eq(42L), eq("user"), eq("Giải thích quy trình"), isNull(), isNull());
        verify(conversationService, never()).saveMessage(eq(42L), eq("assistant"), anyString(), any(), any());
    }

    @Test
    @DisplayName("SseStreamHelper emits keep-alive comments during tool wait and structured event:error on failure")
    void sseStreamHelperEmitsHeartbeatAndErrorEvent() throws Exception {
        Flux<String> delayedWithTruncation = Flux.concat(
                Flux.just("{\"summary\":\"ok").delayElements(Duration.ofMillis(70)),
                Flux.error(new LlmStreamTruncatedException("MAX_TOKENS", "Bị cắt ngang do MAX_TOKENS"))
        );

        List<ServerSentEvent<String>> events = SseStreamHelper
                .wrapWithHeartbeatAndError(delayedWithTruncation, objectMapper, "TestController", Duration.ofMillis(25))
                .collectList()
                .block(Duration.ofSeconds(3));

        assertThat(events).isNotNull();
        assertThat(events.stream().anyMatch(e -> "keep-alive".equals(e.comment()))).isTrue();
        assertThat(events.stream().anyMatch(e -> "{\"summary\":\"ok".equals(e.data()))).isTrue();

        ServerSentEvent<String> errorEvent = events.stream()
                .filter(e -> "error".equals(e.event()))
                .findFirst()
                .orElseThrow();
        JsonNode errorJson = objectMapper.readTree(errorEvent.data());
        assertThat(errorJson.path("code").asText()).isEqualTo("MAX_TOKENS");
        assertThat(errorJson.path("error").asText()).contains("MAX_TOKENS");
    }
}
