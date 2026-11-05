package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.entity.Document;
import com.security.security.entity.SourceCompilationPlan;
import com.security.security.entity.WikiPage;
import com.security.security.entity.WikiPageDraft;
import com.security.security.entity.enumeration.SourceCompilationStatus;
import com.security.security.event.NatsEventPublisher;
import com.security.security.provider.LlmFactory;
import com.security.security.provider.LlmProvider;
import com.security.security.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import reactor.core.publisher.Flux;

import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MrpParallelRefineTest {

    @Mock
    private LlmFactory llmFactory;

    @Mock
    private LlmProvider llmProvider;

    @Mock
    private WikiPageRepository wikiPageRepository;

    @Mock
    private SourceChunkExtractRepository sourceChunkExtractRepository;

    @Mock
    private SourceCompilationPlanRepository sourceCompilationPlanRepository;

    @Mock
    private WikiPageDraftRepository wikiPageDraftRepository;

    @Mock
    private DocumentRepository documentRepository;

    @Mock
    private WikiDraftService wikiDraftService;

    @Mock
    private NatsEventPublisher natsEventPublisher;

    private ObjectMapper objectMapper = new ObjectMapper();

    private MrpPipelineService mrpPipelineService;

    @BeforeEach
    void setUp() {
        lenient().when(llmFactory.getProvider(anyString())).thenReturn(llmProvider);

        // Simple stub PlatformTransactionManager that doesn't block or lock
        PlatformTransactionManager stubTransactionManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) throws TransactionException {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) throws TransactionException {}

            @Override
            public void rollback(TransactionStatus status) throws TransactionException {}
        };

        ObjectProvider<PostProcessingCoordinator> coordinatorProvider = mock(ObjectProvider.class);

        mrpPipelineService = new MrpPipelineService(
                llmFactory,
                wikiPageRepository,
                sourceChunkExtractRepository,
                sourceCompilationPlanRepository,
                wikiPageDraftRepository,
                documentRepository,
                wikiDraftService,
                Executors.newVirtualThreadPerTaskExecutor(),
                objectMapper,
                natsEventPublisher,
                Optional.of(stubTransactionManager),
                coordinatorProvider
        );
    }

    @Test
    @DisplayName("executeCompilationPlan runs draft generation in parallel and completes successfully")
    void executeCompilationPlanRunsInParallel() {
        String planJson = """
                [
                  {"title": "Page 1", "slug": "page-1", "action": "CREATE", "pageType": "concept", "keyClaims": ["Claim A"]},
                  {"title": "Page 2", "slug": "page-2", "action": "CREATE", "pageType": "concept", "keyClaims": ["Claim B"]},
                  {"title": "Page 3", "slug": "page-3", "action": "CREATE", "pageType": "concept", "keyClaims": ["Claim C"]},
                  {"title": "Page 4", "slug": "page-4", "action": "CREATE", "pageType": "concept", "keyClaims": ["Claim D"]}
                ]
                """;

        SourceCompilationPlan plan = SourceCompilationPlan.builder()
                .id(10L)
                .sourceDocumentId(100L)
                .planJson(planJson)
                .status(SourceCompilationStatus.APPROVED)
                .build();

        when(sourceCompilationPlanRepository.findById(10L)).thenReturn(Optional.of(plan));
        when(documentRepository.findById(100L)).thenReturn(Optional.of(
                Document.builder().id(100L).workspaceId("ws-test").markdownContent("Content").build()
        ));
        when(wikiPageRepository.findByWorkspaceId(anyString())).thenReturn(Collections.emptyList());

        AtomicInteger concurrentCalls = new AtomicInteger(0);
        AtomicInteger maxConcurrency = new AtomicInteger(0);

        when(llmProvider.streamChat(anyString(), anyString(), any(), anyString()))
                .thenAnswer(inv -> {
                    int current = concurrentCalls.incrementAndGet();
                    maxConcurrency.updateAndGet(max -> Math.max(max, current));
                    Thread.sleep(50); // Simulate network latency
                    concurrentCalls.decrementAndGet();
                    return Flux.just("Compiled wiki markdown content");
                });

        when(wikiPageDraftRepository.save(any(WikiPageDraft.class)))
                .thenAnswer(inv -> {
                    WikiPageDraft draft = inv.getArgument(0);
                    draft.setId((long) (Math.random() * 1000 + 1));
                    return draft;
                });

        mrpPipelineService.executeCompilationPlan(10L, "ws-test", "user-bench", false);

        // 4 initial saves during parallel compilation + 4 saves during runLifecycleAssessment in Verify phase
        verify(wikiPageDraftRepository, times(8)).save(any(WikiPageDraft.class));

        // Verify plan was marked DONE
        assertEquals(SourceCompilationStatus.DONE, plan.getStatus());
        verify(sourceCompilationPlanRepository).save(plan);

        // Max concurrency should be >= 2 because virtual threads ran in parallel
        assertTrue(maxConcurrency.get() >= 2, "Refine should run in parallel, observed maxConcurrency=" + maxConcurrency.get());
    }
}
