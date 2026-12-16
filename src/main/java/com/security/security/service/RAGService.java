package com.security.security.service;

import com.security.security.ai.config.GeminiOptionsHelper;
import com.security.security.dto.RAGResponseDTO;
import com.security.security.util.ModelContextHandleCodec;
import com.security.security.dtorequest.RAGQueryPayload;
import com.security.security.entity.Document;
import com.security.security.client.WorkspaceServiceClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.SystemPromptTemplate;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Set;
import java.util.HashSet;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.LinkedHashMap;
import com.security.security.entity.enumeration.ChunkType;
import com.security.security.entity.WikiPage;
import com.security.security.entity.WikiLink;
import com.security.security.repository.WikiPageRepository;
import com.security.security.repository.WikiLinkRepository;
import com.security.security.repository.EmbeddingRepository;
import com.security.security.entity.enumeration.WikiPageType;
import com.security.security.entity.enumeration.SecurityClassification;

@Service
@Slf4j
@RequiredArgsConstructor
public class RAGService {

    private static final String MEETING_SHARED_RAG_SCOPE = "MEETING_SHARED";

    private static final String RAG_RESPONSE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "summary":            { "type": "string" },
                "details":            { "type": "array", "items": { "type": "string" } },
                "sources":            { "type": "array", "items": { "type": "string" } },
                "confidence":         { "type": "string", "enum": ["HIGH","MEDIUM","LOW","NONE"] },
                "confidenceScore":    { "type": "number" },
                "suggestedFollowUps": { "type": "array", "items": { "type": "string" }, "maxItems": 3 }
              },
              "required": ["summary", "details", "sources", "confidence", "confidenceScore", "suggestedFollowUps"]
            }
            """;

    // Similarity score thresholds for confidence classification
    private static final double CONFIDENCE_HIGH   = 0.65;
    private static final double CONFIDENCE_MEDIUM = 0.40;
    // Below LOW_GUARD → skip LLM, return "I don't know" immediately
    private static final double CONFIDENCE_LOW_GUARD = 0.25;

    private final ChatClient chatClient;
    private final VectorStore vectorStore;
    private final DocumentService documentService;
    private final ConversationService conversationService;
    private final ChatMemory chatMemory;
    private final WorkspaceServiceClient workspaceServiceClient;
    private final ObjectMapper objectMapper;
    private final WikiPageRepository wikiPageRepository;
    private final WikiLinkRepository wikiLinkRepository;
    private final EmbeddingRepository embeddingRepository;
    private final KeywordSearchService keywordSearchService;
    private final RerankService rerankService;

    @Value("${rag.top-k:5}")
    private int topK;

    @Value("${rag.similarity-threshold:0.2}")
    private double similarityThreshold;

    @Value("${rag.llm.temperature:0.2}")
    private double ragTemperature = 0.2;

    @Value("${llm.gemini.max-output-tokens:8192}")
    private int maxOutputTokens = GeminiOptionsHelper.DEFAULT_MAX_OUTPUT_TOKENS;

    /**
     * Perform a RAG query based on knowledge-service request
     */
    public RAGResponseDTO performRAGQuery(RAGQueryPayload payload) {
        log.info("Performing permission-aware RAG query for user: {}", payload.getUserId());

        // Fast-path intent detection & query understanding
        QueryUnderstandingResult qu = understandQuery(payload.getQuery(), payload.getConversationId());
        if (qu.intent() == QueryIntent.GREETING || qu.intent() == QueryIntent.CHITCHAT) {
            log.info("[RAG] Fast-path short-circuit for intent={}", qu.intent());
            return buildDirectIntentResponse(qu.intent(), payload.getQuery());
        }
        String effectiveQuery = qu.effectiveQuery();

        int maxResults = payload.getOptions() != null ? payload.getOptions().getMaxResults() : topK;
        double minScore = payload.getOptions() != null ? payload.getOptions().getMinScore() : similarityThreshold;
        String pageType = payload.getOptions() != null ? payload.getOptions().getPageType() : null;

        List<org.springframework.ai.document.Document> relevantDocs = executeHybridSearchAndExpansion(
                effectiveQuery,
                payload.getUserPermissions(),
                payload.getUserId(),
                maxResults,
                minScore,
                pageType
        );
        log.info("Found {} relevant documents for RAG", relevantDocs.size());

        boolean[] partialResults = new boolean[]{false};
        buildFilterExpression(payload.getUserPermissions(), payload.getUserId(), partialResults);

        // ── "I don't know" guard ──────────────────────────────────────────────
        ConfidenceResult conf = computeConfidence(relevantDocs);
        log.info("[RAG] confidence={} score={} docs={}", conf.level(), conf.score(), relevantDocs.size());

        if (conf.level().equals("NONE") || conf.score() < CONFIDENCE_LOW_GUARD) {
            log.info("[RAG] Guard triggered — skipping LLM, returning no-context response");
            return iDontKnowResponse(partialResults[0]);
        }
        // ─────────────────────────────────────────────────────────────────────

        ModelContextHandleCodec.CodecSession session = ModelContextHandleCodec.createSession(relevantDocs);
        String context = session.encodeContext();
        String systemPrompt = buildSystemPrompt(conf.level(), conf.score());
        String userPrompt = buildUserPrompt(effectiveQuery, context);

        ChatResponse response = chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .options(GoogleGenAiChatOptions.builder()
                        .responseMimeType("application/json")
                        .responseSchema(RAG_RESPONSE_SCHEMA)
                        .maxOutputTokens(maxOutputTokens > 0 ? maxOutputTokens : GeminiOptionsHelper.DEFAULT_MAX_OUTPUT_TOKENS)
                        .temperature(ragTemperature >= 0.0 ? ragTemperature : 0.2))
                .call()
                .chatResponse();

        String rawAnswer = cleanResponse(response.getResult().getOutput().getText());
        String unmaskedAnswer = session.unmaskText(rawAnswer);

        // Parse suggestedFollowUps from the LLM JSON response
        List<String> followUps = extractFollowUps(unmaskedAnswer);

        // Resolve verified sources using CodecSession
        List<RAGResponseDTO.SourceDTO> sources = session.resolveVerifiedSources(rawAnswer, relevantDocs);

        Map<String, Object> metadata = new HashMap<>();
        if (partialResults[0]) metadata.put("partial_results", true);
        metadata.put("confidence", conf.level());
        metadata.put("confidenceScore", conf.score());

        return RAGResponseDTO.builder()
                .answer(unmaskedAnswer)
                .sources(sources)
                .metadata(metadata)
                .confidence(conf.level())
                .confidenceScore(conf.score())
                .suggestedFollowUps(followUps)
                .build();
    }

    /**
     * Generate answer using RAG + Chat Memory + Streaming
     */
    public Flux<String> generateAnswerStream(Long conversationId, String question, String userId, RAGQueryPayload.UserPermissionContext permissions) {
        return generateAnswerStream(conversationId, question, userId, permissions, true).tokens();
    }

    /**
     * Meeting voice owns its message persistence and terminal status. This
     * stream therefore preserves provider errors/cancellation for its caller
     * instead of converting them into an empty successful response.
     */
    public MeetingAnswerStream generateMeetingAnswerStream(Long conversationId, String question, String userId,
                                                            RAGQueryPayload.UserPermissionContext permissions) {
        return generateAnswerStream(conversationId, question, userId, permissions, false);
    }

    private MeetingAnswerStream generateAnswerStream(Long conversationId, String question, String userId,
                                                     RAGQueryPayload.UserPermissionContext permissions,
                                                     boolean persistConversation) {
        log.info("Generating RAG answer with memory");
        long startTime = System.currentTimeMillis();

        try {
            // 1. Check documents
            List<Document> documents = documentService.getCompletedDocuments(userId);
            if (documents.isEmpty()) {
                return new MeetingAnswerStream(
                        Flux.just("Hệ thống chưa có tài liệu nội bộ nào được upload."), List.of());
            }

            // 2. Fast-path intent detection & query understanding
            QueryUnderstandingResult qu = understandQuery(question, conversationId);
            if (qu.intent() == QueryIntent.GREETING || qu.intent() == QueryIntent.CHITCHAT) {
                log.info("[RAG stream] Fast-path short-circuit for intent={}", qu.intent());
                RAGResponseDTO directResp = buildDirectIntentResponse(qu.intent(), question);
                String json = directResp.getAnswer();
                if (persistConversation) {
                    conversationService.saveMessage(conversationId, "assistant", json, null, 10);
                }
                return new MeetingAnswerStream(Flux.just(json), Collections.emptyList());
            }
            String effectiveQuestion = qu.effectiveQuery();

            // 3. Hybrid Search & Graph Context Expansion
            List<org.springframework.ai.document.Document> relevantDocs = executeHybridSearchAndExpansion(
                    effectiveQuestion,
                    permissions,
                    userId,
                    topK,
                    similarityThreshold
            );
            List<MeetingSource> meetingSources = toMeetingSources(relevantDocs);

            boolean[] partialResults = new boolean[]{false};
            buildFilterExpression(permissions, userId, partialResults);

            // ── "I don't know" guard ──────────────────────────────────────────
            ConfidenceResult conf = computeConfidence(relevantDocs);
            log.info("[RAG stream] confidence={} score={} docs={}", conf.level(), conf.score(), relevantDocs.size());

            if (conf.level().equals("NONE") || conf.score() < CONFIDENCE_LOW_GUARD) {
                log.info("[RAG stream] Guard triggered — returning no-context JSON");
                String fallback = iDontKnowResponse(partialResults[0]).getAnswer();
                return new MeetingAnswerStream(Flux.just(fallback), meetingSources);
            }
            // ─────────────────────────────────────────────────────────────────

            // 4. Build context with CodecSession
            ModelContextHandleCodec.CodecSession session = ModelContextHandleCodec.createSession(relevantDocs);
            String context = session.encodeContext();
            ModelContextHandleCodec.StreamHoldbackDecoder holdbackDecoder = session.createHoldbackDecoder();

            // 5. Prompt (use effectiveQuestion + computed confidence)
            String systemPrompt = buildSystemPrompt(conf.level(), conf.score());
            String userPrompt = buildUserPrompt(effectiveQuestion, context);

            // 6. The standard chat path owns its persistence. Meeting voice
            // persists user/assistant messages transactionally by turnId.
            if (persistConversation) {
                conversationService.saveMessage(conversationId, "user", question, null, null);
            }

            StringBuilder fullResponse = new StringBuilder();

            MessageChatMemoryAdvisor advisor = MessageChatMemoryAdvisor.builder(chatMemory).build();

            java.util.concurrent.atomic.AtomicBoolean jsonStarted = new java.util.concurrent.atomic.AtomicBoolean(false);
            StringBuilder preJsonBuffer = new StringBuilder();

            Flux<String> rawTokenStream = GeminiOptionsHelper.extractTextAndValidateFinishReason(
                    chatClient.prompt()
                            .system(systemPrompt)
                            .user(userPrompt)
                            .advisors(a -> a.advisors(advisor).param(ChatMemory.CONVERSATION_ID, conversationId.toString()))
                            .options(GoogleGenAiChatOptions.builder()
                                    .responseMimeType("application/json")
                                    .responseSchema(RAG_RESPONSE_SCHEMA)
                                    .maxOutputTokens(maxOutputTokens > 0 ? maxOutputTokens : GeminiOptionsHelper.DEFAULT_MAX_OUTPUT_TOKENS)
                                    .temperature(ragTemperature >= 0.0 ? ragTemperature : 0.2))
                            .stream()
                            .chatResponse(),
                    "RAGService");

            Flux<String> answerStream = rawTokenStream
                    .map(token -> {
                        if (jsonStarted.get()) {
                            return holdbackDecoder.decodeToken(token);
                        }
                        int braceIdx = token.indexOf("{");
                        if (braceIdx != -1) {
                            jsonStarted.set(true);
                            preJsonBuffer.setLength(0);
                            return holdbackDecoder.decodeToken(token.substring(braceIdx));
                        }
                        preJsonBuffer.append(token);
                        return "";
                    })
                    .concatWith(Flux.defer(() -> {
                        if (jsonStarted.get()) {
                            String flushed = holdbackDecoder.flush();
                            return flushed.isEmpty() ? Flux.empty() : Flux.just(flushed);
                        }
                        // Fallback: if model returned plain text without opening '{', wrap it into valid JSON
                        // instead of returning an empty response.
                        String plainText = session.unmaskText(preJsonBuffer.toString().trim());
                        if (plainText.isBlank()) {
                            return Flux.empty();
                        }
                        return Flux.just(wrapPlainTextFallbackJson(plainText, conf.level(), conf.score()));
                    }))
                    .filter(token -> !token.isEmpty());

            if (partialResults[0] && persistConversation) {
                answerStream = answerStream.concatWith(Flux.just("\n\n*Chú ý: Hệ thống quản lý phòng ban hiện đang bảo trì. Kết quả tìm kiếm chỉ truy xuất dữ liệu trong Workspace này.*"));
            }

            // 7. CALL LLM WITH MEMORY
            Flux<String> processedStream = answerStream
                    .doOnNext(token -> {
                        if (persistConversation) {
                            fullResponse.append(token);
                        }
                    })
                    .doOnError(e -> log.error("RAG stream error: {}", e.getMessage()))
                    .doFinally(signal -> {
                        long duration = System.currentTimeMillis() - startTime;

                        // Only persist complete responses so truncated/failed JSON never pollutes DB history
                        if (persistConversation && signal == SignalType.ON_COMPLETE && fullResponse.length() > 0) {
                            conversationService.saveMessage(
                                    conversationId,
                                    "assistant",
                                    fullResponse.toString(),
                                    null,
                                    (int) duration);

                            List<com.security.security.entity.Message> msgs = conversationService.getMessages(conversationId);
                            if (msgs.size() <= 2) {
                                conversationService.updateConversationTitle(conversationId, question);
                            }
                        } else if (persistConversation && signal != SignalType.ON_COMPLETE) {
                            log.warn("RAG skipping assistant message persistence due to signal={} (partial chars={})",
                                    signal, fullResponse.length());
                        }

                        log.info("RAG finished (signal={}). chars={}, duration={}ms", signal,
                                persistConversation ? fullResponse.length() : 0, duration);
                    });
            return new MeetingAnswerStream(processedStream, meetingSources);

        } catch (Exception e) {
            log.error("Error in RAG pipeline", e);
            return new MeetingAnswerStream(Flux.error(e), List.of());
        }
    }

    private List<MeetingSource> toMeetingSources(List<org.springframework.ai.document.Document> documents) {
        java.util.LinkedHashMap<String, MeetingSource> sources = new java.util.LinkedHashMap<>();
        for (org.springframework.ai.document.Document document : documents) {
            Map<String, Object> metadata = document.getMetadata();
            String documentId = getString(metadata, "documentId", "");
            String chunkId = document.getId();
            if (documentId.isBlank() || chunkId == null || chunkId.isBlank()) {
                continue;
            }
            String title = getString(metadata, "fileName", "Tài liệu nội bộ");
            MeetingSource source = new MeetingSource(documentId, title, chunkId);
            sources.putIfAbsent(documentId + ':' + chunkId, source);
            if (sources.size() >= 10) {
                break;
            }
        }
        return List.copyOf(sources.values());
    }

    public record MeetingAnswerStream(Flux<String> tokens, List<MeetingSource> sources) {
    }

    public record MeetingSource(String documentId, String title, String chunkId) {
    }

    /**
     * Format retrieved documents as context string with direct search results and related graph-expanded pages.
     */
    private String formatContext(List<org.springframework.ai.document.Document> docs) {
        StringBuilder context = new StringBuilder();
        List<org.springframework.ai.document.Document> directDocs = new ArrayList<>();
        List<org.springframework.ai.document.Document> relatedDocs = new ArrayList<>();
        
        for (org.springframework.ai.document.Document doc : docs) {
            if ("wiki-graph-extension".equals(getString(doc.getMetadata(), "type", ""))) {
                relatedDocs.add(doc);
            } else {
                directDocs.add(doc);
            }
        }

        context.append("[Direct Search Results]\n");
        for (int i = 0; i < directDocs.size(); i++) {
            org.springframework.ai.document.Document doc = directDocs.get(i);
            Map<String, Object> meta = doc.getMetadata();
            String fileName = getString(meta, "fileName", "Unknown");
            String keywords = getString(meta, "excerpt_terms", "");
            String chunkTitle = getString(meta, "chunkTitle", "");
            String topic = !keywords.isBlank() ? keywords : !chunkTitle.isBlank() ? chunkTitle : fileName;
            context.append(String.format("[Nguồn %d — %s > %s]\n%s\n\n", i + 1, fileName, topic, doc.getText()));
        }

        if (!relatedDocs.isEmpty()) {
            context.append("[Related Wiki Pages]\n");
            for (int i = 0; i < relatedDocs.size(); i++) {
                org.springframework.ai.document.Document doc = relatedDocs.get(i);
                Map<String, Object> meta = doc.getMetadata();
                String title = getString(meta, "fileName", "Unknown");
                context.append(String.format("- %s: %s\n", title, doc.getText()));
            }
            context.append("\n");
        }

        return context.toString();
    }

    private String getString(Map<String, Object> meta, String key, String fallback) {
        if (meta == null)
            return fallback;
        Object v = meta.get(key);
        return (v != null && !v.toString().isBlank()) ? v.toString() : fallback;
    }

    /**
     * Extract suggestedFollowUps array from the LLM's JSON response string.
     * Returns empty list on any parse failure — never throws.
     */
    @SuppressWarnings("unchecked")
    private List<String> extractFollowUps(String jsonAnswer) {
        if (jsonAnswer == null || jsonAnswer.isBlank()) return Collections.emptyList();
        try {
            JsonNode root = objectMapper.readTree(jsonAnswer);
            JsonNode node = root.path("suggestedFollowUps");
            if (node.isArray()) {
                List<String> result = new ArrayList<>();
                node.forEach(el -> {
                    String text = el.asText("").strip();
                    if (!text.isBlank()) result.add(text);
                });
                return result;
            }
        } catch (Exception e) {
            log.debug("[RAG] Could not parse suggestedFollowUps from response: {}", e.getMessage());
        }
        return Collections.emptyList();
    }

    private String wrapPlainTextFallbackJson(String plainText, String confidenceLevel, double confidenceScore) {
        try {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("summary", plainText);
            fallback.put("details", Collections.emptyList());
            fallback.put("sources", Collections.emptyList());
            fallback.put("confidence", confidenceLevel);
            fallback.put("confidenceScore", confidenceScore);
            fallback.put("suggestedFollowUps", Collections.emptyList());
            return objectMapper != null
                    ? objectMapper.writeValueAsString(fallback)
                    : "{\"summary\":" + new ObjectMapper().writeValueAsString(plainText)
                      + ",\"details\":[],\"sources\":[],\"confidence\":\"" + confidenceLevel
                      + "\",\"confidenceScore\":" + confidenceScore + ",\"suggestedFollowUps\":[]}";
        } catch (Exception e) {
            return plainText;
        }
    }

    /**
     * Build system prompt, injecting retrieval confidence so the LLM echoes it in the JSON output.
     * The LLM does not compute confidence — it just copies the pre-computed values into the schema.
     */
    private String buildSystemPrompt(String confidenceLevel, double confidenceScore) {
        return """
                Bạn là AI trợ lý trả lời đầy đủ, chính xác dựa trên tài liệu nội bộ.

                ## NGUYÊN TẮC TỐI THƯỢNG:
                - Toàn bộ phản hồi phải là MỘT đối tượng JSON hợp lệ duy nhất bắt đầu bằng '{' và kết thúc bằng '}'. Không viết lời dẫn hay markdown bao bọc bên ngoài JSON.
                - Chỉ trả lời dựa trên thông tin ngữ cảnh được cung cấp. Không tự suy diễn ngoài tài liệu.
                - Bên trong JSON, hãy giải thích rõ ràng, mạch lạc và trình bày ĐẦY ĐỦ các bước thực hiện, điều kiện áp dụng, quy định, giới hạn, ngoại lệ, số liệu và ví dụ cụ thể có trong tài liệu vào mảng "details" — không tóm lược sơ sài bỏ sót chi tiết quan trọng.
                - Có thể sử dụng định dạng Markdown trong từng phần tử của "details" (**in đậm**, danh sách con, `code`) miễn là escape hợp lệ trong chuỗi JSON.

                ## ĐỘ TIN CẬY TRUY XUẤT:
                Hệ thống đã tính sẵn: confidence="%s", confidenceScore=%.3f.
                Đặt ĐÚNG hai giá trị này vào JSON output — không được thay đổi.

                ## CÂU HỎI GỢI Ý (suggestedFollowUps):
                Dựa trên ngữ cảnh tài liệu và câu hỏi vừa trả lời, hãy sinh 2-3 câu hỏi tiếp theo
                mà người dùng có thể muốn hỏi. Câu hỏi phải ngắn gọn, cụ thể, và liên quan trực tiếp
                đến chủ đề vừa thảo luận. Không lặp lại câu hỏi gốc.

                ## QUY TẮC TRÍCH DẪN & HÌNH ẢNH:
                - Trong mảng "sources", CHỈ điền các mã handle tài liệu bạn thực sự sử dụng để trả lời (ví dụ: ["chunk://1", "wiki://1"]). Không được tự bịa handle.
                - Giữ nguyên các thẻ ảnh dạng ![caption](wkimg:NNNN) trong "details" đúng ngữ cảnh nếu tài liệu gốc có chứa hình ảnh đó. KHÔNG tự bịa thẻ ảnh wkimg mới.

                ## ĐỊNH DẠNG JSON BẮT BUỘC:
                {
                  "summary": "Tóm tắt trực tiếp câu trả lời (1-3 câu bằng tiếng Việt), nêu rõ kết luận chính",
                  "details": [
                    "**Mục / Bước 1**: Giải thích chi tiết điều kiện, quy trình hoặc thông số từ tài liệu",
                    "**Mục / Bước 2**: Trình bày đầy đủ lưu ý, ngoại lệ hoặc ví dụ cụ thể có trong tài liệu"
                  ],
                  "sources": ["chunk://1"],
                  "confidence": "%s",
                  "confidenceScore": %.3f,
                  "suggestedFollowUps": ["Câu hỏi gợi ý 1?", "Câu hỏi gợi ý 2?", "Câu hỏi gợi ý 3?"]
                }
                """.formatted(confidenceLevel, confidenceScore, confidenceLevel, confidenceScore);
    }

    // Keep zero-arg overload for callers that don't have confidence yet (unused paths)
    private String buildSystemPrompt() {
        return buildSystemPrompt("MEDIUM", 0.5);
    }

    /**
     * Build user prompt with context
     */
    private String buildUserPrompt(String question, String context) {
        return """
                Thông tin:
                %s

                Câu hỏi:
                %s

                Trả về JSON duy nhất.
                """.formatted(context, question);
    }

    // ── Confidence helpers ────────────────────────────────────────────────────

    private record ConfidenceResult(String level, double score) {}

    /**
     * Compute retrieval confidence from similarity scores of retrieved documents.
     * Uses max score as primary signal and doc count as secondary signal.
     */
    private ConfidenceResult computeConfidence(List<org.springframework.ai.document.Document> docs) {
        if (docs.isEmpty()) return new ConfidenceResult("NONE", 0.0);

        List<org.springframework.ai.document.Document> directDocs = docs.stream()
                .filter(d -> {
                    Map<String, Object> m = d.getMetadata();
                    if (m == null) return true;
                    return !"wiki-graph-extension".equals(m.get("type"))
                            && !"wiki-graph-extension".equals(m.get("matchType"));
                })
                .toList();

        List<org.springframework.ai.document.Document> targetDocs = directDocs.isEmpty() ? docs : directDocs;

        double maxScore = targetDocs.stream()
                .mapToDouble(this::extractEffectiveScore)
                .max().orElse(0.0);
        double avgScore = targetDocs.stream()
                .mapToDouble(this::extractEffectiveScore)
                .average().orElse(0.0);

        // Blend max (70%) + avg (30%) to reduce outlier bias
        double blended = maxScore * 0.7 + avgScore * 0.3;
        double rounded = Math.round(blended * 1000.0) / 1000.0;

        String level;
        if (blended >= CONFIDENCE_HIGH && targetDocs.size() >= 2) level = "HIGH";
        else if (blended >= CONFIDENCE_MEDIUM)                    level = "MEDIUM";
        else                                                      level = "LOW";

        return new ConfidenceResult(level, rounded);
    }

    private double extractEffectiveScore(org.springframework.ai.document.Document doc) {
        if (doc == null) return 0.0;
        if (doc.getMetadata() != null && doc.getMetadata().containsKey("effectiveScore")) {
            Object s = doc.getMetadata().get("effectiveScore");
            if (s instanceof Number n) return n.doubleValue();
            try { return Double.parseDouble(s.toString()); } catch (Exception ignored) {}
        }
        return doc.getScore() != null ? doc.getScore() : 0.0;
    }

    /**
     * Build a structured "I don't know" RAGResponseDTO (no LLM call).
     */
    private RAGResponseDTO iDontKnowResponse(boolean partialResults) {
        Map<String, Object> meta = new HashMap<>();
        if (partialResults) meta.put("partial_results", true);
        meta.put("guard", "no_relevant_context");

        String answer = """
                {"summary":"Không tìm thấy thông tin liên quan trong tài liệu nội bộ.",\
                "details":["Câu hỏi của bạn không khớp với nội dung nào trong kho tài liệu hiện có.",\
                "Hãy thử đặt câu hỏi theo cách khác hoặc kiểm tra lại từ khoá."],\
                "sources":[],"confidence":"NONE","confidenceScore":0.0,\
                "suggestedFollowUps":[]}""";

        return RAGResponseDTO.builder()
                .answer(answer)
                .sources(Collections.emptyList())
                .metadata(meta)
                .confidence("NONE")
                .confidenceScore(0.0)
                .suggestedFollowUps(Collections.emptyList())
                .build();
    }

    // ── Query Understanding & Fast-Path ──────────────────────────────────────

    public record QueryUnderstandingResult(
            String effectiveQuery,
            QueryIntent intent,
            boolean fastPath
    ) {}

    public QueryIntent detectFastPathIntent(String query) {
        if (query == null || query.isBlank()) return null;
        String normalized = query.trim().toLowerCase();
        normalized = normalized.replaceAll("[\\.,!?:~]+$", "").strip();
        if (normalized.length() > 60) return null;

        if (normalized.matches("^(xin\\s+chào|chào|hello|hi|hey|good\\s+(morning|afternoon|evening)|alô|alo)\\b.*$")) {
            return QueryIntent.GREETING;
        }
        if (normalized.matches("^(cảm\\s+ơn|thanks|thank\\s+you)\\b.*$")) {
            return QueryIntent.CHITCHAT;
        }
        if (normalized.matches(".*(bạn\\s+là\\s+ai|mày\\s+là\\s+ai|who\\s+are\\s+you|giới\\s+thiệu\\s+(về\\s+)?(bản\\s+thân|bạn)|bạn\\s+(làm\\s+được|có\\s+thể\\s+làm)\\s+gì|what\\s+can\\s+you\\s+do).*")) {
            return QueryIntent.CHITCHAT;
        }
        return null;
    }

    public QueryIntent classifyIntentHeuristically(String query) {
        if (query == null || query.isBlank()) return QueryIntent.FACTUAL_RAG;
        String lower = query.toLowerCase();
        if (lower.matches(".*(tóm\\s+tắt|tổng\\s+hợp|tổng\\s+quan|toàn\\s+bộ|sơ\\s+lược|summar(y|ize)|overview).*")) {
            return QueryIntent.SUMMARIZATION;
        }
        if (lower.matches(".*(so\\s+sánh|khác\\s+nhau|khác\\s+gì|điểm\\s+khác|compar(e|ison)|versus|\\bvs\\b).*")) {
            return QueryIntent.COMPARISON;
        }
        if (lower.matches(".*(lỗi|sửa\\s+lỗi|khắc\\s+phục|không\\s+hoạt\\s+động|troubleshoot|debug|fix|error|issue|failed|bị\\s+hỏng).*")) {
            return QueryIntent.TROUBLESHOOTING;
        }
        return QueryIntent.FACTUAL_RAG;
    }

    public QueryUnderstandingResult salvageStructuredQueryOutput(String rawJson, String originalQuery) {
        if (rawJson == null || rawJson.isBlank()) {
            return new QueryUnderstandingResult(originalQuery, classifyIntentHeuristically(originalQuery), false);
        }
        String rewriteQuery = null;
        String intentStr = null;

        try {
            JsonNode node = objectMapper.readTree(rawJson);
            if (node.has("rewriteQuery") && !node.get("rewriteQuery").asText().isBlank()) {
                rewriteQuery = node.get("rewriteQuery").asText().strip();
            }
            if (node.has("intent") && !node.get("intent").asText().isBlank()) {
                intentStr = node.get("intent").asText().strip();
            }
        } catch (Exception ignored) {
            // Fallback to regex salvage if truncated JSON or syntax error
        }

        if (rewriteQuery == null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"rewriteQuery\"\\s*:\\s*\"([^\"\\r\\n]+)").matcher(rawJson);
            if (m.find()) {
                rewriteQuery = m.group(1).replaceAll("\"$", "").strip();
            }
        }
        if (intentStr == null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"intent\"\\s*:\\s*\"?([A-Za-z_]+)\"?").matcher(rawJson);
            if (m.find()) {
                intentStr = m.group(1).strip();
            }
        }

        String finalQuery = (rewriteQuery != null && !rewriteQuery.isBlank()) ? rewriteQuery : originalQuery;
        QueryIntent finalIntent = intentStr != null ? QueryIntent.fromString(intentStr) : classifyIntentHeuristically(finalQuery);
        return new QueryUnderstandingResult(finalQuery, finalIntent, false);
    }

    public QueryUnderstandingResult understandQuery(String originalQuery, Long conversationId) {
        if (originalQuery == null || originalQuery.isBlank()) {
            return new QueryUnderstandingResult("", QueryIntent.FACTUAL_RAG, false);
        }
        QueryIntent fastPath = detectFastPathIntent(originalQuery);
        if (fastPath != null) {
            return new QueryUnderstandingResult(originalQuery, fastPath, true);
        }

        if (conversationId == null) {
            return new QueryUnderstandingResult(originalQuery, classifyIntentHeuristically(originalQuery), false);
        }

        List<com.security.security.entity.Message> history = new ArrayList<>(
                conversationService.getRecentMessages(conversationId, 6));
        if (!history.isEmpty()
                && "user".equals(history.getFirst().getRole())
                && originalQuery.equals(history.getFirst().getContent())) {
            history.removeFirst();
        }
        if (history.size() < 2) {
            return new QueryUnderstandingResult(originalQuery, classifyIntentHeuristically(originalQuery), false);
        }

        StringBuilder historyStr = new StringBuilder();
        for (com.security.security.entity.Message msg : history) {
            String role = "user".equals(msg.getRole()) ? "User" : "Assistant";
            String content = msg.getContent();
            if ("assistant".equals(msg.getRole())) {
                try {
                    JsonNode node = objectMapper.readTree(content);
                    String summary = node.path("summary").asText("");
                    content = summary.isBlank()
                            ? (content.length() > 250 ? content.substring(0, 250) + "..." : content)
                            : summary;
                } catch (Exception ignored) {
                    if (content.length() > 250) content = content.substring(0, 250) + "...";
                }
            }
            historyStr.append(role).append(": ").append(content).append("\n");
        }

        String prompt = """
                Given the conversation history and the user's latest follow-up question:
                1. Classify the user's intent into ONE of: FACTUAL_RAG, SUMMARIZATION, COMPARISON, TROUBLESHOOTING, CHITCHAT, GREETING.
                2. Rewrite the follow-up question as a complete, standalone question that captures full intent without needing the conversation history (resolving pronouns like "nó", "đó", "cái này", "họ", "he", "she", "it", etc.).
                If the question is already self-contained, keep it unchanged.

                Return ONLY a valid JSON object in this exact format:
                {"rewriteQuery": "<standalone question>", "intent": "<INTENT>"}

                Conversation history:
                %s
                Follow-up question: %s
                JSON:""".formatted(historyStr, originalQuery);

        try {
            String response = chatClient.prompt()
                    .user(prompt)
                    .options(GoogleGenAiChatOptions.builder().temperature(0.0))
                    .call()
                    .content();

            QueryUnderstandingResult result = salvageStructuredQueryOutput(response, originalQuery);
            if (!result.effectiveQuery().equals(originalQuery)) {
                log.info("[QueryUnderstand] '{}' → '{}' (intent={})", originalQuery, result.effectiveQuery(), result.intent());
            }
            return result;
        } catch (Exception e) {
            log.warn("[QueryUnderstand] LLM call failed, falling back to heuristic. Error: {}", e.getMessage());
            return new QueryUnderstandingResult(originalQuery, classifyIntentHeuristically(originalQuery), false);
        }
    }

    public String rewriteQueryWithContext(String originalQuery, Long conversationId) {
        return understandQuery(originalQuery, conversationId).effectiveQuery();
    }

    public RAGResponseDTO buildDirectIntentResponse(QueryIntent intent, String query) {
        Map<String, Object> meta = new HashMap<>();
        meta.put("intent", intent.name());
        meta.put("fast_path", true);

        String summary;
        List<String> details;
        List<String> followUps;

        if (intent == QueryIntent.GREETING) {
            summary = "Xin chào! Tôi là trợ lý AI quản lý tri thức và tài liệu nội bộ.";
            details = List.of(
                "Tôi có thể hỗ trợ bạn tra cứu thông tin trong các tài liệu nội bộ, chính sách, hướng dẫn kỹ thuật và hệ thống Wiki.",
                "Hãy đặt câu hỏi hoặc yêu cầu tóm tắt về bất kỳ chủ đề nào bạn cần tìm hiểu!"
            );
            followUps = List.of(
                "Quy trình onboarding nhân viên mới",
                "Chính sách bảo mật thông tin nội bộ",
                "Hướng dẫn cấp quyền truy cập hệ thống"
            );
        } else {
            summary = "Rất vui được hỗ trợ bạn!";
            details = List.of(
                "Nếu bạn có thêm câu hỏi nào về tài liệu hoặc quy trình nội bộ, hãy cứ hỏi tôi nhé!"
            );
            followUps = Collections.emptyList();
        }

        String answerJson;
        try {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("summary", summary);
            map.put("details", details);
            map.put("sources", Collections.emptyList());
            map.put("confidence", "HIGH");
            map.put("confidenceScore", 1.0);
            map.put("suggestedFollowUps", followUps);
            answerJson = objectMapper.writeValueAsString(map);
        } catch (Exception e) {
            answerJson = "{\"summary\":\"" + summary + "\",\"details\":[],\"sources\":[],\"confidence\":\"HIGH\",\"confidenceScore\":1.0,\"suggestedFollowUps\":[]}";
        }

        return RAGResponseDTO.builder()
                .answer(answerJson)
                .sources(Collections.emptyList())
                .metadata(meta)
                .confidence("HIGH")
                .confidenceScore(1.0)
                .suggestedFollowUps(followUps)
                .build();
    }

    private String formatFilter(org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op op) {
        return formatExpression(op.build());
    }

    private String formatExpression(org.springframework.ai.vectorstore.filter.Filter.Expression expr) {
        if (expr == null) return "";
        
        org.springframework.ai.vectorstore.filter.Filter.ExpressionType type = expr.type();
        org.springframework.ai.vectorstore.filter.Filter.Operand left = expr.left();
        org.springframework.ai.vectorstore.filter.Filter.Operand right = expr.right();
        
        String opStr = "";
        switch (type) {
            case AND -> opStr = " && ";
            case OR -> opStr = " || ";
            case EQ -> opStr = " == ";
            case NE -> opStr = " != ";
            case GT -> opStr = " > ";
            case GTE -> opStr = " >= ";
            case LT -> opStr = " < ";
            case LTE -> opStr = " <= ";
            case IN -> opStr = " in ";
            case NIN -> opStr = " nin ";
            default -> throw new IllegalArgumentException("Unknown type: " + type);
        }
        
        String leftStr = formatOperand(left);
        String rightStr = formatOperand(right);
        
        if (type == org.springframework.ai.vectorstore.filter.Filter.ExpressionType.AND || type == org.springframework.ai.vectorstore.filter.Filter.ExpressionType.OR) {
            return "(" + leftStr + opStr + rightStr + ")";
        }
        return leftStr + opStr + rightStr;
    }

    private String formatOperand(org.springframework.ai.vectorstore.filter.Filter.Operand operand) {
        if (operand instanceof org.springframework.ai.vectorstore.filter.Filter.Expression subExpr) {
            return formatExpression(subExpr);
        } else if (operand instanceof org.springframework.ai.vectorstore.filter.Filter.Key key) {
            return key.key();
        } else if (operand instanceof org.springframework.ai.vectorstore.filter.Filter.Value val) {
            Object v = val.value();
            if (v instanceof String) {
                return "'" + v + "'";
            }
            return String.valueOf(v);
        } else if (operand instanceof org.springframework.ai.vectorstore.filter.Filter.Group group) {
            org.springframework.ai.vectorstore.filter.Filter.Operand inner = group.content();
            if (inner instanceof org.springframework.ai.vectorstore.filter.Filter.Expression innerExpr
                    && (innerExpr.type() == org.springframework.ai.vectorstore.filter.Filter.ExpressionType.AND
                        || innerExpr.type() == org.springframework.ai.vectorstore.filter.Filter.ExpressionType.OR)) {
                return formatExpression(innerExpr);
            }
            return "(" + formatOperand(inner) + ")";
        }
        return "";
    }

    public org.springframework.ai.vectorstore.filter.Filter.Expression getFilterExpressionAST(RAGQueryPayload.UserPermissionContext context, String userId) {
        boolean[] partialResults = new boolean[]{false};
        return buildFilterExpressionAST(context, userId, partialResults);
    }

    public String getFilterExpressionStr(RAGQueryPayload.UserPermissionContext context, String userId) {
        boolean[] partialResults = new boolean[]{false};
        org.springframework.ai.vectorstore.filter.Filter.Expression expr = buildFilterExpressionAST(context, userId, partialResults);
        return formatExpression(expr);
    }

    private org.springframework.ai.vectorstore.filter.Filter.Expression buildFilterExpressionAST(RAGQueryPayload.UserPermissionContext context, String userId, boolean[] partialResults) {
        org.springframework.ai.vectorstore.filter.FilterExpressionBuilder b = new org.springframework.ai.vectorstore.filter.FilterExpressionBuilder();

        if (context == null) {
            return b.eq("collectionId", "none").build();
        }

        // 1. Resolve workspaceId
        String resolvedWorkspaceId = ScopeNormalizer.normalizeWorkspace(context.getWorkspaceId());

        if (isMeetingSharedScope(context)) {
            return buildMeetingSharedFilter(b, resolvedWorkspaceId);
        }

        // 2. Fetch workspace departmentId using WorkspaceServiceClient
        boolean isServiceFailure = false;
        String workspaceDeptId = "ALL";
        if (!"ALL".equals(resolvedWorkspaceId) && !"GLOBAL".equals(resolvedWorkspaceId)) {
            try {
                Map<String, Object> workspaceInfo = workspaceServiceClient.getWorkspace(resolvedWorkspaceId, userId);
                if (workspaceInfo == null || workspaceInfo.isEmpty()) {
                    isServiceFailure = true;
                } else {
                    workspaceDeptId = ScopeNormalizer.normalizeDepartment((String) workspaceInfo.get("departmentId"));
                }
            } catch (Exception e) {
                log.error("Failed to query workspace department from messaging-service for workspaceId={}", resolvedWorkspaceId, e);
                isServiceFailure = true;
            }
        }

        if (isServiceFailure) {
            partialResults[0] = true;
            return b.eq("workspaceId", resolvedWorkspaceId).build();
        }

        // 3. Check Admin / Super Admin status from roles/level
        List<String> roles = context.getRoles();
        Integer roleLevel = context.getRoleLevel();
        boolean isAdmin = false;
        if (roles != null) {
            if (roles.contains("SUPER_ADMIN") || roles.contains("ADMIN") || roles.contains("ORG_ADMIN")) {
                isAdmin = true;
            }
        }
        if (roleLevel != null && roleLevel <= 1) {
            isAdmin = true;
        }

        // Always group OR clauses so PgVectorFilterExpressionConverter emits explicit parentheses
        // (PostgreSQL jsonpath gives && higher precedence than ||).
        org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op wsGlobal =
                b.group(b.or(b.eq("workspaceId", "ALL"), b.eq("workspaceId", "GLOBAL")));
        org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op deptGlobal =
                b.group(b.or(b.eq("departmentId", "ALL"), b.eq("departmentId", "GLOBAL")));

        if (isAdmin) {
            // Admin can selection-filter the search scope via x-rag-scope header (in context.getRagScope())
            String ragScope = context.getRagScope();
            if (ragScope != null && !ragScope.trim().isEmpty()) {
                try {
                    JsonNode node = objectMapper.readTree(ragScope);
                    String type = node.path("type").asText("");
                    String id = node.path("id").asText("");
                    if ("department".equalsIgnoreCase(type)) {
                        return b.and(wsGlobal, b.eq("departmentId", id)).build();
                    } else if ("workspace".equalsIgnoreCase(type)) {
                        return b.eq("workspaceId", id).build();
                    }
                } catch (Exception e) {
                    log.error("Failed to parse x-rag-scope: {}", ragScope, e);
                }
            }
            if ("ALL".equals(resolvedWorkspaceId) || "GLOBAL".equals(resolvedWorkspaceId)) {
                return b.and(wsGlobal, deptGlobal).build();
            }
            // Default Admin scope: all documents in the current workspace or the workspace's department
            if (!"ALL".equals(workspaceDeptId) && !"GLOBAL".equals(workspaceDeptId)) {
                return b.or(
                    b.eq("workspaceId", resolvedWorkspaceId),
                    b.group(b.and(wsGlobal, b.eq("departmentId", workspaceDeptId)))
                ).build();
            }
            return b.eq("workspaceId", resolvedWorkspaceId).build();
        }

        // 4. Check if user is Guest
        boolean isGuest = false;
        if (roles != null && roles.contains("EXTERNAL_GUEST")) {
            isGuest = true;
        }
        if (roleLevel != null && roleLevel >= 6) {
            isGuest = true;
        }

        if (isGuest) {
            // Guest can only access PUBLIC non-HEAD documents in current workspace or its department
            org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op publicNonHeadClause = b.group(b.and(
                b.group(b.or(
                    b.eq("classification", "PUBLIC"),
                    b.eq("securityClassification", "PUBLIC")
                )),
                b.ne("allowedRoles", "HEAD")
            ));

            if ("ALL".equals(resolvedWorkspaceId) || "GLOBAL".equals(resolvedWorkspaceId)) {
                return b.and(
                    b.group(b.and(wsGlobal, deptGlobal)),
                    publicNonHeadClause
                ).build();
            }
            if (!"ALL".equals(workspaceDeptId) && !"GLOBAL".equals(workspaceDeptId)) {
                return b.and(
                    b.group(b.or(
                        b.eq("workspaceId", resolvedWorkspaceId),
                        b.group(b.and(wsGlobal, b.eq("departmentId", workspaceDeptId)))
                    )),
                    publicNonHeadClause
                ).build();
            }
            return b.and(b.eq("workspaceId", resolvedWorkspaceId), publicNonHeadClause).build();
        }

        // 5. Normal Employee / Manager / HEAD
        // Build filter: current workspace OR department-specific docs OR company-wide docs
        List<String> userDeptIds = new ArrayList<>();
        List<String> userHeadDeptIds = new ArrayList<>();
        if (context.getUserDepartments() != null) {
            for (RAGQueryPayload.DepartmentRole dr : context.getUserDepartments()) {
                if (dr.getDepartmentId() != null && !dr.getDepartmentId().isBlank()) {
                    userDeptIds.add(dr.getDepartmentId());
                    if (PermissionUtils.isHeadOrDeputy(dr.getRole())) {
                        userHeadDeptIds.add(dr.getDepartmentId());
                    }
                }
            }
        }

        boolean hasHeadRole = !userHeadDeptIds.isEmpty();
        List<org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op> exprList = new ArrayList<>();

        if ("ALL".equals(resolvedWorkspaceId) || "GLOBAL".equals(resolvedWorkspaceId)) {
            // Global workspace query: retrieve company-wide documents
            org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op globalDocs = b.and(wsGlobal, deptGlobal);
            if (!hasHeadRole) {
                globalDocs = b.and(globalDocs, b.ne("allowedRoles", "HEAD"));
            }
            exprList.add(b.group(globalDocs));

            // Also include department shared docs (workspace = ALL) for all departments the user belongs to
            for (String deptId : userDeptIds) {
                boolean isHeadInDept = userHeadDeptIds.contains(deptId);
                org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op sharedClause = b.and(
                    wsGlobal,
                    b.eq("departmentId", deptId)
                );
                if (!isHeadInDept) {
                    sharedClause = b.and(sharedClause, b.ne("allowedRoles", "HEAD"));
                }
                exprList.add(b.group(sharedClause));
            }
        } else {
            // 1. Company-wide (ALL/ALL) documents
            org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op companyDocs = b.and(wsGlobal, deptGlobal);
            if (!hasHeadRole) {
                companyDocs = b.and(companyDocs, b.ne("allowedRoles", "HEAD"));
            }
            exprList.add(b.group(companyDocs));

            // 2. Current workspace documents with no department restriction
            org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op wsDocs = b.and(
                b.eq("workspaceId", resolvedWorkspaceId),
                deptGlobal
            );
            if (!hasHeadRole) {
                wsDocs = b.and(wsDocs, b.ne("allowedRoles", "HEAD"));
            }
            exprList.add(b.group(wsDocs));

            // 3. Department-restricted documents for all departments the user belongs to
            for (String deptId : userDeptIds) {
                boolean isHeadInDept = userHeadDeptIds.contains(deptId);

                // Department documents in the current workspace
                org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op deptClause = b.and(
                    b.eq("workspaceId", resolvedWorkspaceId),
                    b.eq("departmentId", deptId)
                );
                if (!isHeadInDept) {
                    deptClause = b.and(deptClause, b.ne("allowedRoles", "HEAD"));
                }
                exprList.add(b.group(deptClause));

                // Department shared documents (workspaceId = ALL)
                org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op sharedClause = b.and(
                    wsGlobal,
                    b.eq("departmentId", deptId)
                );
                if (!isHeadInDept) {
                    sharedClause = b.and(sharedClause, b.ne("allowedRoles", "HEAD"));
                }
                exprList.add(b.group(sharedClause));
            }
        }

        // Fold the expression list using OR
        org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op combined = null;
        for (org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op op : exprList) {
            if (combined == null) {
                combined = op;
            } else {
                combined = b.or(combined, op);
            }
        }

        if (combined == null) {
            return b.eq("collectionId", "none").build();
        }

        return combined.build();
    }

    private String buildFilterExpression(RAGQueryPayload.UserPermissionContext context, String userId, boolean[] partialResults) {
        org.springframework.ai.vectorstore.filter.Filter.Expression expr = buildFilterExpressionAST(context, userId, partialResults);
        return formatExpression(expr);
    }


    private String cleanResponse(String raw) {
        return raw
                .replaceAll("(?s)Question:.*?\\n", "")
                .replaceAll("(?s)Constraint:.*?\\n", "")
                .replaceAll("(?s)Keyword search:.*?\\n", "")
                .replaceAll("(?s)Found in:.*?\\n", "")
                .trim();
    }

    public boolean isPageAccessible(WikiPage page, RAGQueryPayload.UserPermissionContext context, String userId) {
        // Shared defense-in-depth helper (also used by experimental Mongo storage engine)
        return PermissionUtils.isPageAccessible(page, context);
    }

    public List<org.springframework.ai.document.Document> expandContextWithWikiGraph(
            List<org.springframework.ai.document.Document> baseDocs,
            RAGQueryPayload.UserPermissionContext permissions,
            String userId) {
        List<org.springframework.ai.document.Document> expandedDocs = new ArrayList<>(baseDocs);
        
        // Keep track of slugs we've already included in baseDocs to avoid duplicates
        Set<String> existingSlugs = new HashSet<>();
        for (org.springframework.ai.document.Document doc : baseDocs) {
            if (doc.getMetadata().containsKey("slug")) {
                existingSlugs.add(doc.getMetadata().get("slug").toString());
            }
        }
        
        // Collect seed pages from baseDocs
        List<WikiPage> seedPages = new ArrayList<>();
        for (org.springframework.ai.document.Document doc : baseDocs) {
            String pageIdStr = getString(doc.getMetadata(), "wikiPageId", "");
            if (pageIdStr.isEmpty()) continue;
            try {
                Long pageId = Long.parseLong(pageIdStr);
                wikiPageRepository.findById(pageId).ifPresent(page -> {
                    if (isPageAccessible(page, permissions, userId)) {
                        existingSlugs.add(page.getSlug());
                        seedPages.add(page);
                    }
                });
            } catch (Exception ignored) {}
        }

        // Collect candidates from outgoing + incoming links of seed pages
        Map<String, WikiPage> candidatePages = new HashMap<>();
        Map<String, Double> candidateScores = new HashMap<>();

        for (WikiPage seedPage : seedPages) {
            // Outgoing links
            List<WikiLink> outgoing = wikiLinkRepository.findByFromPageId(seedPage.getId());
            for (WikiLink link : outgoing) {
                if (existingSlugs.contains(link.getToSlug())) continue;
                if (candidatePages.containsKey(link.getToSlug())) continue;
                wikiPageRepository.fetchBySlugAndWorkspaceId(link.getToSlug(), seedPage.getWorkspaceId())
                        .filter(p -> isPageAccessible(p, permissions, userId))
                        .ifPresent(p -> candidatePages.put(p.getSlug(), p));
            }

            // Incoming links
            List<WikiLink> incoming = wikiLinkRepository.findByToSlug(seedPage.getSlug());
            for (WikiLink link : incoming) {
                wikiPageRepository.findById(link.getFromPageId())
                        .filter(p -> !existingSlugs.contains(p.getSlug()) && !candidatePages.containsKey(p.getSlug()))
                        .filter(p -> isPageAccessible(p, permissions, userId))
                        .ifPresent(p -> candidatePages.put(p.getSlug(), p));
            }
        }

        // Score candidates with 4-signal model
        for (Map.Entry<String, WikiPage> entry : candidatePages.entrySet()) {
            WikiPage candidate = entry.getValue();
            double bestScore = 0.0;

            for (WikiPage seed : seedPages) {
                double score = 0.0;

                // Signal 1: Direct link (×3.0)
                score += 3.0;

                // Signal 2: Source overlap (×4.0) — same sourceDocumentId
                if (seed.getSourceDocumentId() != null && candidate.getSourceDocumentId() != null
                        && seed.getSourceDocumentId().equals(candidate.getSourceDocumentId())) {
                    score += 4.0;
                }

                // Signal 3: Type affinity (×1.0)
                if (seed.getPageType() != null && seed.getPageType() == candidate.getPageType()) {
                    score += 1.0;
                }

                bestScore = Math.max(bestScore, score);
            }

            candidateScores.put(entry.getKey(), bestScore);
        }

        // Sort by score, take top 5
        List<String> topCandidates = candidateScores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(5)
                .map(Map.Entry::getKey)
                .toList();

        for (String slug : topCandidates) {
            WikiPage page = candidatePages.get(slug);
            String summaryText = (page.getSummary() != null && !page.getSummary().isBlank())
                    ? page.getSummary()
                    : (page.getContent() != null ? page.getContent() : "");

            Map<String, Object> meta = new HashMap<>();
            meta.put("wikiPageId", page.getId().toString());
            meta.put("slug", page.getSlug());
            meta.put("fileName", page.getTitle());
            meta.put("type", "wiki-graph-extension");
            meta.put("relevanceScore", String.valueOf(candidateScores.get(slug)));

            expandedDocs.add(new org.springframework.ai.document.Document(summaryText, meta));
            existingSlugs.add(slug);
        }

        log.info("[RAGService] Graph expansion: {} seed pages → {} candidates → {} selected (top 5 by relevance)",
                seedPages.size(), candidatePages.size(), topCandidates.size());
        return expandedDocs;
    }

    public List<org.springframework.ai.document.Document> executeHybridSearchAndExpansion(
            String query,
            RAGQueryPayload.UserPermissionContext permissions,
            String userId,
            int maxResults,
            double minScore) {
        return executeHybridSearchAndExpansion(query, permissions, userId, maxResults, minScore, null);
    }

    public List<org.springframework.ai.document.Document> executeHybridSearchAndExpansion(
            String query,
            RAGQueryPayload.UserPermissionContext permissions,
            String userId,
            int maxResults,
            double minScore,
            String pageType) {

        log.info("[RAGService] executeHybridSearchAndExpansion for query='{}', userId={}, workspaceId={}", 
                query, userId, permissions != null ? permissions.getWorkspaceId() : "null");
        if (permissions != null) {
            log.info("[RAGService] User permissions: roles={}, userDepartments={}", 
                    permissions.getRoles(), permissions.getUserDepartments());
        }

        if (isMeetingSharedScope(permissions)) {
            return executeMeetingSharedVectorSearch(query, permissions, userId, maxResults, minScore);
        }

        // 1. Vector Search
        SearchRequest.Builder searchRequestBuiler = SearchRequest.builder()
                .query(query)
                .topK(maxResults)
                .similarityThreshold(minScore);

        boolean[] partialResults = new boolean[]{false};
        org.springframework.ai.vectorstore.filter.Filter.Expression finalExpr = buildFilterExpressionAST(permissions, userId, partialResults);
        if (pageType != null && !pageType.trim().isEmpty()) {
            org.springframework.ai.vectorstore.filter.FilterExpressionBuilder b = new org.springframework.ai.vectorstore.filter.FilterExpressionBuilder();
            finalExpr = new org.springframework.ai.vectorstore.filter.Filter.Expression(
                org.springframework.ai.vectorstore.filter.Filter.ExpressionType.AND,
                finalExpr,
                b.eq("pageType", pageType.trim()).build()
            );
        }
        String filterExpr = formatExpression(finalExpr);
        log.info("[RAGService] Final filter expression: {}", filterExpr);
        if (filterExpr != null && !filterExpr.trim().isEmpty()) {
            searchRequestBuiler.filterExpression(filterExpr);
        }

        List<org.springframework.ai.document.Document> vectorDocs = new ArrayList<>();
        try {
            vectorDocs = vectorStore.similaritySearch(searchRequestBuiler.build());
            log.info("[RAGService] Vector search returned {} documents", vectorDocs.size());
        } catch (Exception e) {
            log.error("Vector search failed", e);
        }

        // 2. Keyword Search
        List<WikiPage> keywordPages = new ArrayList<>();
        try {
            // Resolve permissions for keyword search
            List<String> deptIdsWhereHead = new ArrayList<>();
            List<String> deptIdsWhereMember = new ArrayList<>();
            
            List<RAGQueryPayload.DepartmentRole> userDepts = permissions.getUserDepartments();
            if (userDepts != null) {
                for (RAGQueryPayload.DepartmentRole dept : userDepts) {
                    String deptId = dept.getDepartmentId();
                    String role = dept.getRole();
                    if (deptId != null && !deptId.trim().isEmpty()) {
                        if (PermissionUtils.isHeadOrDeputy(role)) {
                            deptIdsWhereHead.add(deptId);
                            deptIdsWhereMember.add(deptId);
                        } else {
                            deptIdsWhereMember.add(deptId);
                        }
                    }
                }
            }
            boolean hasHeadRole = !deptIdsWhereHead.isEmpty();

            if (deptIdsWhereHead.isEmpty()) deptIdsWhereHead.add("DUMMY_DEPT_ID");
            if (deptIdsWhereMember.isEmpty()) deptIdsWhereMember.add("DUMMY_DEPT_ID");

            List<String> roles = permissions.getRoles();
            Integer roleLevel = permissions.getRoleLevel();
            boolean isAdmin = false;
            if (roles != null) {
                if (roles.contains("SUPER_ADMIN") || roles.contains("ADMIN") || roles.contains("ORG_ADMIN")) {
                    isAdmin = true;
                }
            }
            if (roleLevel != null && roleLevel <= 1) {
                isAdmin = true;
            }

            String resolvedWorkspaceId = permissions.getWorkspaceId();
            if (resolvedWorkspaceId == null || resolvedWorkspaceId.trim().isEmpty() 
                    || "all".equalsIgnoreCase(resolvedWorkspaceId.trim())
                    || "GLOBAL".equalsIgnoreCase(resolvedWorkspaceId.trim())
                    || "ALL".equalsIgnoreCase(resolvedWorkspaceId.trim())) {
                resolvedWorkspaceId = "ALL";
            }

            String workspaceDeptId = null;
            if (resolvedWorkspaceId != null && !"ALL".equals(resolvedWorkspaceId) && !"default-workspace".equals(resolvedWorkspaceId)) {
                try {
                    Map<String, Object> workspaceInfo = workspaceServiceClient.getWorkspace(resolvedWorkspaceId, userId);
                    if (workspaceInfo != null && workspaceInfo.containsKey("departmentId")) {
                        workspaceDeptId = (String) workspaceInfo.get("departmentId");
                    }
                } catch (Exception e) {
                    log.warn("[RAGService] Could not resolve department for workspace: {}", resolvedWorkspaceId, e);
                }
            }

            keywordPages = wikiPageRepository.searchAccessiblePagesByKeyword(
                resolvedWorkspaceId, workspaceDeptId, isAdmin, hasHeadRole, deptIdsWhereHead, deptIdsWhereMember, query
            );
            if (pageType != null && !pageType.trim().isEmpty()) {
                final String pt = pageType.trim();
                keywordPages = keywordPages.stream()
                        .filter(p -> p.getPageType() != null && pt.equalsIgnoreCase(p.getPageType().getValue()))
                        .collect(Collectors.toList());
            }
        } catch (Exception e) {
            log.error("Keyword search failed", e);
        }

        // 3. RRF Blending with Score Preservation
        Map<String, Double> rrfScores = new HashMap<>();
        Map<String, org.springframework.ai.document.Document> docMap = new HashMap<>();
        Map<String, Double> vectorScores = new HashMap<>();
        Map<String, Double> keywordScores = new HashMap<>();
        Map<String, String> matchTypes = new HashMap<>();

        // Process Vector results
        for (int i = 0; i < vectorDocs.size(); i++) {
            org.springframework.ai.document.Document doc = vectorDocs.get(i);
            String id;
            if (doc.getMetadata().containsKey("wikiPageId")) {
                id = "wiki-" + doc.getMetadata().get("wikiPageId").toString();
            } else if (doc.getMetadata().containsKey("documentId") && doc.getMetadata().containsKey("chunkIndex")) {
                id = "chunk-" + doc.getMetadata().get("documentId").toString() + "-" + doc.getMetadata().get("chunkIndex").toString();
            } else {
                id = "doc-" + doc.getId();
            }

            double score = 1.0 / (60.0 + (i + 1));
            rrfScores.put(id, rrfScores.getOrDefault(id, 0.0) + score);
            docMap.put(id, doc);
            double vScore = doc.getScore() != null ? doc.getScore() : 0.0;
            vectorScores.put(id, vScore);
            matchTypes.put(id, doc.getMetadata().containsKey("wikiPageId") ? "WIKI" : "VECTOR");
        }

        // Process chunk-level keyword search results (tsvector on embeddings table)
        try {
            String kwWorkspaceId = permissions != null ? ScopeNormalizer.normalizeWorkspace(permissions.getWorkspaceId()) : "default-workspace";
            List<com.security.security.entity.Embedding> chunkKeywordResults = keywordSearchService.search(query, kwWorkspaceId, maxResults);
            for (int i = 0; i < chunkKeywordResults.size(); i++) {
                com.security.security.entity.Embedding emb = chunkKeywordResults.get(i);
                String id = "chunk-" + emb.getDocumentId() + "-" + emb.getChunkIndex();
                double score = 0.5 / (60.0 + (i + 1));
                rrfScores.put(id, rrfScores.getOrDefault(id, 0.0) + score);
                keywordScores.put(id, 1.0 / (i + 1.0));

                if (docMap.containsKey(id)) {
                    matchTypes.put(id, "HYBRID");
                } else {
                    matchTypes.put(id, "KEYWORD");
                    Map<String, Object> meta = new HashMap<>();
                    meta.put("documentId", emb.getDocumentId().toString());
                    meta.put("chunkIndex", String.valueOf(emb.getChunkIndex()));
                    meta.put("chunkTitle", emb.getChunkTitle());
                    meta.put("workspaceId", emb.getWorkspaceId());
                    if (emb.getContextHeader() != null) {
                        meta.put("contextHeader", emb.getContextHeader());
                    }
                    if (emb.getChunkType() != null) {
                        meta.put("chunkType", emb.getChunkType().name());
                    }
                    if (emb.getParentId() != null) {
                        meta.put("parentId", emb.getParentId().toString());
                    }
                    docMap.put(id, new org.springframework.ai.document.Document(emb.getChunkText(), meta));
                }
            }
            log.info("[RAGService] Chunk keyword search returned {} results", chunkKeywordResults.size());
        } catch (Exception e) {
            log.warn("[RAGService] Chunk keyword search failed: {}", e.getMessage());
        }

        // Process WikiPage keyword results
        for (int i = 0; i < keywordPages.size(); i++) {
            WikiPage page = keywordPages.get(i);
            String id = "wiki-" + page.getId();

            double score = 1.0 / (60.0 + (i + 1));
            rrfScores.put(id, rrfScores.getOrDefault(id, 0.0) + score);
            keywordScores.put(id, 1.0 / (i + 1.0));

            if (docMap.containsKey(id)) {
                matchTypes.put(id, "HYBRID");
            } else {
                matchTypes.put(id, "WIKI");
                Map<String, Object> meta = new HashMap<>();
                meta.put("wikiPageId", page.getId().toString());
                meta.put("workspaceId", ScopeNormalizer.normalizeWorkspace(page.getWorkspaceId()));
                meta.put("departmentId", ScopeNormalizer.normalizeDepartment(page.getDepartmentId()));
                meta.put("allowedRoles", page.getAllowedRoles() != null ? page.getAllowedRoles() : "ALL");
                meta.put("classification", page.getSecurityClassification() != null ? page.getSecurityClassification() : "INTERNAL");
                meta.put("securityClassification", page.getSecurityClassification() != null ? page.getSecurityClassification() : "INTERNAL");
                meta.put("type", "wiki");
                meta.put("slug", page.getSlug() != null ? page.getSlug() : "");
                meta.put("fileName", page.getTitle());

                org.springframework.ai.document.Document doc = new org.springframework.ai.document.Document(
                    "Tiêu đề: " + page.getTitle() + "\n\n" + page.getContent(),
                    meta
                );
                docMap.put(id, doc);
            }
        }

        // Normalize RRF scores and preserve effectiveScore on Document objects
        double maxPossibleRrf = 1.5 / 61.0;
        for (Map.Entry<String, org.springframework.ai.document.Document> entry : docMap.entrySet()) {
            String id = entry.getKey();
            org.springframework.ai.document.Document doc = entry.getValue();
            double rrf = rrfScores.getOrDefault(id, 0.0);
            double normalizedRrf = Math.min(1.0, rrf / maxPossibleRrf);
            double vScore = vectorScores.getOrDefault(id, 0.0);
            double effectiveScore = Math.max(vScore, normalizedRrf);

            Map<String, Object> meta = new HashMap<>(doc.getMetadata());
            meta.put("rrfScore", rrf);
            meta.put("vectorScore", vScore);
            meta.put("keywordScore", keywordScores.getOrDefault(id, 0.0));
            meta.put("matchType", matchTypes.getOrDefault(id, "KEYWORD"));
            meta.put("effectiveScore", effectiveScore);

            org.springframework.ai.document.Document scoredDoc = org.springframework.ai.document.Document.builder()
                    .id(doc.getId())
                    .text(doc.getText())
                    .metadata(meta)
                    .score(effectiveScore)
                    .build();
            entry.setValue(scoredDoc);
        }

        // Sort by RRF score
        List<String> sortedIds = rrfScores.entrySet().stream()
            .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
            .map(Map.Entry::getKey)
            .collect(Collectors.toList());

        List<org.springframework.ai.document.Document> blendedDocs = new ArrayList<>();
        for (int i = 0; i < Math.min(maxResults, sortedIds.size()); i++) {
            String id = sortedIds.get(i);
            blendedDocs.add(docMap.get(id));
        }

        // Zero-LLM Heuristic Query Expansion if results are scarce (< max(2, maxResults / 2))
        int minExpected = Math.max(2, maxResults / 2);
        if (blendedDocs.size() < minExpected) {
            List<String> subQueries = expandQueryHeuristically(query);
            if (!subQueries.isEmpty()) {
                log.info("[RAGService] Heuristic query expansion triggered for query='{}'. Sub-queries: {}", query, subQueries);
                String kwWorkspaceId = permissions != null ? ScopeNormalizer.normalizeWorkspace(permissions.getWorkspaceId()) : "default-workspace";
                for (String subQuery : subQueries) {
                    try {
                        if (keywordSearchService != null) {
                            List<com.security.security.entity.Embedding> extraChunks = keywordSearchService.search(subQuery, kwWorkspaceId, maxResults);
                            for (int i = 0; i < extraChunks.size(); i++) {
                                com.security.security.entity.Embedding emb = extraChunks.get(i);
                                String id = "chunk-" + emb.getDocumentId() + "-" + emb.getChunkIndex();
                                if (!docMap.containsKey(id)) {
                                    double score = (0.5 * 0.8) / (60.0 + (i + 1));
                                    rrfScores.put(id, score);
                                    Map<String, Object> meta = new HashMap<>();
                                    meta.put("documentId", emb.getDocumentId().toString());
                                    meta.put("chunkIndex", String.valueOf(emb.getChunkIndex()));
                                    meta.put("chunkTitle", emb.getChunkTitle());
                                    meta.put("workspaceId", emb.getWorkspaceId());
                                    if (emb.getContextHeader() != null) meta.put("contextHeader", emb.getContextHeader());
                                    if (emb.getChunkType() != null) meta.put("chunkType", emb.getChunkType().name());
                                    if (emb.getParentId() != null) meta.put("parentId", emb.getParentId().toString());
                                    meta.put("effectiveScore", score);
                                    meta.put("matchType", "KEYWORD_EXPANDED");
                                    docMap.put(id, new org.springframework.ai.document.Document(emb.getChunkText(), meta));
                                }
                            }
                        }
                    } catch (Exception e) {
                        log.warn("[RAGService] Heuristic expansion chunk search failed for subQuery='{}': {}", subQuery, e.getMessage());
                    }
                }
                sortedIds = rrfScores.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toList());
                blendedDocs.clear();
                for (int i = 0; i < Math.min(maxResults, sortedIds.size()); i++) {
                    String id = sortedIds.get(i);
                    if (docMap.containsKey(id)) {
                        blendedDocs.add(docMap.get(id));
                    }
                }
            }
        }

        // Parent-Child Context Expansion
        List<org.springframework.ai.document.Document> expandedParentChildDocs = expandParentChildContext(blendedDocs);

        // Merge adjacent sibling chunks (if consecutive chunkIndex from same doc and no parentId)
        List<org.springframework.ai.document.Document> mergedDocs = mergeAdjacentSiblingChunks(expandedParentChildDocs);

        // 4. Graph Context Expansion
        List<org.springframework.ai.document.Document> graphExpandedDocs = expandContextWithWikiGraph(mergedDocs, permissions, userId);

        // 6. LLM Reranking — score and select top-N most relevant documents
        return rerankService.rerank(query, graphExpandedDocs);
    }

    /**
     * Meeting answers are broadcast to all call participants. Keep this search to
     * explicitly public workspace embeddings and do not merge unrestricted keyword
     * or graph results, which have user-specific access paths today.
     */
    private List<org.springframework.ai.document.Document> executeMeetingSharedVectorSearch(
            String query,
            RAGQueryPayload.UserPermissionContext permissions,
            String userId,
            int maxResults,
            double minScore
    ) {
        org.springframework.ai.vectorstore.filter.Filter.Expression filter =
                buildFilterExpressionAST(permissions, userId, new boolean[]{false});
        SearchRequest request = SearchRequest.builder()
                .query(query)
                .topK(maxResults)
                .similarityThreshold(minScore)
                .filterExpression(formatExpression(filter))
                .build();
        try {
            return vectorStore.similaritySearch(request);
        } catch (Exception e) {
            log.error("Meeting shared vector search failed", e);
            return Collections.emptyList();
        }
    }

    private boolean isMeetingSharedScope(RAGQueryPayload.UserPermissionContext context) {
        return context != null && MEETING_SHARED_RAG_SCOPE.equals(context.getRagScope());
    }

    private org.springframework.ai.vectorstore.filter.Filter.Expression buildMeetingSharedFilter(
            org.springframework.ai.vectorstore.filter.FilterExpressionBuilder b,
            String workspaceId
    ) {
        if ("ALL".equals(workspaceId) || "GLOBAL".equals(workspaceId)) {
            return b.eq("collectionId", "none").build();
        }

        org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op workspaceAndDepartment = b.and(
                b.eq("workspaceId", workspaceId),
                b.or(b.eq("departmentId", "ALL"), b.eq("departmentId", "GLOBAL"))
        );
        org.springframework.ai.vectorstore.filter.FilterExpressionBuilder.Op publicClassification = b.or(
                b.eq("classification", "PUBLIC"),
                b.eq("securityClassification", "PUBLIC")
        );
        return b.and(
                b.and(workspaceAndDepartment, publicClassification),
                b.eq("allowedRoles", "ALL")
        ).build();
    }

    private List<org.springframework.ai.document.Document> expandParentChildContext(List<org.springframework.ai.document.Document> docs) {
        List<org.springframework.ai.document.Document> expanded = new ArrayList<>();
        Map<Long, org.springframework.ai.document.Document> parentDocsById = new LinkedHashMap<>();
        Map<Long, Double> parentMaxScoreById = new HashMap<>();

        for (org.springframework.ai.document.Document doc : docs) {
            Map<String, Object> meta = doc.getMetadata();
            if (meta != null && meta.containsKey("parentId")) {
                try {
                    Long parentId = Long.parseLong(meta.get("parentId").toString());
                    double childScore = extractEffectiveScore(doc);

                    if (parentDocsById.containsKey(parentId)) {
                        // Already expanded: deduplicate by parentId and update max score
                        double currentMax = parentMaxScoreById.getOrDefault(parentId, 0.0);
                        if (childScore > currentMax) {
                            parentMaxScoreById.put(parentId, childScore);
                            org.springframework.ai.document.Document existing = parentDocsById.get(parentId);
                            Map<String, Object> updatedMeta = new HashMap<>(existing.getMetadata());
                            updatedMeta.put("effectiveScore", childScore);
                            org.springframework.ai.document.Document updated = org.springframework.ai.document.Document.builder()
                                    .id(existing.getId())
                                    .text(existing.getText())
                                    .metadata(updatedMeta)
                                    .score(childScore)
                                    .build();
                            parentDocsById.put(parentId, updated);
                        }
                        continue;
                    }

                    Optional<com.security.security.entity.Embedding> parentOpt = embeddingRepository.findById(parentId);
                    if (parentOpt.isPresent()) {
                        String parentText = parentOpt.get().getChunkText();
                        // Copy metadata but use the parent's full text and update chunkType
                        Map<String, Object> newMeta = new HashMap<>(meta);
                        newMeta.put("chunkType", ChunkType.PARENT_TEXT.name());
                        newMeta.put("expandedFromChild", true);
                        newMeta.put("effectiveScore", childScore);
                        if (parentOpt.get().getChunkTitle() != null) {
                            newMeta.put("chunkTitle", parentOpt.get().getChunkTitle());
                        }

                        org.springframework.ai.document.Document parentDoc = org.springframework.ai.document.Document.builder()
                                .id(doc.getId())
                                .text(parentText)
                                .metadata(newMeta)
                                .score(childScore)
                                .build();

                        parentDocsById.put(parentId, parentDoc);
                        parentMaxScoreById.put(parentId, childScore);
                        expanded.add(parentDoc);
                        log.info("[RAGService] Expanded child chunk to parent chunk (id={}) text size={}, score={}",
                                parentId, parentText.length(), childScore);
                        continue;
                    }
                } catch (Exception e) {
                    log.warn("[RAGService] Failed to expand parent-child context for parentId={}: {}", meta.get("parentId"), e.getMessage());
                }
            }
            expanded.add(doc);
        }

        List<org.springframework.ai.document.Document> finalized = new ArrayList<>(expanded.size());
        for (org.springframework.ai.document.Document d : expanded) {
            Map<String, Object> m = d.getMetadata();
            if (m != null && m.containsKey("parentId") && Boolean.TRUE.equals(m.get("expandedFromChild"))) {
                try {
                    Long pid = Long.parseLong(m.get("parentId").toString());
                    finalized.add(parentDocsById.getOrDefault(pid, d));
                    continue;
                } catch (Exception ignored) {}
            }
            finalized.add(d);
        }
        return finalized;
    }

    private List<org.springframework.ai.document.Document> mergeAdjacentSiblingChunks(List<org.springframework.ai.document.Document> docs) {
        if (docs == null || docs.size() <= 1) return docs != null ? docs : List.of();

        List<org.springframework.ai.document.Document> result = new ArrayList<>();
        int i = 0;
        while (i < docs.size()) {
            org.springframework.ai.document.Document current = docs.get(i);
            Map<String, Object> currentMeta = current.getMetadata();

            boolean hasParent = currentMeta != null && (currentMeta.containsKey("parentId") || Boolean.TRUE.equals(currentMeta.get("expandedFromChild")));
            String docId = currentMeta != null && currentMeta.get("documentId") != null ? currentMeta.get("documentId").toString() : null;
            Integer chunkIdx = parseInteger(currentMeta != null ? currentMeta.get("chunkIndex") : null);

            if (!hasParent && docId != null && chunkIdx != null && (i + 1 < docs.size())) {
                org.springframework.ai.document.Document next = docs.get(i + 1);
                Map<String, Object> nextMeta = next.getMetadata();
                boolean nextHasParent = nextMeta != null && (nextMeta.containsKey("parentId") || Boolean.TRUE.equals(nextMeta.get("expandedFromChild")));
                String nextDocId = nextMeta != null && nextMeta.get("documentId") != null ? nextMeta.get("documentId").toString() : null;
                Integer nextChunkIdx = parseInteger(nextMeta != null ? nextMeta.get("chunkIndex") : null);

                if (!nextHasParent && docId.equals(nextDocId) && nextChunkIdx != null && (nextChunkIdx == chunkIdx + 1)) {
                    double score1 = extractEffectiveScore(current);
                    double score2 = extractEffectiveScore(next);
                    double maxScore = Math.max(score1, score2);

                    String mergedText = current.getText() + "\n\n" + next.getText();
                    Map<String, Object> mergedMeta = new HashMap<>(currentMeta);
                    mergedMeta.put("chunkIndex", chunkIdx + "-" + nextChunkIdx);
                    mergedMeta.put("effectiveScore", maxScore);
                    mergedMeta.put("mergedAdjacent", true);

                    org.springframework.ai.document.Document mergedDoc = org.springframework.ai.document.Document.builder()
                            .id(current.getId())
                            .text(mergedText)
                            .metadata(mergedMeta)
                            .score(maxScore)
                            .build();

                    result.add(mergedDoc);
                    log.info("[RAGService] Merged adjacent sibling chunks {} and {} for documentId={}", chunkIdx, nextChunkIdx, docId);
                    i += 2;
                    continue;
                }
            }

            result.add(current);
            i++;
        }
        return result;
    }

    private Integer parseInteger(Object val) {
        if (val == null) return null;
        try {
            return Integer.parseInt(val.toString());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Zero-LLM heuristic query expansion extracting quoted phrases and conjunction-split keywords.
     */
    public List<String> expandQueryHeuristically(String query) {
        if (query == null || query.isBlank()) return Collections.emptyList();
        List<String> subQueries = new ArrayList<>();

        // 1. Extract quoted terms
        java.util.regex.Matcher quoteMatcher = java.util.regex.Pattern.compile("\"([^\"]+)\"").matcher(query);
        while (quoteMatcher.find()) {
            String quoted = quoteMatcher.group(1).trim();
            if (quoted.length() >= 3 && !subQueries.contains(quoted)) {
                subQueries.add(quoted);
            }
        }

        // 2. Remove filler and question phrases
        String cleaned = query.replaceAll("(?Ui)\\b(làm\\s+thế\\s+nào|làm\\s+sao|như\\s+thế\\s+nào|là\\s+gì|là\\s+sao|tại\\s+sao|vì\\s+sao|cho\\s+tôi\\s+hỏi|cho\\s+mình\\s+hỏi|hướng\\s+dẫn|cách\\s+thức|how\\s+to|what\\s+is|why|explain)\\b", " ");
        cleaned = cleaned.replaceAll("[\"'\u201c\u201d?.,!]", " ");

        // 3. Split by conjunctions
        String[] parts = cleaned.split("(?Ui)\\s+(và|hoặc|hay|cùng\\s+với|and|or)\\s+|[,;]+");
        for (String part : parts) {
            String trimmed = part.trim().replaceAll("\\s+", " ");
            if (trimmed.length() >= 3 && !subQueries.contains(trimmed) && !trimmed.equalsIgnoreCase(query.trim())) {
                subQueries.add(trimmed);
            }
            if (subQueries.size() >= 3) break;
        }

        return subQueries.stream().limit(3).collect(Collectors.toList());
    }
}
