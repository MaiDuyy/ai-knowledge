package com.security.security.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.entity.Document;
import com.security.security.entity.enumeration.DocStatus;
import com.security.security.event.listener.DocumentProcessingListener;
import com.security.security.repository.DocumentRepository;
import com.security.security.repository.EmbeddingRepository;
import com.security.security.service.impl.MongoStorageEngine;
import io.nats.client.Connection;
import io.nats.client.Message;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NatsEventLifecycleTest {

    @Mock
    private Connection natsConnection;

    @Mock
    private DocumentProcessingListener documentProcessingListener;

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private EmbeddingRepository embeddingRepository;

    @Mock
    private MongoStorageEngine mongoStorageEngine;

    @Mock
    private Message message;

    private ObjectMapper objectMapper = new ObjectMapper();

    private NatsDocumentIngestSubscriber ingestSubscriber;
    private NatsMongoSyncSubscriber mongoSyncSubscriber;

    @BeforeEach
    void setUp() {
        ObjectProvider<Connection> natsProvider = mock(ObjectProvider.class);
        lenient().when(natsProvider.getIfAvailable()).thenReturn(natsConnection);

        ObjectProvider<MongoStorageEngine> mongoProvider = mock(ObjectProvider.class);
        lenient().when(mongoProvider.getIfAvailable()).thenReturn(mongoStorageEngine);

        ingestSubscriber = new NatsDocumentIngestSubscriber(
                natsConnection,
                documentProcessingListener,
                objectMapper
        );

        mongoSyncSubscriber = new NatsMongoSyncSubscriber(
                natsProvider,
                mongoProvider,
                documentRepository,
                embeddingRepository,
                objectMapper
        );
        ReflectionTestUtils.setField(mongoSyncSubscriber, "dualWriteEnabled", true);
    }

    @Test
    @DisplayName("NatsDocumentIngestSubscriber MUST call processDocument BEFORE msg.ack()")
    void ingestSubscriberAcksAfterProcessing() throws Exception {
        String json = "{\"payload\": {\"documentId\": 101}}";
        when(message.getData()).thenReturn(json.getBytes(StandardCharsets.UTF_8));

        // Invoke handleMessage via reflection since it is private
        ReflectionTestUtils.invokeMethod(ingestSubscriber, "handleMessage", message);

        InOrder inOrder = Mockito.inOrder(documentProcessingListener, message);
        inOrder.verify(documentProcessingListener).processDocument(101L);
        inOrder.verify(message).ack();
    }

    @Test
    @DisplayName("NatsDocumentIngestSubscriber MUST nak when processDocument fails")
    void ingestSubscriberNaksOnFailure() throws Exception {
        String json = "{\"payload\": {\"documentId\": 102}}";
        when(message.getData()).thenReturn(json.getBytes(StandardCharsets.UTF_8));
        doThrow(new RuntimeException("Database error")).when(documentProcessingListener).processDocument(102L);

        ReflectionTestUtils.invokeMethod(ingestSubscriber, "handleMessage", message);

        verify(message, never()).ack();
        verify(message).nak();
    }

    @Test
    @DisplayName("NatsMongoSyncSubscriber correctly extracts payload from document.status.updated event")
    void mongoSyncSubscriberProcessesPayload() {
        String json = "{\"subject\":\"document.status.updated\",\"payload\":{\"documentId\":202,\"status\":\"COMPLETED\"}}";
        when(message.getData()).thenReturn(json.getBytes(StandardCharsets.UTF_8));

        Document doc = Document.builder()
                .id(202L)
                .fileName("Architecture Spec")
                .fileSize(1024)
                .status(DocStatus.COMPLETED)
                .build();
        when(documentRepository.findById(202L)).thenReturn(Optional.of(doc));
        when(embeddingRepository.findByDocumentId(202L)).thenReturn(Collections.emptyList());

        ReflectionTestUtils.invokeMethod(mongoSyncSubscriber, "handleStatusMessage", message);

        verify(message).ack();
        verify(mongoStorageEngine).storeDocument(eq(doc), any());
    }
}
