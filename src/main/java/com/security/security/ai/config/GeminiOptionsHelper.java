package com.security.security.ai.config;

import com.security.security.provider.LlmStreamTruncatedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel;
import reactor.core.publisher.Flux;

import java.util.Locale;
import java.util.Set;

/**
 * Shared helpers for configuring Gemini model-family options (maxOutputTokens, thinkingLevel vs
 * thinkingBudget) and validating streaming {@link ChatResponse} finish reasons.
 */
@Slf4j
public final class GeminiOptionsHelper {

    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 8192;
    public static final GoogleGenAiThinkingLevel DEFAULT_GEMINI3_THINKING_LEVEL = GoogleGenAiThinkingLevel.LOW;
    public static final int DEFAULT_GEMINI25_THINKING_BUDGET = 1024;

    private static final Set<String> ABNORMAL_FINISH_REASONS = Set.of(
            "MAX_TOKENS",
            "LENGTH",
            "SAFETY",
            "RECITATION",
            "PROHIBITED_CONTENT",
            "BLOCKLIST",
            "SPII"
    );

    private GeminiOptionsHelper() {
    }

    /**
     * Parses a configured thinking level name (e.g., {@code LOW}, {@code MINIMAL}, {@code MEDIUM},
     * {@code HIGH}), falling back to {@link #DEFAULT_GEMINI3_THINKING_LEVEL} when invalid or blank.
     */
    public static GoogleGenAiThinkingLevel parseThinkingLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_GEMINI3_THINKING_LEVEL;
        }
        try {
            return GoogleGenAiThinkingLevel.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            log.warn("[GeminiOptionsHelper] Unknown thinking level '{}', defaulting to {}", raw, DEFAULT_GEMINI3_THINKING_LEVEL);
            return DEFAULT_GEMINI3_THINKING_LEVEL;
        }
    }

    /**
     * Applies {@code maxOutputTokens} and model-family-appropriate thinking settings to a
     * {@link GoogleGenAiChatOptions.Builder}.
     *
     * <p>Gemini 3.x models use {@code thinkingLevel} (clearing {@code thinkingBudget});
     * Gemini 2.5 models use {@code thinkingBudget} (clearing {@code thinkingLevel});
     * older/non-thinking models clear both to avoid API 400 rejections during failover.</p>
     */
    public static void applyModelAwareOptions(
            GoogleGenAiChatOptions.Builder builder,
            String modelId,
            Integer maxOutputTokens,
            GoogleGenAiThinkingLevel gemini3ThinkingLevel,
            Integer gemini25ThinkingBudget) {
        if (builder == null) {
            return;
        }
        int effectiveMaxTokens = (maxOutputTokens != null && maxOutputTokens > 0)
                ? maxOutputTokens
                : DEFAULT_MAX_OUTPUT_TOKENS;
        builder.maxOutputTokens(effectiveMaxTokens);

        String normalized = modelId != null ? modelId.trim().toLowerCase(Locale.ROOT) : "";
        if (isGemini3Model(normalized)) {
            builder.thinkingBudget(null);
            builder.thinkingLevel(gemini3ThinkingLevel != null ? gemini3ThinkingLevel : DEFAULT_GEMINI3_THINKING_LEVEL);
        } else if (isGemini25Model(normalized)) {
            builder.thinkingLevel(null);
            int budget = (gemini25ThinkingBudget != null && gemini25ThinkingBudget >= 0)
                    ? gemini25ThinkingBudget
                    : DEFAULT_GEMINI25_THINKING_BUDGET;
            builder.thinkingBudget(budget);
        } else {
            builder.thinkingLevel(null);
            builder.thinkingBudget(null);
        }
    }

    public static boolean isGemini3Model(String normalizedModelId) {
        return normalizedModelId != null && normalizedModelId.contains("gemini-3");
    }

    public static boolean isGemini25Model(String normalizedModelId) {
        return normalizedModelId != null && normalizedModelId.contains("gemini-2.5");
    }

    /**
     * Extracts text chunks from a {@link ChatResponse} stream while inspecting
     * {@link ChatGenerationMetadata#getFinishReason()} so truncated or blocked generations
     * signal {@link LlmStreamTruncatedException} instead of silently completing.
     */
    public static Flux<String> extractTextAndValidateFinishReason(
            Flux<ChatResponse> responseFlux,
            String contextLabel) {
        return responseFlux.concatMap(response -> {
            if (response == null || response.getResults() == null) {
                return Flux.empty();
            }

            StringBuilder chunkText = new StringBuilder();
            String abnormalReason = null;

            for (Generation gen : response.getResults()) {
                if (gen == null) {
                    continue;
                }
                if (gen.getOutput() != null && gen.getOutput().getText() != null) {
                    chunkText.append(gen.getOutput().getText());
                }
                ChatGenerationMetadata metadata = gen.getMetadata();
                if (metadata != null && metadata.getFinishReason() != null && !metadata.getFinishReason().isBlank()) {
                    String reason = metadata.getFinishReason().trim().toUpperCase(Locale.ROOT);
                    if (ABNORMAL_FINISH_REASONS.contains(reason)) {
                        abnormalReason = reason;
                    }
                }
            }

            String text = chunkText.toString();
            if (abnormalReason != null) {
                log.warn("[{}] Stream terminated abnormally with finishReason={}", contextLabel, abnormalReason);
                LlmStreamTruncatedException ex = new LlmStreamTruncatedException(
                        abnormalReason,
                        buildUserFacingTruncationMessage(abnormalReason));
                if (!text.isEmpty()) {
                    return Flux.concat(Flux.just(text), Flux.error(ex));
                }
                return Flux.error(ex);
            }

            return text.isEmpty() ? Flux.empty() : Flux.just(text);
        });
    }

    private static String buildUserFacingTruncationMessage(String finishReason) {
        if ("MAX_TOKENS".equals(finishReason) || "LENGTH".equals(finishReason)) {
            return "Câu trả lời vượt quá giới hạn độ dài đầu ra và bị cắt ngang. Vui lòng hỏi cụ thể hơn hoặc thử lại.";
        }
        return "Phản hồi bị gián đoạn bởi bộ lọc an toàn của mô hình (" + finishReason + "). Vui lòng thử lại.";
    }
}
