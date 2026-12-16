package com.security.security.resource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.provider.LlmStreamTruncatedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Wraps a token {@link Flux} in standard SSE events with periodic {@code :keep-alive} comments
 * (preventing proxy/gateway idle timeouts during long tool-calling loops) and structured
 * {@code event:error} frames when upstream streaming fails or truncates.
 */
@Slf4j
public final class SseStreamHelper {

    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    private static final String DEFAULT_ERROR_MESSAGE = "Đã xảy ra lỗi khi xử lý yêu cầu. Vui lòng thử lại.";

    private SseStreamHelper() {
    }

    public static Flux<ServerSentEvent<String>> wrapWithHeartbeatAndError(
            Flux<String> tokenFlux,
            ObjectMapper objectMapper,
            String contextLabel) {
        return wrapWithHeartbeatAndError(tokenFlux, objectMapper, contextLabel, DEFAULT_HEARTBEAT_INTERVAL);
    }

    public static Flux<ServerSentEvent<String>> wrapWithHeartbeatAndError(
            Flux<String> tokenFlux,
            ObjectMapper objectMapper,
            String contextLabel,
            Duration heartbeatInterval) {
        Sinks.One<Void> doneSignal = Sinks.one();

        Flux<ServerSentEvent<String>> dataEvents = tokenFlux
                .map(token -> ServerSentEvent.<String>builder(token).build())
                .onErrorResume(err -> {
                    log.error("[{}] Streaming error: {}", contextLabel, err.getMessage(), err);
                    return Flux.just(buildErrorEvent(err, objectMapper));
                })
                .doFinally(signal -> doneSignal.tryEmitEmpty());

        if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            return dataEvents;
        }

        Flux<ServerSentEvent<String>> heartbeats = Flux.interval(heartbeatInterval)
                .takeUntilOther(doneSignal.asMono())
                .map(tick -> ServerSentEvent.<String>builder().comment("keep-alive").build());

        return Flux.merge(dataEvents, heartbeats);
    }

    private static ServerSentEvent<String> buildErrorEvent(Throwable err, ObjectMapper objectMapper) {
        String code = "STREAM_ERROR";
        String message = DEFAULT_ERROR_MESSAGE;
        if (err instanceof LlmStreamTruncatedException truncated) {
            code = truncated.getFinishReason() != null ? truncated.getFinishReason() : "MAX_TOKENS";
            if (truncated.getMessage() != null && !truncated.getMessage().isBlank()) {
                message = truncated.getMessage();
            }
        }

        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("error", message);

        String serialized;
        try {
            serialized = objectMapper != null
                    ? objectMapper.writeValueAsString(payload)
                    : "{\"code\":\"" + code + "\",\"error\":\"" + message.replace("\"", "\\\"") + "\"}";
        } catch (Exception ignored) {
            serialized = "{\"code\":\"" + code + "\",\"error\":\"" + DEFAULT_ERROR_MESSAGE + "\"}";
        }

        return ServerSentEvent.<String>builder()
                .event("error")
                .data(serialized)
                .build();
    }
}
