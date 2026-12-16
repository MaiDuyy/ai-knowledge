package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.client.WorkspaceServiceClient;
import com.security.security.entity.Document;
import com.security.security.entity.Embedding;
import com.security.security.entity.enumeration.ChunkType;
import com.security.security.entity.enumeration.DocStatus;
import com.security.security.repository.EmbeddingRepository;
import com.security.security.service.tika.SemanticMarkdownChunker;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("Image Chunk Indexing & Hybrid PDF Routing Tests (Task 6)")
class ImageChunkIndexingTest {

    @Mock private VectorStore vectorStore;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private EmbeddingRepository embeddingRepository;
    @Mock private WorkspaceServiceClient workspaceServiceClient;
    @Mock private DataSource dataSource;
    @Mock private ObjectMapper objectMapper;
    @Mock private ChatModel chatModel;

    @Captor private ArgumentCaptor<List<Embedding>> embeddingListCaptor;
    @Captor private ArgumentCaptor<List<org.springframework.ai.document.Document>> docListCaptor;

    private EmbeddingService embeddingService;
    private SemanticMarkdownChunker semanticMarkdownChunker;

    @BeforeEach
    void setUp() {
        semanticMarkdownChunker = new SemanticMarkdownChunker();
        embeddingService = new EmbeddingService(
                vectorStore,
                embeddingModel,
                embeddingRepository,
                semanticMarkdownChunker,
                workspaceServiceClient,
                dataSource,
                objectMapper,
                chatModel
        );
    }

    @Test
    @DisplayName("EmbeddingService ingests markdown and creates IMAGE_CAPTION child chunks with parentId")
    void testIngestMarkdown_CreatesImageCaptionChunk() {
        Document doc = Document.builder()
                .id(101L)
                .fileName("architecture-guide.md")
                .userId("user-admin")
                .workspaceId("workspace-tech")
                .status(DocStatus.COMPLETED)
                .build();

        String markdown = """
                # 1. Tổng Quan Kiến Trúc
                
                Hệ thống tuân thủ mô hình Zero Trust chặt chẽ nhằm đảm bảo mọi luồng truy cập đều được xác thực.
                
                ![Sơ đồ kiến trúc Zero Trust](image://550e8400-e29b-41d4-a716-446655440000 "Kiến trúc tổng thể")
                
                Các thành phần biên nhận diện token từ API Gateway trước khi chuyển vào microservice.
                """;

        // Mock parent chunk save to return an ID
        when(embeddingRepository.saveAll(anyList())).thenAnswer(invocation -> {
            List<Embedding> list = invocation.getArgument(0);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).getId() == null) {
                    list.get(i).setId(500L + i);
                }
            }
            return list;
        });

        List<SemanticMarkdownChunker.ChunkResult> results = embeddingService.ingestMarkdown(doc, markdown);

        assertThat(results).isNotEmpty();

        // Capture saved embeddings
        verify(embeddingRepository, atLeastOnce()).saveAll(embeddingListCaptor.capture());
        List<List<Embedding>> allSavedBatches = embeddingListCaptor.getAllValues();

        List<Embedding> allSavedEmbeddings = new ArrayList<>();
        for (List<Embedding> batch : allSavedBatches) {
            allSavedEmbeddings.addAll(batch);
        }

        Optional<Embedding> imageChunkOpt = allSavedEmbeddings.stream()
                .filter(e -> e.getChunkType() == ChunkType.IMAGE_CAPTION)
                .findFirst();

        assertThat(imageChunkOpt).isPresent();
        Embedding imageChunk = imageChunkOpt.get();
        assertThat(imageChunk.getChunkTitle()).isEqualTo("Sơ đồ kiến trúc Zero Trust");
        assertThat(imageChunk.getChunkText()).contains("[Hình ảnh: Sơ đồ kiến trúc Zero Trust]");
        assertThat(imageChunk.getParentId()).isNotNull();

        // Also verify VectorStore received the IMAGE_CAPTION document
        verify(vectorStore, atLeastOnce()).add(docListCaptor.capture());
        List<org.springframework.ai.document.Document> allVectorDocs = new ArrayList<>();
        for (List<org.springframework.ai.document.Document> batch : docListCaptor.getAllValues()) {
            allVectorDocs.addAll(batch);
        }

        Optional<org.springframework.ai.document.Document> vectorImageDoc = allVectorDocs.stream()
                .filter(d -> "IMAGE_CAPTION".equals(d.getMetadata().get("chunkType")))
                .findFirst();

        assertThat(vectorImageDoc).isPresent();
        assertThat(vectorImageDoc.get().getMetadata()).containsEntry("imageUuid", "550e8400-e29b-41d4-a716-446655440000");
    }

    @Test
    @DisplayName("GeminiMultimodalService parsePdfHybrid extracts digital pages directly without VLM")
    void testParsePdfHybrid_DigitalPageDirectExtraction() throws Exception {
        // Create an in-memory 2-page PDF:
        // Page 1: Digital text (> 10 chars)
        // Page 2: Digital text (> 10 chars)
        byte[] pdfBytes;
        try (PDDocument doc = new PDDocument()) {
            PDPage page1 = new PDPage();
            doc.addPage(page1);
            try (PDPageContentStream cos = new PDPageContentStream(doc, page1)) {
                cos.beginText();
                cos.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD), 12);
                cos.newLineAtOffset(50, 700);
                cos.showText("Trang 1: Chinh sach an toan bao mat thong tin cong ty");
                cos.endText();
            }

            PDPage page2 = new PDPage();
            doc.addPage(page2);
            try (PDPageContentStream cos = new PDPageContentStream(doc, page2)) {
                cos.beginText();
                cos.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cos.newLineAtOffset(50, 700);
                cos.showText("Trang 2: Quy trinh cap phat VPN va mat khau tam thoi");
                cos.endText();
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            doc.save(baos);
            pdfBytes = baos.toByteArray();
        }

        GeminiMultimodalService multimodalService = new GeminiMultimodalService(
                chatModel,
                null,
                Optional.empty(),
                null,
                mock(AppConfigService.class)
        );

        String result = multimodalService.parsePdfHybrid(pdfBytes, 999L);

        assertThat(result).isNotNull();
        assertThat(result).contains("Trang 1: Chinh sach an toan bao mat");
        assertThat(result).contains("Trang 2: Quy trinh cap phat VPN");

        // Verify ChatModel was NEVER called for digital pages
        verifyNoInteractions(chatModel);
    }

    @Test
    @DisplayName("RAGService expands IMAGE_CAPTION child chunk to PARENT_TEXT chunk")
    void testExpandParentChildContext_ExpandsImageCaptionToParent() throws Exception {
        Long parentId = 777L;
        Embedding parentEmbedding = Embedding.builder()
                .id(parentId)
                .documentId(202L)
                .chunkIndex(-1)
                .chunkTitle("Kiến trúc Zero Trust")
                .chunkText("Toàn bộ nội dung phân mục kiến trúc Zero Trust bao gồm mô tả chi tiết và hình ảnh.")
                .chunkType(ChunkType.PARENT_TEXT)
                .build();

        when(embeddingRepository.findById(parentId)).thenReturn(Optional.of(parentEmbedding));

        RAGService ragService = new RAGService(
                null, vectorStore, null, null, null, null, new ObjectMapper(),
                null, null, embeddingRepository, null, null
        );

        Map<String, Object> meta = new HashMap<>();
        meta.put("documentId", "202");
        meta.put("chunkIndex", "1001");
        meta.put("chunkType", ChunkType.IMAGE_CAPTION.name());
        meta.put("parentId", parentId.toString());
        meta.put("effectiveScore", 0.92);

        org.springframework.ai.document.Document childDoc = org.springframework.ai.document.Document.builder()
                .id("chunk-202-1001")
                .text("[Hình ảnh: Sơ đồ kiến trúc Zero Trust]")
                .metadata(meta)
                .score(0.92)
                .build();

        Method expandMethod = RAGService.class.getDeclaredMethod("expandParentChildContext", List.class);
        expandMethod.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<org.springframework.ai.document.Document> expanded =
                (List<org.springframework.ai.document.Document>) expandMethod.invoke(ragService, List.of(childDoc));

        assertThat(expanded).hasSize(1);
        org.springframework.ai.document.Document resultDoc = expanded.get(0);
        assertThat(resultDoc.getText()).isEqualTo(parentEmbedding.getChunkText());
        assertThat(resultDoc.getMetadata().get("chunkType")).isEqualTo("PARENT_TEXT");
        assertThat(resultDoc.getMetadata().get("expandedFromChild")).isEqualTo(true);
        assertThat(resultDoc.getScore()).isEqualTo(0.92);
    }
}

