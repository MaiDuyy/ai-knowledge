package com.security.security.service;

import com.security.security.entity.Document;
import com.security.security.entity.enumeration.DocStatus;
import com.security.security.event.NatsEventPublisher;
import com.security.security.repository.DocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PostProcessingCoordinatorDebounceTest {

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private EmbeddingService embeddingService;

    @Mock
    private DebouncedWikiTrigger debouncedWikiTrigger;

    @Mock
    private NatsEventPublisher natsEventPublisher;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ListOperations<String, String> listOperations;

    @Mock
    private MrpPipelineService mrpPipelineService;

    private PostProcessingCoordinator coordinator;

    @BeforeEach
    void setUp() {
        coordinator = new PostProcessingCoordinator(
                documentRepository,
                embeddingService,
                natsEventPublisher,
                debouncedWikiTrigger
        );
    }

    @Test
    @DisplayName("PostProcessingCoordinator does NOT prematurely complete when wiki trigger is enqueued")
    void wikiSubtaskEnqueueDoesNotDecrementEarly() throws Exception {
        Document doc = Document.builder()
                .id(501L)
                .workspaceId("ws-1")
                .userId("u-1")
                .pendingSubtasks(3)
                .status(DocStatus.PROCESSING)
                .build();

        when(documentRepository.save(any(Document.class))).thenReturn(doc);
        lenient().when(embeddingService.generateDocumentSummary(anyString())).thenReturn("Summary text");
        lenient().when(embeddingService.getChildEmbeddings(anyLong())).thenReturn(Collections.emptyList());

        // Run post-processing
        coordinator.startPostProcessing(doc, "Sample markdown content", Collections.emptyList());

        // Verify debouncedWikiTrigger.enqueue was called
        verify(debouncedWikiTrigger, timeout(1000)).enqueue(eq(501L), eq("ws-1"), eq("u-1"));

        // Crucial assertion: decrementPendingSubtasks should NOT have been called by the wiki subtask
        // Subtask 1 (summary) and Subtask 2 (qa) might call it, but total invocations should not exceed 2
        Thread.sleep(150);
        verify(documentRepository, atMost(2)).decrementPendingSubtasks(501L);
    }

    @Test
    @DisplayName("DebouncedWikiTrigger persists queue items into Redis when redisTemplate is available")
    void debouncedWikiTriggerPersistsToRedis() {
        when(redisTemplate.opsForList()).thenReturn(listOperations);
        ObjectProvider<PostProcessingCoordinator> provider = mock(ObjectProvider.class);

        DebouncedWikiTrigger trigger = new DebouncedWikiTrigger(
                Optional.of(redisTemplate),
                mrpPipelineService,
                provider
        );

        trigger.enqueue(701L, "workspace-alpha", "user-123");

        verify(listOperations).rightPush(eq("mrp:debounce:queue:workspace-alpha"), eq("701:user-123"));
        verify(redisTemplate).expire(eq("mrp:debounce:queue:workspace-alpha"), any(Duration.class));
    }

    @Test
    @DisplayName("DebouncedWikiTrigger recovers queue items from Redis on PostConstruct")
    void debouncedWikiTriggerRecoversFromRedis() {
        when(redisTemplate.keys("mrp:debounce:queue:*")).thenReturn(Set.of("mrp:debounce:queue:ws-recovered"));
        when(redisTemplate.opsForList()).thenReturn(listOperations);
        when(listOperations.range(eq("mrp:debounce:queue:ws-recovered"), eq(0L), eq(-1L)))
                .thenReturn(List.of("801:user-a", "802:user-b"));

        ObjectProvider<PostProcessingCoordinator> provider = mock(ObjectProvider.class);

        DebouncedWikiTrigger trigger = new DebouncedWikiTrigger(
                Optional.of(redisTemplate),
                mrpPipelineService,
                provider
        );

        trigger.recoverPendingQueuesFromRedis();

        // Check internal queue via reflection
        Map<String, ?> pending = (Map<String, ?>) org.springframework.test.util.ReflectionTestUtils.getField(trigger, "pendingByWorkspace");
        assertNotNull(pending);
        assertTrue(pending.containsKey("ws-recovered"));
        Queue<?> q = (Queue<?>) pending.get("ws-recovered");
        assertEquals(2, q.size());
    }
}
