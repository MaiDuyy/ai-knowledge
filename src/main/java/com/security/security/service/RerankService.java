package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Reranks a list of Spring AI Documents by relevance to a query using LLM scoring,
 * CompositeScore weighting, WikiBoost, 2-step threshold degradation, and Greedy MMR diversity selection.
 * Pattern derived from WeKnora's internal/reranking.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class RerankService {

    private final ChatModel chatModel;
    private final ObjectMapper objectMapper;

    @Value("${rag.rerank.enabled:true}")
    private boolean rerankEnabled;

    @Value("${rag.rerank.top-n:5}")
    private int rerankTopN;

    @Value("${rag.rerank.threshold:0.25}")
    private double rerankThreshold;

    @Value("${rag.rerank.wiki-boost:1.3}")
    private double wikiBoost;

    @Value("${rag.rerank.mmr-lambda:0.7}")
    private double mmrLambda;

    private static final Pattern CONTEXT_PREFIX_PATTERN = Pattern.compile("^\\[Context: Workspace:[^\\]]+\\]\\s*");
    private static final Pattern IMAGE_MD_PATTERN = Pattern.compile("!\\[([^\\]]*)\\]\\(image://[^)]+\\)");

    public List<Document> rerank(String query, List<Document> candidates) {
        if (!rerankEnabled || candidates == null || candidates.isEmpty()) {
            return candidates != null ? candidates : List.of();
        }
        if (candidates.size() <= 1) {
            return candidates;
        }

        log.info("[RerankService] Reranking {} candidates for query='{}'", candidates.size(), query);

        try {
            // 1. Build prompt with cleaned passages (up to 1500 chars)
            StringBuilder prompt = new StringBuilder();
            prompt.append("You are a relevance scorer. Given a search query and passages, ")
                  .append("score each passage's relevance to the query from 0-10.\n\n")
                  .append("Query: ").append(query).append("\n\n")
                  .append("Passages:\n");

            for (int i = 0; i < candidates.size(); i++) {
                String cleaned = cleanPassageForRerank(candidates.get(i));
                prompt.append(i).append(". ").append(cleaned).append("\n\n");
            }

            prompt.append("Return ONLY a JSON array of integer scores in order, ")
                  .append("e.g.: [8, 3, 9, 5, 7]. One score per passage. No explanation.");

            String responseText = chatModel.call(prompt.toString());

            if (responseText == null || responseText.isBlank()) {
                log.warn("[RerankService] Empty response from LLM, falling back to original order");
                return candidates.stream().limit(rerankTopN).toList();
            }

            responseText = responseText.replaceAll("(?s)```[a-z]*", "").replaceAll("```", "").trim();
            int[] scores = objectMapper.readValue(responseText, int[].class);

            // 2. Compute CompositeScore & WikiBoost for each candidate
            List<ScoredCandidate> scoredList = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                Document doc = candidates.get(i);
                double llmRaw = (i < scores.length) ? scores[i] : 5.0;
                double composite = calculateCompositeScore(doc, llmRaw);
                scoredList.add(new ScoredCandidate(doc, composite, tokenize(doc.getText())));
            }

            // 3. Threshold Filtering with 2-Step Degradation
            final double initialThreshold = rerankThreshold;
            List<ScoredCandidate> passed = scoredList.stream()
                    .filter(sc -> sc.compositeScore >= initialThreshold)
                    .collect(Collectors.toList());

            if (passed.isEmpty()) {
                // Step 1 degradation: relax threshold by 30%
                final double relaxedThreshold = Math.max(rerankThreshold * 0.7, 0.15);
                passed = scoredList.stream()
                        .filter(sc -> sc.compositeScore >= relaxedThreshold)
                        .collect(Collectors.toList());
            }

            if (passed.isEmpty()) {
                // Step 2 fallback: keep single top candidate
                scoredList.stream()
                        .max(Comparator.comparingDouble(a -> a.compositeScore))
                        .ifPresent(passed::add);
            }

            // 4. Greedy MMR Diversity Selection
            return selectMMR(passed, rerankTopN, mmrLambda);

        } catch (Exception e) {
            log.warn("[RerankService] Reranking failed, returning original order: {}", e.getMessage());
            return candidates.stream().limit(rerankTopN).toList();
        }
    }

    public String cleanPassageForRerank(Document doc) {
        if (doc == null || doc.getText() == null) return "";
        String text = doc.getText();

        // Remove [Context: Workspace: ... | Dept: ... | Path: ...] prefix
        text = CONTEXT_PREFIX_PATTERN.matcher(text).replaceFirst("");

        // Replace ![caption](image://<uuid>) with [Ảnh: caption]
        text = IMAGE_MD_PATTERN.matcher(text).replaceAll(m -> {
            String cap = m.group(1);
            return (cap != null && !cap.isBlank()) ? "[Ảnh: " + cap.trim() + "]" : "[Ảnh]";
        });

        // Prepend title if present
        Map<String, Object> meta = doc.getMetadata();
        String title = null;
        if (meta != null) {
            if (meta.containsKey("chunkTitle") && meta.get("chunkTitle") != null) {
                title = meta.get("chunkTitle").toString().trim();
            } else if (meta.containsKey("fileName") && meta.get("fileName") != null) {
                title = meta.get("fileName").toString().trim();
            }
        }

        String prefix = (title != null && !title.isBlank()) ? "[" + title + "] " : "";
        String full = prefix + text.strip();

        // Retain up to 1500 chars of actual content
        if (full.length() > 1500) {
            return full.substring(0, 1500) + "...";
        }
        return full;
    }

    public double calculateCompositeScore(Document doc, double llmScore) {
        double normalizedLlm = Math.max(0.0, Math.min(10.0, llmScore)) / 10.0;
        double baseScore = extractEffectiveScore(doc);

        Map<String, Object> meta = doc.getMetadata();
        double sourceWeight = 1.0;
        if (meta != null) {
            String type = String.valueOf(meta.getOrDefault("type", ""));
            String matchType = String.valueOf(meta.getOrDefault("matchType", ""));
            if ("wiki-graph-extension".equals(type) || "wiki-graph-extension".equals(matchType)) {
                sourceWeight = 0.85;
            }
        }

        double composite = 0.6 * normalizedLlm + 0.3 * baseScore + 0.1 * sourceWeight;

        // Apply WikiBoost (x1.3)
        if (meta != null) {
            boolean isWiki = "wiki".equalsIgnoreCase(String.valueOf(meta.get("type")))
                    || meta.containsKey("wikiPageId")
                    || meta.containsKey("wikiSlug");
            if (isWiki) {
                composite *= wikiBoost;
            }
        }

        return Math.min(1.0, Math.max(0.0, composite));
    }

    public List<Document> selectMMR(List<ScoredCandidate> candidates, int topN, double lambda) {
        if (candidates == null || candidates.isEmpty() || topN <= 0) return List.of();

        List<ScoredCandidate> remaining = new ArrayList<>(candidates);
        List<ScoredCandidate> selected = new ArrayList<>();

        while (selected.size() < topN && !remaining.isEmpty()) {
            ScoredCandidate bestCandidate = null;
            double bestMmrScore = -Double.MAX_VALUE;
            int bestIdx = -1;

            for (int i = 0; i < remaining.size(); i++) {
                ScoredCandidate cand = remaining.get(i);
                double maxSim = 0.0;
                for (ScoredCandidate sel : selected) {
                    double sim = jaccardSimilarity(cand.tokens, sel.tokens);
                    if (sim > maxSim) maxSim = sim;
                }

                double mmrScore = lambda * cand.compositeScore - (1.0 - lambda) * maxSim;
                if (mmrScore > bestMmrScore) {
                    bestMmrScore = mmrScore;
                    bestCandidate = cand;
                    bestIdx = i;
                }
            }

            if (bestIdx >= 0) {
                remaining.remove(bestIdx);
                selected.add(bestCandidate);
            } else {
                break;
            }
        }

        // Return finalized Documents with compositeScore set
        List<Document> result = new ArrayList<>();
        for (ScoredCandidate sc : selected) {
            Document orig = sc.doc;
            Map<String, Object> meta = new HashMap<>(orig.getMetadata());
            meta.put("effectiveScore", sc.compositeScore);
            meta.put("rerankCompositeScore", sc.compositeScore);

            Document finalized = Document.builder()
                    .id(orig.getId())
                    .text(orig.getText())
                    .metadata(meta)
                    .score(sc.compositeScore)
                    .build();
            result.add(finalized);
        }
        return result;
    }

    private double extractEffectiveScore(Document doc) {
        if (doc == null) return 0.0;
        if (doc.getMetadata() != null && doc.getMetadata().containsKey("effectiveScore")) {
            Object s = doc.getMetadata().get("effectiveScore");
            if (s instanceof Number n) return n.doubleValue();
            try { return Double.parseDouble(s.toString()); } catch (Exception ignored) {}
        }
        return doc.getScore() != null ? doc.getScore() : 0.0;
    }

    private Set<String> tokenize(String text) {
        if (text == null || text.isBlank()) return Set.of();
        String[] words = text.toLowerCase().split("[^a-zA-Z0-9_\\u00C0-\\u1EF9]+");
        Set<String> set = new HashSet<>();
        for (String w : words) {
            if (w.length() >= 2) set.add(w);
        }
        return set;
    }

    private double jaccardSimilarity(Set<String> set1, Set<String> set2) {
        if (set1 == null || set2 == null || set1.isEmpty() || set2.isEmpty()) return 0.0;
        int intersection = 0;
        for (String s : set1) {
            if (set2.contains(s)) intersection++;
        }
        int union = set1.size() + set2.size() - intersection;
        return union > 0 ? (double) intersection / union : 0.0;
    }

    public static class ScoredCandidate {
        final Document doc;
        final double compositeScore;
        final Set<String> tokens;

        ScoredCandidate(Document doc, double compositeScore, Set<String> tokens) {
            this.doc = doc;
            this.compositeScore = compositeScore;
            this.tokens = tokens;
        }
    }
}
