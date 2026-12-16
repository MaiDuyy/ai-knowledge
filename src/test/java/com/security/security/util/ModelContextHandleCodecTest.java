package com.security.security.util;

import com.security.security.dto.RAGResponseDTO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ModelContextHandleCodec & StreamHoldbackDecoder Tests (Task 7 & 8)")
class ModelContextHandleCodecTest {

    @Test
    @DisplayName("Encode context maps image://uuid to wkimg short handles and unmasks correctly")
    void testEncodeAndUnmaskImages() {
        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        String rawText = "Kiến trúc hệ thống:\n\n![Sơ đồ Zero Trust](image://" + uuid + ")\nChi tiết xem tại đây.";

        Document doc = Document.builder()
                .id("chunk-101-1")
                .text(rawText)
                .metadata(Map.of("fileName", "arch.pdf", "documentId", "101"))
                .score(0.88)
                .build();

        ModelContextHandleCodec.CodecSession session = ModelContextHandleCodec.createSession(List.of(doc));
        String encodedContext = session.encodeContext();

        assertThat(encodedContext).contains("chunk://1");
        assertThat(encodedContext).contains("wkimg:0001");
        assertThat(encodedContext).doesNotContain(uuid);

        // Test unmasking valid handle
        String llmOutput = "Hệ thống có sơ đồ sau: ![Sơ đồ Zero Trust](wkimg:0001)";
        String unmasked = session.unmaskText(llmOutput);
        assertThat(unmasked).contains("image://" + uuid);

        // Test variant unmasking (e.g. WKIMG_0001 or wkimg/0001)
        String llmVariantOutput = "![Sơ đồ](WKIMG_0001) và ![Sơ đồ 2](wkimg/0001)";
        String unmaskedVariant = session.unmaskText(llmVariantOutput);
        assertThat(unmaskedVariant).contains("image://" + uuid);
    }

    @Test
    @DisplayName("Unmask automatically strips hallucinated or unregistered image tags")
    void testStripFakeImageTags() {
        String uuid = "550e8400-e29b-41d4-a716-446655440000";
        Document doc = Document.builder()
                .id("chunk-1")
                .text("Tài liệu hợp lệ có ![Ảnh thật](image://" + uuid + ")")
                .metadata(Map.of("fileName", "doc.pdf"))
                .build();

        ModelContextHandleCodec.CodecSession session = ModelContextHandleCodec.createSession(List.of(doc));

        // LLM generates a real image AND a hallucinated image
        String llmOutput = "Nội dung gồm ![Ảnh thật](wkimg:0001) và một ảnh bịa ![Ảnh bịa](wkimg:9999).";
        String unmasked = session.unmaskText(llmOutput);

        assertThat(unmasked).contains("image://" + uuid);
        assertThat(unmasked).doesNotContain("wkimg:9999");
        assertThat(unmasked).doesNotContain("Ảnh bịa");
    }

    @Test
    @DisplayName("resolveVerifiedSources filters and sorts sources based on handles cited by LLM")
    void testResolveVerifiedSources() {
        Document doc1 = Document.builder()
                .id("chunk-1")
                .text("Chính sách mật khẩu tối thiểu 12 ký tự.")
                .metadata(Map.of("fileName", "security.pdf", "documentId", "1", "chunkTitle", "Mật khẩu"))
                .score(0.95)
                .build();

        Document doc2 = Document.builder()
                .id("chunk-2")
                .text("Quy trình xin nghỉ phép thường niên.")
                .metadata(Map.of("fileName", "hr.pdf", "documentId", "2", "chunkTitle", "Nghỉ phép"))
                .score(0.45)
                .build();

        Document doc3 = Document.builder()
                .id("wiki-1")
                .text("Wiki hướng dẫn cấp VPN.")
                .metadata(Map.of("fileName", "vpn.md", "type", "wiki", "documentId", "3"))
                .score(0.85)
                .build();

        ModelContextHandleCodec.CodecSession session = ModelContextHandleCodec.createSession(List.of(doc1, doc2, doc3));

        // LLM only cited chunk://1 and wiki://1 (omitted doc2)
        String llmAnswer = """
                {
                  "summary": "Chính sách mật khẩu và VPN.",
                  "details": ["Mật khẩu 12 ký tự", "Cấp VPN qua portal"],
                  "sources": ["chunk://1", "wiki://1"]
                }
                """;

        List<RAGResponseDTO.SourceDTO> verified = session.resolveVerifiedSources(llmAnswer, List.of(doc1, doc2, doc3));

        assertThat(verified).hasSize(2);
        assertThat(verified).extracting(RAGResponseDTO.SourceDTO::getDocumentId).containsExactly("1", "3");
        assertThat(verified).extracting(RAGResponseDTO.SourceDTO::getDocumentId).doesNotContain("2");
    }

    @Test
    @DisplayName("StreamHoldbackDecoder buffers partial wkimg across SSE token boundaries")
    void testStreamHoldbackDecoder_SplitsAcrossBoundary() {
        String uuid = "a1b2c3d4-e5f6-7890-abcd-ef1234567890";
        Document doc = Document.builder()
                .id("chunk-1")
                .text("Nội dung ![Biểu đồ](image://" + uuid + ") kết thúc.")
                .metadata(Map.of("fileName", "data.pdf"))
                .build();

        ModelContextHandleCodec.CodecSession session = ModelContextHandleCodec.createSession(List.of(doc));
        ModelContextHandleCodec.StreamHoldbackDecoder decoder = session.createHoldbackDecoder();

        // Token 1 splits right in the middle of wkimg:
        String token1 = "Xem biểu đồ ![Biểu đồ](wkimg:";
        String decoded1 = decoder.decodeToken(token1);
        // "wkimg:" should be held back, only prefix emitted
        assertThat(decoded1).isEqualTo("Xem biểu đồ ");

        // Token 2 completes the handle
        String token2 = "0001) tại đây.";
        String decoded2 = decoder.decodeToken(token2);
        assertThat(decoded2).isEqualTo("![Biểu đồ](image://" + uuid + ") tại đây.");

        // Flush at the end
        String flushed = decoder.flush();
        assertThat(flushed).isEmpty();
    }

    @Test
    @DisplayName("RefineImageCodec masks image://<uuid> to compact handles and unmasks them")
    void testRefineImageCodecMaskAndUnmask() {
        ModelContextHandleCodec.RefineImageCodec codec = ModelContextHandleCodec.createRefineCodec();

        String uuid1 = "12345678-1234-1234-1234-123456789abc";
        String uuid2 = "abcdef12-abcd-abcd-abcd-abcdef123456";

        String input = String.format("""
                Here is an architecture diagram:
                ![Architecture](image://%s)

                And the database schema:
                ![Database](image://%s)

                Re-mention of architecture:
                ![Architecture again](image://%s)
                """, uuid1, uuid2, uuid1);

        String masked = codec.mask(input);

        // Masked must not contain the long UUIDs
        assertThat(masked).doesNotContain(uuid1);
        assertThat(masked).doesNotContain(uuid2);

        // Masked should contain wkimg:0001 and wkimg:0002
        assertThat(masked).contains("![Architecture](wkimg:0001)");
        assertThat(masked).contains("![Database](wkimg:0002)");
        assertThat(masked).contains("![Architecture again](wkimg:0001)");

        // Unmasking restores the original UUIDs exactly
        String unmasked = codec.unmaskAndStripHallucinated(masked);
        assertThat(unmasked).contains("![Architecture](image://" + uuid1 + ")");
        assertThat(unmasked).contains("![Database](image://" + uuid2 + ")");
        assertThat(unmasked).contains("![Architecture again](image://" + uuid1 + ")");
    }

    @Test
    @DisplayName("RefineImageCodec strips hallucinated image tags")
    void testRefineImageCodecStripFakeTags() {
        ModelContextHandleCodec.RefineImageCodec codec = ModelContextHandleCodec.createRefineCodec();

        String registeredUuid = "12345678-1234-1234-1234-123456789abc";
        codec.mask("![Valid](image://" + registeredUuid + ")");

        String llmOutput = """
                # Page Summary
                ![Valid](wkimg:0001)
                ![Fake](wkimg:9999)
                """;

        String cleaned = codec.unmaskAndStripHallucinated(llmOutput);
        assertThat(cleaned).contains("![Valid](image://" + registeredUuid + ")");
        assertThat(cleaned).doesNotContain("wkimg:9999");
    }
}
