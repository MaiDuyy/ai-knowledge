package com.security.security.ai.config;

import com.google.genai.Client;
import com.security.security.service.AppConfigService;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Configuration
public class AiConfig {

    @Bean
    @Primary
    public ChatModel failoverChatModel(
            @Qualifier("googleGenAiChatModel") GoogleGenAiChatModel googleGenAiChatModel,
            AppConfigService appConfigService,
            ObjectProvider<ToolCallingManager> toolCallingManagerProvider,
            ObjectProvider<ObservationRegistry> observationRegistryProvider,
            @Value("${spring.ai.google.genai.api-key:}") String defaultApiKey,
            @Value("${spring.ai.google.genai.chat.options.model:gemini-3.5-flash-lite}") String defaultModel,
            @Value("${llm.failover.enabled:true}") boolean failoverEnabled,
            @Value("${llm.failover.fallback-models:gemini-3.5-flash-lite,gemini-3.1-flash-lite,gemini-2.5-flash-lite}") String defaultFallbackModels,
            @Value("${llm.failover.api-keys:}") String configuredApiKeys,
            @Value("${llm.failover.cooldown-seconds:60}") long cooldownSeconds,
            @Value("${llm.failover.not-found-cooldown-seconds:300}") long notFoundCooldownSeconds,
            @Value("${llm.gemini.max-output-tokens:8192}") int maxOutputTokens,
            @Value("${llm.gemini.thinking-level:LOW}") String thinkingLevelRaw,
            @Value("${llm.gemini.thinking-budget:1024}") int thinkingBudget) {

        GoogleGenAiThinkingLevel thinkingLevel = GeminiOptionsHelper.parseThinkingLevel(thinkingLevelRaw);

        return new FailoverChatModel(
                googleGenAiChatModel,
                defaultApiKey,
                apiKey -> buildGoogleGenAiDelegate(
                        apiKey,
                        defaultModel,
                        maxOutputTokens,
                        thinkingLevel,
                        thinkingBudget,
                        toolCallingManagerProvider.getIfAvailable(),
                        observationRegistryProvider.getIfAvailable()),
                () -> resolveModelChain(appConfigService, defaultModel, defaultFallbackModels),
                () -> resolveApiKeyPool(appConfigService, defaultApiKey, configuredApiKeys),
                failoverEnabled,
                Duration.ofSeconds(Math.max(1, cooldownSeconds)),
                Duration.ofSeconds(Math.max(1, notFoundCooldownSeconds)),
                Clock.systemUTC(),
                maxOutputTokens,
                thinkingLevel,
                thinkingBudget
        );
    }

    private GoogleGenAiChatModel buildGoogleGenAiDelegate(
            String apiKey,
            String defaultModel,
            int maxOutputTokens,
            GoogleGenAiThinkingLevel thinkingLevel,
            int thinkingBudget,
            ToolCallingManager toolCallingManager,
            ObservationRegistry observationRegistry) {
        Client genAiClient = Client.builder().apiKey(apiKey).build();
        GoogleGenAiChatOptions.Builder optionsBuilder = GoogleGenAiChatOptions.builder()
                .model(defaultModel)
                .temperature(0.5);
        GeminiOptionsHelper.applyModelAwareOptions(
                optionsBuilder, defaultModel, maxOutputTokens, thinkingLevel, thinkingBudget);
        GoogleGenAiChatOptions options = optionsBuilder.build();

        GoogleGenAiChatModel.Builder builder = GoogleGenAiChatModel.builder()
                .genAiClient(genAiClient)
                .options(options);
        if (toolCallingManager != null) {
            builder.toolCallingManager(toolCallingManager);
        }
        if (observationRegistry != null) {
            builder.observationRegistry(observationRegistry);
        }
        return builder.build();
    }

    private List<String> resolveModelChain(
            AppConfigService appConfigService,
            String defaultModel,
            String defaultFallbackModels) {
        Set<String> models = new LinkedHashSet<>();
        String dbPrimaryModel = safeConfigGet(appConfigService, AppConfigService.LLM_MODEL_KEY);
        if (dbPrimaryModel != null && !dbPrimaryModel.isBlank()) {
            models.add(dbPrimaryModel.trim());
        }
        if (defaultModel != null && !defaultModel.isBlank()) {
            models.add(defaultModel.trim());
        }

        String dbFallbacks = safeConfigGet(appConfigService, AppConfigService.LLM_FALLBACK_MODELS_KEY);
        String fallbackRaw = (dbFallbacks != null && !dbFallbacks.isBlank()) ? dbFallbacks : defaultFallbackModels;
        models.addAll(FailoverChatModel.parseCommaSeparated(fallbackRaw));
        return new ArrayList<>(models);
    }

    private List<FailoverChatModel.ApiKeySlot> resolveApiKeyPool(
            AppConfigService appConfigService,
            String defaultApiKey,
            String configuredApiKeys) {
        Set<String> uniqueKeys = new LinkedHashSet<>();
        String dbPrimaryKey = safeConfigGet(appConfigService, AppConfigService.LLM_API_KEY_KEY);
        if (dbPrimaryKey != null && !dbPrimaryKey.isBlank()) {
            uniqueKeys.add(dbPrimaryKey.trim());
        }
        String dbKeyPool = safeConfigGet(appConfigService, AppConfigService.LLM_API_KEYS_KEY);
        uniqueKeys.addAll(FailoverChatModel.parseCommaSeparated(dbKeyPool));

        if (defaultApiKey != null && !defaultApiKey.isBlank()) {
            uniqueKeys.add(defaultApiKey.trim());
        }
        uniqueKeys.addAll(FailoverChatModel.parseCommaSeparated(configuredApiKeys));

        List<FailoverChatModel.ApiKeySlot> slots = new ArrayList<>();
        int index = 1;
        for (String key : uniqueKeys) {
            slots.add(new FailoverChatModel.ApiKeySlot(FailoverChatModel.maskKeyLabel(index++, key), key));
        }
        return slots;
    }

    private String safeConfigGet(AppConfigService appConfigService, String key) {
        if (appConfigService == null) {
            return null;
        }
        try {
            return appConfigService.getOrNull(key);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Bean
    public ChatClient chatClient(
            ChatModel chatModel,
            @Value("${llm.gemini.max-output-tokens:8192}") int maxOutputTokens) {
        return ChatClient.builder(chatModel)
                .defaultOptions(GoogleGenAiChatOptions.builder()
                        .temperature(0.5)
                        .maxOutputTokens(maxOutputTokens > 0 ? maxOutputTokens : GeminiOptionsHelper.DEFAULT_MAX_OUTPUT_TOKENS))
                .build();
    }

    @Bean
    public DocumentRetriever documentRetriever(VectorStore vectorStore) {
        return VectorStoreDocumentRetriever.builder()
                .vectorStore(vectorStore)
                .similarityThreshold(0.5)
                .topK(5)
                .build();
    }

    @Bean
    public RetrievalAugmentationAdvisor ragAdvisor(DocumentRetriever documentRetriever) {
        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(documentRetriever)
                .build();
    }
}
