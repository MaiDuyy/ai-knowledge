package com.security.security.ai.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import reactor.core.publisher.Flux;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("FailoverChatModel Automatic Model & Multi-Key Rotation Tests")
class FailoverChatModelTest {

    private static final String MODEL_1 = "gemini-3.5-flash-lite";
    private static final String MODEL_2 = "gemini-3.1-flash-lite";
    private static final String MODEL_3 = "gemini-2.5-flash-lite";

    private static final List<String> DEFAULT_MODELS = List.of(MODEL_1, MODEL_2, MODEL_3);

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Test
    @DisplayName("Switches to next model on 429, honors 60s cooldown, and recovers after cooldown expires")
    void switchesModelOn429HonorsCooldownAndRecovers() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));
        List<String> invokedModels = new ArrayList<>();

        ChatModel delegate = mock(ChatModel.class);
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            Prompt p = inv.getArgument(0);
            String model = p.getOptions().getModel();
            invokedModels.add(model);
            if (MODEL_1.equals(model) && clock.instant().isBefore(Instant.parse("2026-12-10T15:01:00Z"))) {
                throw new RuntimeException("HTTP 429 RESOURCE_EXHAUSTED: Quota exceeded");
            }
            return textResponse("ok-from-" + model);
        });

        FailoverChatModel failover = new FailoverChatModel(
                delegate,
                "key-one-1111",
                k -> delegate,
                () -> DEFAULT_MODELS,
                () -> List.of(new FailoverChatModel.ApiKeySlot("key#1(***1111)", "key-one-1111")),
                true,
                Duration.ofSeconds(60),
                Duration.ofSeconds(300),
                clock
        );

        // Request 1: MODEL_1 hits 429 -> immediately fails over to MODEL_2
        Prompt req = new Prompt("hello", GoogleGenAiChatOptions.builder().model(MODEL_1).temperature(0.2).build());
        ChatResponse res1 = failover.call(req);
        assertThat(res1.getResult().getOutput().getText()).isEqualTo("ok-from-" + MODEL_2);
        assertThat(invokedModels).containsExactly(MODEL_1, MODEL_2);
        assertThat(failover.getSlotCooldownUntil("key#1(***1111)", MODEL_1))
                .contains(Instant.parse("2026-12-10T15:01:00Z"));

        // Request 2 (30s later): skips MODEL_1 directly and goes straight to MODEL_2
        clock.advance(Duration.ofSeconds(30));
        invokedModels.clear();
        ChatResponse res2 = failover.call(req);
        assertThat(res2.getResult().getOutput().getText()).isEqualTo("ok-from-" + MODEL_2);
        assertThat(invokedModels).containsExactly(MODEL_2);

        // Request 3 (after 60s cooldown): automatically retries primary MODEL_1 and succeeds
        clock.advance(Duration.ofSeconds(31));
        invokedModels.clear();
        ChatResponse res3 = failover.call(req);
        assertThat(res3.getResult().getOutput().getText()).isEqualTo("ok-from-" + MODEL_1);
        assertThat(invokedModels).containsExactly(MODEL_1);
    }

    @Test
    @DisplayName("Exhausts all models on Key #1 before rotating to Key #2 and running its model chain")
    void rotatesToSecondApiKeyAfterExhaustingFirstKeyModels() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));
        List<String> attempts = new ArrayList<>();

        ChatModel key1Delegate = mock(ChatModel.class);
        when(key1Delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            attempts.add("key1:" + model);
            throw new RuntimeException("429 Too Many Requests");
        });

        ChatModel key2Delegate = mock(ChatModel.class);
        when(key2Delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            attempts.add("key2:" + model);
            return textResponse("ok-key2-" + model);
        });

        Map<String, ChatModel> factoryMap = Map.of("key-two-2222", key2Delegate);
        FailoverChatModel failover = new FailoverChatModel(
                key1Delegate,
                "key-one-1111",
                factoryMap::get,
                () -> DEFAULT_MODELS,
                () -> List.of(
                        new FailoverChatModel.ApiKeySlot("key#1(***1111)", "key-one-1111"),
                        new FailoverChatModel.ApiKeySlot("key#2(***2222)", "key-two-2222")
                ),
                true,
                Duration.ofSeconds(60),
                Duration.ofSeconds(300),
                clock
        );

        ChatResponse res = failover.call(new Prompt("hi"));
        assertThat(res.getResult().getOutput().getText()).isEqualTo("ok-key2-" + MODEL_1);
        assertThat(attempts).containsExactly(
                "key1:" + MODEL_1,
                "key1:" + MODEL_2,
                "key1:" + MODEL_3,
                "key2:" + MODEL_1
        );
    }

    @Test
    @DisplayName("Applies 300s cooldown on 404 NOT_FOUND and fails fast on non-failover 400 errors")
    void handlesNotFoundCooldownAndFailsFastOn400() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));
        List<String> invoked = new ArrayList<>();

        ChatModel delegate = mock(ChatModel.class);
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            invoked.add(model);
            if (MODEL_1.equals(model)) {
                throw new RuntimeException("404 NOT_FOUND: models/gemini-3.5-flash-lite is not found for API version v1beta");
            }
            return textResponse("ok-" + model);
        });

        FailoverChatModel failover = new FailoverChatModel(
                delegate, "key-1", k -> delegate,
                () -> DEFAULT_MODELS,
                () -> List.of(new FailoverChatModel.ApiKeySlot("key#1", "key-1")),
                true, Duration.ofSeconds(60), Duration.ofSeconds(300), clock
        );

        ChatResponse res = failover.call(new Prompt("test"));
        assertThat(res.getResult().getOutput().getText()).isEqualTo("ok-" + MODEL_2);
        assertThat(failover.getSlotCooldownUntil("key#1", MODEL_1))
                .contains(Instant.parse("2026-12-10T15:05:00Z"));

        // Non-failover 400 error should NOT try backup models
        invoked.clear();
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            invoked.add(model);
            throw new IllegalArgumentException("400 INVALID_ARGUMENT: malformed request");
        });
        assertThatThrownBy(() -> failover.call(new Prompt("bad")))
                .hasMessageContaining("400 INVALID_ARGUMENT");
        assertThat(invoked).containsExactly(MODEL_2);
    }

    @Test
    @DisplayName("Retries earliest-expiring slot when all (key, model) slots are in cooldown")
    void retriesEarliestExpiringSlotWhenAllInCooldown() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));
        List<String> invoked = new ArrayList<>();

        ChatModel delegate = mock(ChatModel.class);
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            invoked.add(model);
            if (MODEL_1.equals(model)) {
                throw new RuntimeException("404 NOT_FOUND"); // 300s cooldown
            }
            if (MODEL_2.equals(model)) {
                throw new RuntimeException("503 UNAVAILABLE"); // 60s cooldown (earliest!)
            }
            throw new RuntimeException("429 RESOURCE_EXHAUSTED"); // 60s cooldown later
        });

        FailoverChatModel failover = new FailoverChatModel(
                delegate, "key-1", k -> delegate,
                () -> List.of(MODEL_1, MODEL_2),
                () -> List.of(new FailoverChatModel.ApiKeySlot("key#1", "key-1")),
                true, Duration.ofSeconds(60), Duration.ofSeconds(300), clock
        );

        assertThatThrownBy(() -> failover.call(new Prompt("first")))
                .hasMessageContaining("503 UNAVAILABLE");

        // Now MODEL_1 expires at +300s, MODEL_2 expires at +60s -> next call retries MODEL_2
        invoked.clear();
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            invoked.add(model);
            return textResponse("recovered-" + model);
        });

        ChatResponse recovered = failover.call(new Prompt("second"));
        assertThat(recovered.getResult().getOutput().getText()).isEqualTo("recovered-" + MODEL_2);
        assertThat(invoked).containsExactly(MODEL_2);
    }

    @Test
    @DisplayName("Streaming fails over cleanly before first chunk, but does not switch mid-stream after emitting text")
    void streamingFailsOverOnlyBeforeFirstChunk() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));

        ChatModel delegate = mock(ChatModel.class);
        when(delegate.stream(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            if (MODEL_1.equals(model)) {
                return Flux.error(new RuntimeException("429 RESOURCE_EXHAUSTED"));
            }
            return Flux.just(textResponse("Hello "), textResponse("from " + model));
        });

        FailoverChatModel failover = new FailoverChatModel(
                delegate, "key-1", k -> delegate,
                () -> DEFAULT_MODELS,
                () -> List.of(new FailoverChatModel.ApiKeySlot("key#1", "key-1")),
                true, Duration.ofSeconds(60), Duration.ofSeconds(300), clock
        );

        // Case 1: Error before first chunk -> seamlessly fails over to MODEL_2
        List<String> stream1Chunks = failover.stream(new Prompt("stream-1"))
                .map(r -> r.getResult().getOutput().getText())
                .collectList()
                .block();
        assertThat(stream1Chunks).containsExactly("Hello ", "from " + MODEL_2);

        // Case 2: Error AFTER emitting a chunk on MODEL_2 -> does NOT switch to MODEL_3 mid-response
        when(delegate.stream(any(Prompt.class))).thenAnswer(inv -> {
            String model = ((Prompt) inv.getArgument(0)).getOptions().getModel();
            if (MODEL_2.equals(model)) {
                return Flux.concat(
                        Flux.just(textResponse("partial-chunk")),
                        Flux.error(new RuntimeException("503 Service Unavailable"))
                );
            }
            return Flux.just(textResponse("should-not-emit-from-" + model));
        });

        List<String> receivedBeforeError = new ArrayList<>();
        assertThatThrownBy(() -> failover.stream(new Prompt("stream-2"))
                .map(r -> r.getResult().getOutput().getText())
                .doOnNext(receivedBeforeError::add)
                .collectList()
                .block())
                .hasMessageContaining("503 Service Unavailable");

        assertThat(receivedBeforeError).containsExactly("partial-chunk");
        // Cooldown WAS still recorded on MODEL_2 for subsequent requests
        assertThat(failover.getSlotCooldownUntil("key#1", MODEL_2)).isPresent();
    }

    @Test
    @DisplayName("Delegates getOptions() and ensures GoogleGenAiChatOptions is always passed to GoogleGenAiChatModel")
    void delegatesGetOptionsAndCoercesDefaultChatOptionsToGoogleGenAiChatOptions() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));
        GoogleGenAiChatOptions delegateOptions = GoogleGenAiChatOptions.builder()
                .model(MODEL_1)
                .temperature(0.5)
                .build();

        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getOptions()).thenReturn(delegateOptions);
        when(delegate.getDefaultOptions()).thenReturn(delegateOptions);
        when(delegate.stream(any(Prompt.class))).thenAnswer(inv -> {
            Prompt p = inv.getArgument(0);
            assertThat(p.getOptions()).isInstanceOf(GoogleGenAiChatOptions.class);
            GoogleGenAiChatOptions gOpts = (GoogleGenAiChatOptions) p.getOptions();
            assertThat(gOpts.getModel()).isEqualTo(MODEL_1);
            assertThat(gOpts.getTemperature()).isEqualTo(0.3);
            return Flux.just(textResponse("ok-stream"));
        });

        FailoverChatModel failover = new FailoverChatModel(
                delegate, "key-1", k -> delegate,
                () -> DEFAULT_MODELS,
                () -> List.of(new FailoverChatModel.ApiKeySlot("key#1", "key-1")),
                true, Duration.ofSeconds(60), Duration.ofSeconds(300), clock
        );

        assertThat(failover.getOptions()).isSameAs(delegateOptions);

        // Even if caller builds a Prompt with generic DefaultChatOptions, FailoverChatModel coerces it safely
        Prompt genericPrompt = new Prompt("hello",
                org.springframework.ai.chat.prompt.ChatOptions.builder().temperature(0.3).build());
        List<String> chunks = failover.stream(genericPrompt)
                .map(r -> r.getResult().getOutput().getText())
                .collectList()
                .block();
        assertThat(chunks).containsExactly("ok-stream");
    }

    @Test
    @DisplayName("Applies model-family thinking options cleanly when failing over from Gemini 3.x to Gemini 2.5")
    void appliesModelAwareThinkingAndMaxOutputTokensAcrossFailover() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T15:00:00Z"));
        List<GoogleGenAiChatOptions> capturedOptions = new ArrayList<>();

        ChatModel delegate = mock(ChatModel.class);
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            Prompt p = inv.getArgument(0);
            GoogleGenAiChatOptions opts = (GoogleGenAiChatOptions) p.getOptions();
            capturedOptions.add(opts);
            if (MODEL_2.equals(opts.getModel())) {
                throw new RuntimeException("429 RESOURCE_EXHAUSTED");
            }
            return textResponse("ok-" + opts.getModel());
        });

        FailoverChatModel failover = new FailoverChatModel(
                delegate,
                "key-1",
                k -> delegate,
                () -> List.of(MODEL_2, MODEL_3),
                () -> List.of(new FailoverChatModel.ApiKeySlot("key#1", "key-1")),
                true,
                Duration.ofSeconds(60),
                Duration.ofSeconds(300),
                clock,
                8192,
                org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel.LOW,
                1024
        );

        ChatResponse res = failover.call(new Prompt("test"));
        assertThat(res.getResult().getOutput().getText()).isEqualTo("ok-" + MODEL_3);
        assertThat(capturedOptions).hasSize(2);

        // Attempt 1: gemini-3.1-flash-lite -> thinkingLevel=LOW, thinkingBudget=null, maxOutputTokens=8192
        GoogleGenAiChatOptions g3 = capturedOptions.get(0);
        assertThat(g3.getModel()).isEqualTo(MODEL_2);
        assertThat(g3.getMaxOutputTokens()).isEqualTo(8192);
        assertThat(g3.getThinkingLevel())
                .isEqualTo(org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel.LOW);
        assertThat(g3.getThinkingBudget()).isNull();

        // Attempt 2: gemini-2.5-flash-lite -> thinkingLevel=null, thinkingBudget=1024, maxOutputTokens=8192
        GoogleGenAiChatOptions g25 = capturedOptions.get(1);
        assertThat(g25.getModel()).isEqualTo(MODEL_3);
        assertThat(g25.getMaxOutputTokens()).isEqualTo(8192);
        assertThat(g25.getThinkingLevel()).isNull();
        assertThat(g25.getThinkingBudget()).isEqualTo(1024);
    }
}
