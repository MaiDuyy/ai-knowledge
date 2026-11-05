package com.security.security.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.dto.RAGResponseDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
public class ModelContextHandleCodec {

    private static final Pattern IMAGE_UUID_PATTERN =
            Pattern.compile("image://([a-fA-F0-9\\-]{36})");

    private static final Pattern WKIMG_PATTERN =
            Pattern.compile("(?i)wkimg[:/_]([0-9]{4})");

    private static final Pattern FAKE_IMAGE_TAG_PATTERN =
            Pattern.compile("!\\[([^\\]]*)\\]\\((?i)wkimg[:/_][^\\)]+\\)");

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    public static class CodecSession {
        private final List<Document> originalDocs;
        private final Map<String, Document> handleToDoc = new LinkedHashMap<>();
        private final Map<String, String> docToHandle = new HashMap<>();
        private final Map<String, String> wkimgToUuid = new HashMap<>();
        private final Map<String, String> uuidToWkimg = new HashMap<>();
        private int imageCounter = 0;

        public CodecSession(List<Document> docs) {
            this.originalDocs = docs != null ? docs : Collections.emptyList();
            int chunkIdx = 0;
            int wikiIdx = 0;

            for (Document doc : this.originalDocs) {
                Map<String, Object> meta = doc.getMetadata();
                boolean isWiki = meta != null && ("wiki".equals(meta.get("type")) || meta.containsKey("wikiPageId"));
                String handle = isWiki ? ("wiki://" + (++wikiIdx)) : ("chunk://" + (++chunkIdx));
                handleToDoc.put(handle, doc);
                if (doc.getId() != null) {
                    docToHandle.put(doc.getId(), handle);
                }

                // Register image://<uuid> found in text
                if (doc.getText() != null) {
                    Matcher m = IMAGE_UUID_PATTERN.matcher(doc.getText());
                    while (m.find()) {
                        String uuid = m.group(1);
                        if (!uuidToWkimg.containsKey(uuid)) {
                            String shortHandle = String.format("wkimg:%04d", ++imageCounter);
                            uuidToWkimg.put(uuid, shortHandle);
                            wkimgToUuid.put(shortHandle.toLowerCase(), uuid);
                        }
                    }
                }
            }
        }

        public String encodeContext() {
            StringBuilder sb = new StringBuilder();
            List<Map.Entry<String, Document>> direct = new ArrayList<>();
            List<Map.Entry<String, Document>> related = new ArrayList<>();

            for (Map.Entry<String, Document> entry : handleToDoc.entrySet()) {
                Document doc = entry.getValue();
                Map<String, Object> meta = doc.getMetadata();
                if (meta != null && "wiki-graph-extension".equals(meta.get("type"))) {
                    related.add(entry);
                } else {
                    direct.add(entry);
                }
            }

            sb.append("[Direct Search Results]\n");
            for (Map.Entry<String, Document> entry : direct) {
                String handle = entry.getKey();
                Document doc = entry.getValue();
                Map<String, Object> meta = doc.getMetadata();
                String fileName = getString(meta, "fileName", "Tài liệu");
                String keywords = getString(meta, "excerpt_terms", "");
                String chunkTitle = getString(meta, "chunkTitle", "");
                String topic = !keywords.isBlank() ? keywords : !chunkTitle.isBlank() ? chunkTitle : fileName;

                String maskedText = maskImages(doc.getText());
                sb.append(String.format("[%s — %s > %s]\n%s\n\n", handle, fileName, topic, maskedText));
            }

            if (!related.isEmpty()) {
                sb.append("[Related Wiki Pages]\n");
                for (Map.Entry<String, Document> entry : related) {
                    String handle = entry.getKey();
                    Document doc = entry.getValue();
                    Map<String, Object> meta = doc.getMetadata();
                    String title = getString(meta, "fileName", "Wiki");
                    String maskedText = maskImages(doc.getText());
                    sb.append(String.format("- [%s — %s]: %s\n", handle, title, maskedText));
                }
                sb.append("\n");
            }

            return sb.toString();
        }

        public String maskImages(String text) {
            if (text == null) return "";
            Matcher m = IMAGE_UUID_PATTERN.matcher(text);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String uuid = m.group(1);
                String shortHandle = uuidToWkimg.get(uuid);
                m.appendReplacement(sb, shortHandle != null ? shortHandle : m.group(0));
            }
            m.appendTail(sb);
            return sb.toString();
        }

        public String unmaskText(String text) {
            if (text == null || text.isBlank()) return text;

            // 1. Replace recognized wkimg:NNNN (and variants WKIMG_0001, wkimg/0001) with image://<uuid>
            Matcher m = WKIMG_PATTERN.matcher(text);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String key = "wkimg:" + m.group(1).toLowerCase();
                String uuid = wkimgToUuid.get(key);
                if (uuid != null) {
                    m.appendReplacement(sb, "image://" + uuid);
                } else {
                    // Unknown/fake wkimg handle: preserve placeholder for tag stripping
                    m.appendReplacement(sb, m.group(0));
                }
            }
            m.appendTail(sb);

            String result = sb.toString();
            // 2. Strip fake/unregistered image tags like ![fake](wkimg:9999)
            result = FAKE_IMAGE_TAG_PATTERN.matcher(result).replaceAll("");
            return result;
        }

        public List<RAGResponseDTO.SourceDTO> resolveVerifiedSources(String rawAnswer, List<Document> fallbackDocs) {
            Set<String> citedHandles = new LinkedHashSet<>();

            // Try parsing "sources" array from JSON answer
            if (rawAnswer != null && rawAnswer.contains("\"sources\"")) {
                try {
                    JsonNode root = OBJECT_MAPPER.readTree(rawAnswer);
                    JsonNode sourcesNode = root.path("sources");
                    if (sourcesNode.isArray()) {
                        for (JsonNode sn : sourcesNode) {
                            String s = sn.asText("").trim();
                            if (handleToDoc.containsKey(s)) {
                                citedHandles.add(s);
                            } else {
                                Matcher hm = Pattern.compile("(?i)(chunk|wiki)://(\\d+)").matcher(s);
                                if (hm.find()) {
                                    String normalizedHandle = hm.group(1).toLowerCase() + "://" + hm.group(2);
                                    if (handleToDoc.containsKey(normalizedHandle)) {
                                        citedHandles.add(normalizedHandle);
                                    }
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // Regex fallback
                }
            }

            // Also scan for inline citation tags e.g. [chunk://1] or [wiki://2] in answer text
            if (rawAnswer != null) {
                Matcher inlineMatcher = Pattern.compile("\\[((?:chunk|wiki)://\\d+)\\]").matcher(rawAnswer);
                while (inlineMatcher.find()) {
                    String handle = inlineMatcher.group(1).toLowerCase();
                    if (handleToDoc.containsKey(handle)) {
                        citedHandles.add(handle);
                    }
                }
            }

            List<RAGResponseDTO.SourceDTO> verifiedSources = new ArrayList<>();
            for (String handle : citedHandles) {
                Document doc = handleToDoc.get(handle);
                if (doc != null) {
                    verifiedSources.add(toSourceDTO(doc, handle));
                }
            }

            // Fallback to high score docs if no handles parsed
            if (verifiedSources.isEmpty() && fallbackDocs != null) {
                for (Document doc : fallbackDocs) {
                    double score = doc.getScore() != null ? doc.getScore() : 0.0;
                    if (score >= 0.40 || verifiedSources.isEmpty()) {
                        verifiedSources.add(toSourceDTO(doc, docToHandle.getOrDefault(doc.getId(), "source")));
                    }
                    if (verifiedSources.size() >= 5) break;
                }
            }

            return verifiedSources;
        }

        private RAGResponseDTO.SourceDTO toSourceDTO(Document doc, String handle) {
            Map<String, Object> meta = doc.getMetadata();
            String fileName = getString(meta, "fileName", "unknown");
            String keywords = getString(meta, "excerpt_terms", "");
            String chunkTitle = getString(meta, "chunkTitle", "");
            String topic = !keywords.isBlank() ? keywords : !chunkTitle.isBlank() ? chunkTitle : fileName;
            String title = fileName + " > " + topic;

            return RAGResponseDTO.SourceDTO.builder()
                    .documentId(getString(meta, "documentId", "unknown"))
                    .documentTitle(title)
                    .chunkId(doc.getId())
                    .content(unmaskText(doc.getText()))
                    .score(doc.getScore() != null ? doc.getScore() : 0.0)
                    .build();
        }

        private String getString(Map<String, Object> meta, String key, String fallback) {
            if (meta == null) return fallback;
            Object v = meta.get(key);
            return (v != null && !v.toString().isBlank()) ? v.toString() : fallback;
        }

        public StreamHoldbackDecoder createHoldbackDecoder() {
            return new StreamHoldbackDecoder(this);
        }
    }

    public static class StreamHoldbackDecoder {
        private final CodecSession session;
        private final StringBuilder buffer = new StringBuilder();

        public StreamHoldbackDecoder(CodecSession session) {
            this.session = session;
        }

        public synchronized String decodeToken(String token) {
            if (token == null || token.isEmpty()) return "";
            buffer.append(token);
            String text = buffer.toString();

            int lastWk = text.toLowerCase().lastIndexOf("wkimg");
            if (lastWk != -1) {
                int closeParen = text.indexOf(')', lastWk);
                if (closeParen == -1 && text.length() - lastWk < 30) {
                    int tagStart = text.lastIndexOf("![", lastWk);
                    int cutIdx = (tagStart != -1) ? tagStart : lastWk;
                    String safePrefix = text.substring(0, cutIdx);
                    buffer.delete(0, cutIdx);
                    return session.unmaskText(safePrefix);
                }
            }

            buffer.setLength(0);
            return session.unmaskText(text);
        }

        public synchronized String flush() {
            if (buffer.length() == 0) return "";
            String remaining = buffer.toString();
            buffer.setLength(0);
            return session.unmaskText(remaining);
        }
    }

    public static CodecSession createSession(List<Document> docs) {
        return new CodecSession(docs);
    }

    /**
     * Specialized lightweight codec for masking/unmasking image://<uuid> handles
     * during MRP Refine phase compilation.
     */
    public static class RefineImageCodec {
        private final Map<String, String> uuidToWkimg = new HashMap<>();
        private final Map<String, String> wkimgToUuid = new HashMap<>();
        private int counter = 0;

        public synchronized String mask(String text) {
            if (text == null || text.isBlank()) return text;
            Matcher m = IMAGE_UUID_PATTERN.matcher(text);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String uuid = m.group(1);
                String handle = uuidToWkimg.computeIfAbsent(uuid, u -> {
                    String h = String.format("wkimg:%04d", ++counter);
                    wkimgToUuid.put(h.toLowerCase(), u);
                    return h;
                });
                m.appendReplacement(sb, handle);
            }
            m.appendTail(sb);
            return sb.toString();
        }

        public synchronized String unmaskAndStripHallucinated(String text) {
            if (text == null || text.isBlank()) return text;
            Matcher m = WKIMG_PATTERN.matcher(text);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String key = "wkimg:" + m.group(1).toLowerCase();
                String uuid = wkimgToUuid.get(key);
                if (uuid != null) {
                    m.appendReplacement(sb, "image://" + uuid);
                } else {
                    // Unknown or hallucinated handle -> keep for fake image tag stripper
                    m.appendReplacement(sb, m.group(0));
                }
            }
            m.appendTail(sb);

            String result = sb.toString();
            return FAKE_IMAGE_TAG_PATTERN.matcher(result).replaceAll("");
        }

        public synchronized boolean hasHandles() {
            return !uuidToWkimg.isEmpty();
        }

        public synchronized Map<String, String> getRegisteredHandles() {
            return Collections.unmodifiableMap(wkimgToUuid);
        }
    }

    public static RefineImageCodec createRefineCodec() {
        return new RefineImageCodec();
    }
}
