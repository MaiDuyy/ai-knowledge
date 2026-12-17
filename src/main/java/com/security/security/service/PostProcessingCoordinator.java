package com.security.security.service;

import com.security.security.entity.Document;
import com.security.security.entity.Embedding;
import com.security.security.entity.enumeration.DocStatus;
import com.security.security.repository.DocumentRepository;
import com.security.security.event.NatsEventPublisher;
import com.security.security.service.tika.SemanticMarkdownChunker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * Orchestrates async post-processing subtasks after document chunking completes.
 * Inspired by WeKnora's PendingSubtasksCount pattern:
 * document transitions to COMPLETED only when ALL subtasks finish.
 *
 * Subtasks:
 *   1. Summary generation (LLM)
 *   2. Synthetic Q&A generation (LLM per chunk)
 *   3. Wiki compilation trigger (MRP pipeline)
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class PostProcessingCoordinator {

    private final DocumentRepository documentRepository;
    private final EmbeddingService embeddingService;
    private final NatsEventPublisher natsEventPublisher;
    private final DebouncedWikiTrigger debouncedWikiTrigger;

    private static final int SUBTASK_SUMMARY = 1;
    private static final int SUBTASK_QA = 1;
    private static final int SUBTASK_WIKI = 1;
    private static final int TOTAL_SUBTASKS = SUBTASK_SUMMARY + SUBTASK_QA + SUBTASK_WIKI;

    /**
     * Kick off all post-processing subtasks after chunking.
     * Sets document to FINALIZING stage with pendingSubtasks counter.
     * Dispatches virtual threads ONLY after the enclosing transaction commits so async
     * subtasks never read stale pre-ingest snapshots or clobber markdownContent/chunkCount.
     */
    @Transactional
    public void startPostProcessing(Document document, String markdownContent, List<SemanticMarkdownChunker.ChunkResult> chunkResults) {
        final Long docId = document.getId();
        final String workspaceId = document.getWorkspaceId();
        final String userId = document.getUserId();

        log.info("[PostProcess] Starting post-processing for document id={}", docId);

        document.setPendingSubtasks(TOTAL_SUBTASKS);
        document.setProcessingStage("FINALIZING");
        documentRepository.save(document);

        Runnable dispatchSubtasks = () -> {
            // 1. Summary generation
            Thread.startVirtualThread(() -> {
                try {
                    log.info("[PostProcess] Subtask SUMMARY started for doc={}", docId);
                    String summary = embeddingService.generateDocumentSummary(markdownContent);
                    if (summary != null && !summary.isBlank()) {
                        updateSummary(docId, summary);
                    }
                } catch (Exception e) {
                    log.error("[PostProcess] SUMMARY failed for doc={}: {}", docId, e.getMessage());
                } finally {
                    decrementAndCheckCompletion(docId);
                }
            });

            // 2. Synthetic Q&A generation (sync variant — blocks until all Q&A is indexed)
            Thread.startVirtualThread(() -> {
                try {
                    log.info("[PostProcess] Subtask QA started for doc={}", docId);
                    List<Embedding> childEmbeddings = embeddingService.getChildEmbeddings(docId);
                    embeddingService.generateAndIndexQuestionsSync(document, childEmbeddings);
                } catch (Exception e) {
                    log.error("[PostProcess] QA failed for doc={}: {}", docId, e.getMessage());
                } finally {
                    decrementAndCheckCompletion(docId);
                }
            });

            // 3. Wiki compilation (debounced batch)
            Thread.startVirtualThread(() -> {
                try {
                    log.info("[PostProcess] Subtask WIKI queued for doc={}", docId);
                    debouncedWikiTrigger.enqueue(docId, workspaceId, userId);
                } catch (Exception e) {
                    log.error("[PostProcess] WIKI trigger failed for doc={}: {}", docId, e.getMessage());
                    decrementAndCheckCompletion(docId);
                }
            });
        };

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchSubtasks.run();
                }
            });
        } else {
            dispatchSubtasks.run();
        }
    }

    /**
     * Column-scoped atomic summary update so async post-processing can never overwrite
     * markdownContent, chunkCount, or other columns modified during ingestion.
     */
    @Transactional
    void updateSummary(Long documentId, String summary) {
        documentRepository.updateSummaryById(documentId, summary);
    }

    /**
     * Atomically decrements pendingSubtasks and transitions status to COMPLETED without
     * issuing a full-row JPA entity save.
     */
    @Transactional
    public void decrementAndCheckCompletion(Long documentId) {
        documentRepository.decrementPendingSubtasks(documentId);

        int transitioned = documentRepository.markCompletedIfNoPendingSubtasks(documentId);
        if (transitioned > 0) {
            documentRepository.findById(documentId).ifPresent(doc -> {
                natsEventPublisher.publishDocumentStatus(doc.getId(), doc.getUserId(), doc.getWorkspaceId(), "COMPLETED");
                log.info("[PostProcess] All subtasks completed for doc={}. Status → COMPLETED", documentId);
            });
        } else {
            log.debug("[PostProcess] doc={} still has pending subtasks or is already COMPLETED", documentId);
        }
    }
}
