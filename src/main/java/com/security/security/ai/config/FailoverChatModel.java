package com.security.security.ai.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel;
import org.springframework.ai.model.tool.StructuredOutputChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Priority-based failover {@link ChatModel} decorator with per-(API key, model) cooldowns.
 *
 * <p>Execution order: exhausts the model chain on API key #1 first, then rotates to API key #2
 * with the same model chain, etc. On rate-limit ({@code 429 / RESOURCE_EXHAUSTED}), temporary
 * unavailability ({@code 503 / UNAVAILABLE}), or missing model ({@code 404 / NOT_FOUND}), the
 * failing {@code (key, model)} slot enters cooldown and the next healthy candidate is tried.</p>
 *
 * <p>For streaming ({@link #stream(Prompt)}), failover only happens when the failure occurs before
 * any visible assistant text or tool-call chunk has been emitted downstream.</p>
 */
@Slf4j
public class FailoverChatModel implements ChatModel {

    public record ApiKeySlot(String label, String apiKey) {}

    public record Candidate(ApiKeySlot keySlot, String modelId) {
        String slotKey() {
            return keySlot.label() + "::" + modelId;
        }
    }

    private final ChatModel defaultDelegate;
    private final String defaultApiKey;
    private final Function<String, ChatModel> delegateFactory;
    private final Supplier<List<String>> fallbackModelsSupplier;
    private final Supplier<List<ApiKeySlot>> apiKeyPoolSupplier;
    private final boolean enabled;
    private final Duration rateLimitCooldown;
    private final Duration notFoundCooldown;
    private final Clock clock;
    private final int defaultMaxOutputTokens;
    private final GoogleGenAiThinkingLevel gemini3ThinkingLevel;
    private final int gemini25ThinkingBudget;

    private final Map<String, ChatModel> delegatesByApiKey = new ConcurrentHashMap<>();
    private final Map<String, Instant> cooldownUntilBySlot = new ConcurrentHashMap<>();

    public FailoverChatModel(
            ChatModel defaultDelegate,
            String defaultApiKey,
            Function<String, ChatModel> delegateFactory,
            Supplier<List<String>> fallbackModelsSupplier,
            Supplier<List<ApiKeySlot>> apiKeyPoolSupplier,
            boolean enabled,
            Duration rateLimitCooldown,
            Duration notFoundCooldown,
            Clock clock) {
        this(
                defaultDelegate,
                defaultApiKey,
                delegateFactory,
                fallbackModelsSupplier,
                apiKeyPoolSupplier,
                enabled,
                rateLimitCooldown,
                notFoundCooldown,
                clock,
                GeminiOptionsHelper.DEFAULT_MAX_OUTPUT_TOKENS,
                GeminiOptionsHelper.DEFAULT_GEMINI3_THINKING_LEVEL,
                GeminiOptionsHelper.DEFAULT_GEMINI25_THINKING_BUDGET
        );
    }

    public FailoverChatModel(
            ChatModel defaultDelegate,
            String defaultApiKey,
            Function<String, ChatModel> delegateFactory,
            Supplier<List<String>> fallbackModelsSupplier,
            Supplier<List<ApiKeySlot>> apiKeyPoolSupplier,
            boolean enabled,
            Duration rateLimitCooldown,
            Duration notFoundCooldown,
            Clock clock,
            int defaultMaxOutputTokens,
            GoogleGenAiThinkingLevel gemini3ThinkingLevel,
            int gemini25ThinkingBudget) {
        this.defaultDelegate = defaultDelegate;
        this.defaultApiKey = defaultApiKey != null ? defaultApiKey.trim() : "";
        this.delegateFactory = delegateFactory;
        this.fallbackModelsSupplier = fallbackModelsSupplier;
        this.apiKeyPoolSupplier = apiKeyPoolSupplier;
        this.enabled = enabled;
        this.rateLimitCooldown = rateLimitCooldown != null ? rateLimitCooldown : Duration.ofSeconds(60);
        this.notFoundCooldown = notFoundCooldown != null ? notFoundCooldown : Duration.ofMinutes(5);
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.defaultMaxOutputTokens = defaultMaxOutputTokens > 0
                ? defaultMaxOutputTokens
                : GeminiOptionsHelper.DEFAULT_MAX_OUTPUT_TOKENS;
        this.gemini3ThinkingLevel = gemini3ThinkingLevel != null
                ? gemini3ThinkingLevel
                : GeminiOptionsHelper.DEFAULT_GEMINI3_THINKING_LEVEL;
        this.gemini25ThinkingBudget = gemini25ThinkingBudget >= 0
                ? gemini25ThinkingBudget
                : GeminiOptionsHelper.DEFAULT_GEMINI25_THINKING_BUDGET;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        if (!enabled) {
            return defaultDelegate.call(prompt);
        }

        List<Candidate> candidates = resolveCandidates(extractRequestedModel(prompt));
        if (candidates.isEmpty()) {
            return defaultDelegate.call(prompt);
        }

        RuntimeException lastError = null;
        for (int i = 0; i < candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            ChatModel delegate = resolveDelegate(candidate.keySlot());
            Prompt effectivePrompt = withModel(prompt, candidate.modelId());
            try {
                ChatResponse response = delegate.call(effectivePrompt);
                cooldownUntilBySlot.remove(candidate.slotKey());
                if (i > 0) {
                    log.info("[FailoverChatModel] Succeeded via fallback model '{}' on {}",
                            candidate.modelId(), candidate.keySlot().label());
                }
                return response;
            } catch (RuntimeException ex) {
                lastError = ex;
                Optional<Duration> cooldown = classifyFailoverCooldown(ex);
                if (cooldown.isEmpty()) {
                    throw ex;
                }
                markCooldown(candidate, cooldown.get(), ex);
                if (i + 1 >= candidates.size()) {
                    throw ex;
                }
            }
        }

        if (lastError != null) {
            throw lastError;
        }
        return defaultDelegate.call(prompt);
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        if (!enabled) {
            return defaultDelegate.stream(prompt);
        }

        return Flux.defer(() -> {
            List<Candidate> candidates = resolveCandidates(extractRequestedModel(prompt));
            if (candidates.isEmpty()) {
                return defaultDelegate.stream(prompt);
            }
            return streamWithFailover(prompt, candidates, 0);
        });
    }

    @Override
    public ChatOptions getOptions() {
        return defaultDelegate.getOptions();
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return defaultDelegate.getDefaultOptions();
    }

    private Flux<ChatResponse> streamWithFailover(Prompt prompt, List<Candidate> candidates, int index) {
        Candidate candidate = candidates.get(index);
        ChatModel delegate = resolveDelegate(candidate.keySlot());
        Prompt effectivePrompt = withModel(prompt, candidate.modelId());
        AtomicBoolean emittedAnyVisibleContent = new AtomicBoolean(false);

        return Flux.defer(() -> delegate.stream(effectivePrompt))
                .doOnNext(resp -> {
                    if (hasVisibleContent(resp)) {
                        emittedAnyVisibleContent.set(true);
                    }
                })
                .doOnComplete(() -> {
                    cooldownUntilBySlot.remove(candidate.slotKey());
                    if (index > 0) {
                        log.info("[FailoverChatModel] Stream succeeded via fallback model '{}' on {}",
                                candidate.modelId(), candidate.keySlot().label());
                    }
                })
                .onErrorResume(err -> {
                    Optional<Duration> cooldown = classifyFailoverCooldown(err);
                    if (cooldown.isPresent()) {
                        markCooldown(candidate, cooldown.get(), err);
                        if (!emittedAnyVisibleContent.get() && index + 1 < candidates.size()) {
                            return streamWithFailover(prompt, candidates, index + 1);
                        }
                        if (emittedAnyVisibleContent.get()) {
                            log.warn("[FailoverChatModel] Error on '{}' ({}) occurred after emitting stream chunks; cannot switch mid-response",
                                    candidate.modelId(), candidate.keySlot().label());
                        }
                    }
                    return Flux.error(err);
                });
    }

    private boolean hasVisibleContent(ChatResponse response) {
        if (response == null || response.getResults() == null) {
            return false;
        }
        for (Generation gen : response.getResults()) {
            if (gen == null || gen.getOutput() == null) {
                continue;
            }
            AssistantMessage out = gen.getOutput();
            if (out.getText() != null && !out.getText().isEmpty()) {
                return true;
            }
            if (out.hasToolCalls()) {
                return true;
            }
        }
        return false;
    }

    List<Candidate> resolveCandidates(String requestedModel) {
        List<String> models = buildOrderedModels(requestedModel);
        List<ApiKeySlot> keys = resolveKeySlots();
        if (models.isEmpty() || keys.isEmpty()) {
            return List.of();
        }

        Instant now = clock.instant();
        List<Candidate> available = new ArrayList<>();
        List<Candidate> coolingDown = new ArrayList<>();

        for (ApiKeySlot keySlot : keys) {
            for (String modelId : models) {
                Candidate candidate = new Candidate(keySlot, modelId);
                Instant until = cooldownUntilBySlot.get(candidate.slotKey());
                if (until == null || !until.isAfter(now)) {
                    if (until != null) {
                        cooldownUntilBySlot.remove(candidate.slotKey(), until);
                    }
                    available.add(candidate);
                } else {
                    coolingDown.add(candidate);
                }
            }
        }

        if (!available.isEmpty()) {
            return available;
        }

        // All (key, model) slots are currently in cooldown — try the one expiring earliest
        coolingDown.sort(Comparator.comparing(
                c -> cooldownUntilBySlot.getOrDefault(c.slotKey(), Instant.MAX)));
        Candidate earliest = coolingDown.get(0);
        log.warn("[FailoverChatModel] All {} (key, model) slots are in cooldown; retrying earliest-expiring slot '{}' on {}",
                coolingDown.size(), earliest.modelId(), earliest.keySlot().label());
        return List.of(earliest);
    }

    private List<String> buildOrderedModels(String requestedModel) {
        Set<String> ordered = new LinkedHashSet<>();
        if (requestedModel != null && !requestedModel.isBlank()) {
            ordered.add(requestedModel.trim());
        }
        List<String> configured = fallbackModelsSupplier.get();
        if (configured != null) {
            for (String m : configured) {
                if (m != null && !m.isBlank()) {
                    ordered.add(m.trim());
                }
            }
        }
        return new ArrayList<>(ordered);
    }

    private List<ApiKeySlot> resolveKeySlots() {
        List<ApiKeySlot> configured = apiKeyPoolSupplier.get();
        if (configured != null && !configured.isEmpty()) {
            return configured;
        }
        return List.of(new ApiKeySlot("default-key", defaultApiKey));
    }

    private ChatModel resolveDelegate(ApiKeySlot slot) {
        String key = slot.apiKey() != null ? slot.apiKey().trim() : "";
        if (key.isEmpty() || key.equals(defaultApiKey)) {
            return defaultDelegate;
        }
        return delegatesByApiKey.computeIfAbsent(key, delegateFactory);
    }

    private String extractRequestedModel(Prompt prompt) {
        if (prompt == null || prompt.getOptions() == null) {
            return null;
        }
        String model = prompt.getOptions().getModel();
        return (model != null && !model.isBlank()) ? model.trim() : null;
    }

    private Prompt withModel(Prompt prompt, String modelId) {
        ChatOptions currentOptions = prompt.getOptions();
        if (currentOptions == null) {
            ChatOptions base = defaultDelegate.getOptions();
            GoogleGenAiChatOptions.Builder builder = (base instanceof GoogleGenAiChatOptions gBase)
                    ? gBase.mutate()
                    : GoogleGenAiChatOptions.builder();
            builder.model(modelId);
            GeminiOptionsHelper.applyModelAwareOptions(
                    builder, modelId, defaultMaxOutputTokens, gemini3ThinkingLevel, gemini25ThinkingBudget);
            return prompt.mutate().chatOptions(builder.build()).build();
        }
        if (currentOptions instanceof GoogleGenAiChatOptions gOpts) {
            GoogleGenAiChatOptions.Builder builder = gOpts.mutate().model(modelId);
            Integer requestedMaxTokens = gOpts.getMaxOutputTokens() != null
                    ? gOpts.getMaxOutputTokens()
                    : defaultMaxOutputTokens;
            GeminiOptionsHelper.applyModelAwareOptions(
                    builder, modelId, requestedMaxTokens, gemini3ThinkingLevel, gemini25ThinkingBudget);
            return prompt.mutate().chatOptions(builder.build()).build();
        }

        // Defensively convert generic ChatOptions (e.g. DefaultChatOptions) into GoogleGenAiChatOptions
        // because GoogleGenAiChatModel casts prompt.getOptions() directly to GoogleGenAiChatOptions.
        GoogleGenAiChatOptions.Builder builder = (defaultDelegate.getOptions() instanceof GoogleGenAiChatOptions gBase)
                ? gBase.mutate()
                : GoogleGenAiChatOptions.builder();
        builder.model(modelId);
        if (currentOptions.getTemperature() != null) {
            builder.temperature(currentOptions.getTemperature());
        }
        if (currentOptions.getTopP() != null) {
            builder.topP(currentOptions.getTopP());
        }
        if (currentOptions.getTopK() != null) {
            builder.topK(currentOptions.getTopK());
        }
        Integer requestedMaxTokens = currentOptions.getMaxTokens() != null
                ? currentOptions.getMaxTokens()
                : defaultMaxOutputTokens;
        if (currentOptions.getStopSequences() != null) {
            builder.stopSequences(currentOptions.getStopSequences());
        }
        if (currentOptions.getFrequencyPenalty() != null) {
            builder.frequencyPenalty(currentOptions.getFrequencyPenalty());
        }
        if (currentOptions.getPresencePenalty() != null) {
            builder.presencePenalty(currentOptions.getPresencePenalty());
        }
        if (currentOptions instanceof ToolCallingChatOptions toolOpts) {
            if (toolOpts.getToolCallbacks() != null && !toolOpts.getToolCallbacks().isEmpty()) {
                builder.toolCallbacks(toolOpts.getToolCallbacks());
            }
            if (toolOpts.getToolContext() != null && !toolOpts.getToolContext().isEmpty()) {
                builder.toolContext(toolOpts.getToolContext());
            }
        }
        if (currentOptions instanceof StructuredOutputChatOptions structOpts
                && structOpts.getOutputSchema() != null
                && !structOpts.getOutputSchema().isBlank()) {
            builder.outputSchema(structOpts.getOutputSchema());
        }
        GeminiOptionsHelper.applyModelAwareOptions(
                builder, modelId, requestedMaxTokens, gemini3ThinkingLevel, gemini25ThinkingBudget);
        return prompt.mutate().chatOptions(builder.build()).build();
    }

    private void markCooldown(Candidate candidate, Duration duration, Throwable cause) {
        Instant until = clock.instant().plus(duration);
        cooldownUntilBySlot.put(candidate.slotKey(), until);
        log.warn("[FailoverChatModel] Slot model='{}' on {} failed ({}); cooling down for {}s before switching",
                candidate.modelId(),
                candidate.keySlot().label(),
                summarizeError(cause),
                duration.toSeconds());
    }

    Optional<Duration> classifyFailoverCooldown(Throwable throwable) {
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth < 10) {
            String message = cursor.getMessage();
            String lower = message != null ? message.toLowerCase(Locale.ROOT) : "";
            String className = cursor.getClass().getName().toLowerCase(Locale.ROOT);

            if (isNotFoundError(lower)) {
                return Optional.of(notFoundCooldown);
            }
            if (isRateLimitOrUnavailableError(lower, className)) {
                return Optional.of(rateLimitCooldown);
            }
            cursor = cursor.getCause();
            depth++;
        }
        return Optional.empty();
    }

    private boolean isNotFoundError(String lowerMessage) {
        return lowerMessage.contains("404")
                || lowerMessage.contains("not_found")
                || lowerMessage.contains("is not found for api version")
                || lowerMessage.contains("model not found");
    }

    private boolean isRateLimitOrUnavailableError(String lowerMessage, String lowerClassName) {
        return lowerMessage.contains("429")
                || lowerMessage.contains("resource_exhausted")
                || lowerMessage.contains("too many requests")
                || lowerMessage.contains("rate limit")
                || lowerMessage.contains("ratelimit")
                || lowerMessage.contains("quota")
                || lowerMessage.contains("503")
                || lowerMessage.contains("service unavailable")
                || lowerMessage.contains("unavailable")
                || lowerMessage.contains("overloaded")
                || lowerMessage.contains("api_key_invalid")
                || lowerMessage.contains("api key expired")
                || lowerClassName.contains("toomanyrequests");
    }

    private String summarizeError(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) {
            return t.getClass().getSimpleName();
        }
        String singleLine = msg.replaceAll("\\s+", " ").trim();
        return singleLine.length() > 160 ? singleLine.substring(0, 160) + "..." : singleLine;
    }

    /** Utility for parsing comma/newline-separated model or key lists. */
    public static List<String> parseCommaSeparated(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (String part : raw.split("[,\\r\\n]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                items.add(trimmed);
            }
        }
        return items;
    }

    /** Formats a safe log label for an API key without exposing the secret. */
    public static String maskKeyLabel(int oneBasedIndex, String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return "key#" + oneBasedIndex;
        }
        String trimmed = apiKey.trim();
        String suffix = trimmed.length() > 4 ? trimmed.substring(trimmed.length() - 4) : "****";
        return "key#" + oneBasedIndex + "(***" + suffix + ")";
    }

    public Optional<Instant> getSlotCooldownUntil(String keyLabel, String modelId) {
        return Optional.ofNullable(cooldownUntilBySlot.get(keyLabel + "::" + modelId));
    }

    public void clearCooldowns() {
        cooldownUntilBySlot.clear();
    }
}
