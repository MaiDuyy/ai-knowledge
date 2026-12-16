package com.security.security.provider;

import com.google.genai.Client;
import com.security.security.ai.config.GeminiOptionsHelper;
import com.security.security.config.AgentToolConfig;
import com.security.security.service.AppConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
//import org.springframework.ai.google.genai.GoogleGenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * Gemini LLM Provider — reads model and api-key from AppConfigService (DB first).
 * Falls back to auto-configured ChatClient when no DB override exists.
 *
 * Priority chain:
 *   DB (app_config table) → application.properties → Spring AI default
 */
@Component
@Slf4j
public class GeminiProvider implements LlmProvider {

    /** Auto-configured by Spring AI (uses application.properties api-key). */
    private final ChatClient defaultChatClient;
    private final ChatMemory chatMemory;
    private final AppConfigService configService;

    @Value("${spring.ai.google.genai.api-key}")
    private String defaultApiKey;

    @Value("${spring.ai.google.genai.chat.options.model:gemini-2.0-flash}")
    private String defaultModel;

    @Value("${llm.gemini.max-output-tokens:8192}")
    private int maxOutputTokens = GeminiOptionsHelper.DEFAULT_MAX_OUTPUT_TOKENS;

    @Value("${llm.gemini.thinking-level:LOW}")
    private String thinkingLevel = GeminiOptionsHelper.DEFAULT_GEMINI3_THINKING_LEVEL.name();

    @Value("${llm.gemini.thinking-budget:1024}")
    private int thinkingBudget = GeminiOptionsHelper.DEFAULT_GEMINI25_THINKING_BUDGET;

    public GeminiProvider(ChatClient chatClient,
                          ChatMemory chatMemory,
                          AppConfigService configService) {
        this.defaultChatClient = chatClient;
        this.chatMemory = chatMemory;
        this.configService = configService;
    }

    @Override
    public String getProviderName() {
        return "gemini";
    }

    // ── Dynamic config resolution ─────────────────────────────────────────────

    /** Effective model: DB → application.properties → hardcoded default. */
    private String resolveModel() {
        String dbModel = configService.getOrNull(AppConfigService.LLM_MODEL_KEY);
        return (dbModel != null && !dbModel.isBlank()) ? dbModel : defaultModel;
    }

    /**
     * Effective ChatClient: delegates to the primary ChatClient backed by FailoverChatModel,
     * which resolves DB API keys, backup key pools, and fallback model chains centrally.
     */
    private ChatClient resolveClient(String model) {
        return defaultChatClient;
    }

    // ── streamChat ────────────────────────────────────────────────────────────

    @Override
    public Flux<String> streamChat(String systemPrompt, String userMessage,
                                   AgentToolConfig tools, String conversationId) {
        String model = resolveModel();
        log.info("[GeminiProvider] Streaming — model: {}, conversation: {}", model, conversationId);

        String safeConversationId = sanitizeConversationId(conversationId);
        MessageChatMemoryAdvisor memoryAdvisor = MessageChatMemoryAdvisor
                .builder(chatMemory)
                .build();

        ChatClient client = resolveClient(model);

        // Pass model, maxOutputTokens, and model-family-aware thinking config as runtime options
        GoogleGenAiChatOptions.Builder runtimeOptions = GoogleGenAiChatOptions.builder()
                .model(model);
        GeminiOptionsHelper.applyModelAwareOptions(
                runtimeOptions,
                model,
                maxOutputTokens,
                GeminiOptionsHelper.parseThinkingLevel(thinkingLevel),
                thinkingBudget);

        ChatClient.ChatClientRequestSpec spec = client.prompt()
                .system(systemPrompt)
                .user(userMessage)
                .advisors(a -> a.advisors(memoryAdvisor).param(ChatMemory.CONVERSATION_ID, safeConversationId))
                .options(runtimeOptions);

        if (tools != null) {
            spec = spec.tools(tools);
        }

        // Preserve upstream errors and check finishReason so callers never mistake a truncated/failed
        // stream for a clean completion.
        return GeminiOptionsHelper.extractTextAndValidateFinishReason(
                        spec.stream().chatResponse(),
                        "GeminiProvider")
                .doOnError(e -> log.warn("[GeminiProvider] Stream interrupted ({}): {}",
                        e.getClass().getSimpleName(), e.getMessage()));
    }

    // ── callChat ──────────────────────────────────────────────────────────────

    @Override
    public String callChat(String systemPrompt, String userMessage,
                           String responseSchema, String conversationId) {
        String model = resolveModel();
        log.info("[GeminiProvider] Blocking JSON call — model: {}, conversation: {}", model, conversationId);

        boolean isGemini = model.toLowerCase().contains("gemini");
        ChatClient client = resolveClient(model);

        GoogleGenAiChatOptions.Builder optionsBuilder = GoogleGenAiChatOptions.builder()
                .model(model)
                .temperature(0.1);
        GeminiOptionsHelper.applyModelAwareOptions(
                optionsBuilder,
                model,
                maxOutputTokens,
                GeminiOptionsHelper.parseThinkingLevel(thinkingLevel),
                thinkingBudget);

        if (isGemini) {
            optionsBuilder.responseMimeType("application/json");
            if (responseSchema != null && !responseSchema.isBlank()) {
                optionsBuilder.outputSchema(responseSchema);
            }
            return client.prompt()
                    .system(systemPrompt)
                    .user(userMessage)
                    .options(optionsBuilder)
                    .call()
                    .content();
        } else {
            // Non-Gemini (Gemma, etc.): merge system into user message
            String merged = "System Instructions:\n" + systemPrompt
                    + "\n\nUser Input Context:\n" + userMessage
                    + "\n\nIMPORTANT: Respond with valid JSON only. Start with '{', end with '}'. No markdown.";
            return client.prompt()
                    .user(merged)
                    .options(optionsBuilder)
                    .call()
                    .content();
        }
    }

    @Override
    public String callChat(String systemPrompt, String userMessage, String conversationId) {
        return callChat(systemPrompt, userMessage, null, conversationId);
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    private String sanitizeConversationId(String conversationId) {
        if (conversationId == null) return java.util.UUID.randomUUID().toString();
        if (conversationId.length() <= 36) return conversationId;

        String prefix = "";
        int firstDash = conversationId.indexOf('-');
        if (firstDash > 0) {
            int secondDash = conversationId.indexOf('-', firstDash + 1);
            prefix = conversationId.substring(0, Math.min(secondDash > 0 ? secondDash + 1 : firstDash + 1, 18));
        } else {
            prefix = conversationId.substring(0, Math.min(conversationId.length(), 18));
        }

        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] hash = md.digest(conversationId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            String result = prefix + sb.toString().substring(0, 16);
            return result.length() > 36 ? result.substring(0, 36) : result;
        } catch (Exception e) {
            return conversationId.substring(0, 36);
        }
    }
}
