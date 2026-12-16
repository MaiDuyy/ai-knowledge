package com.security.security.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import java.util.Set;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Debounced batch wiki generation per workspace, inspired by WeKnora's wiki_ingest pattern.
 *
 * When multiple documents are ingested rapidly, this service:
 *   1. Collects document IDs per workspace in a queue
 *   2. Waits 30 seconds (debounce) after the last enqueue
 *   3. Acquires a Redis (or in-memory) lock to prevent concurrent compilation
 *   4. Triggers MRP pipeline for up to MAX_BATCH_SIZE documents at once
 *
 * Redis is optional: when StringRedisTemplate is unavailable (e.g. mongodb-benchmark
 * profile excludes Redis auto-config), falls back to a process-local lock map.
 */
@Service
@Slf4j
public class DebouncedWikiTrigger {

    private final StringRedisTemplate redisTemplate;
    private final MrpPipelineService mrpPipelineService;

    private static final int DEBOUNCE_SECONDS = 30;
    private static final int MAX_BATCH_SIZE = 5;
    private static final Duration LOCK_TTL = Duration.ofMinutes(10);
    private static final String LOCK_PREFIX = "wiki:compile:lock:";
    private static final String QUEUE_PREFIX = "mrp:debounce:queue:";

    private final ObjectProvider<PostProcessingCoordinator> postProcessingCoordinatorProvider;

    private final ConcurrentHashMap<String, ConcurrentLinkedQueue<PendingDoc>> pendingByWorkspace = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastEnqueueTime = new ConcurrentHashMap<>();
    /** Process-local lock fallback when Redis is not configured. */
    private final ConcurrentHashMap<String, Long> localLocks = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = Thread.ofVirtual().unstarted(r);
        t.setName("wiki-debounce-scheduler");
        return t;
    });

    public DebouncedWikiTrigger(
            Optional<StringRedisTemplate> redisTemplate,
            MrpPipelineService mrpPipelineService,
            ObjectProvider<PostProcessingCoordinator> postProcessingCoordinatorProvider) {
        this.redisTemplate = redisTemplate.orElse(null);
        this.mrpPipelineService = mrpPipelineService;
        this.postProcessingCoordinatorProvider = postProcessingCoordinatorProvider;
        if (this.redisTemplate == null) {
            log.warn("[WikiTrigger] StringRedisTemplate unavailable — using in-memory locks (single-instance only)");
        }
    }

    public void enqueue(Long documentId, String workspaceId, String userId) {
        String wsKey = workspaceId != null ? workspaceId : "default";
        log.info("[WikiTrigger] Enqueuing doc={} for workspace={}", documentId, wsKey);

        pendingByWorkspace
                .computeIfAbsent(wsKey, k -> new ConcurrentLinkedQueue<>())
                .add(new PendingDoc(documentId, userId));

        lastEnqueueTime.put(wsKey, System.currentTimeMillis());

        if (redisTemplate != null) {
            try {
                String payload = documentId + ":" + (userId != null ? userId : "");
                redisTemplate.opsForList().rightPush(QUEUE_PREFIX + wsKey, payload);
                redisTemplate.expire(QUEUE_PREFIX + wsKey, Duration.ofHours(24));
            } catch (Exception e) {
                log.warn("[WikiTrigger] Failed to persist pending doc to Redis queue: {}", e.getMessage());
            }
        }

        scheduler.schedule(() -> tryFlush(wsKey), DEBOUNCE_SECONDS, TimeUnit.SECONDS);
    }

    private void tryFlush(String workspaceId) {
        Long lastTime = lastEnqueueTime.get(workspaceId);
        if (lastTime == null) return;

        long elapsed = System.currentTimeMillis() - lastTime;
        if (elapsed < (DEBOUNCE_SECONDS * 1000L - 500)) {
            log.debug("[WikiTrigger] Debounce not elapsed for workspace={}, skipping", workspaceId);
            return;
        }

        ConcurrentLinkedQueue<PendingDoc> queue = pendingByWorkspace.get(workspaceId);
        if (queue == null || queue.isEmpty()) return;

        String lockKey = LOCK_PREFIX + workspaceId;
        if (!tryAcquireLock(lockKey)) {
            log.info("[WikiTrigger] Lock held for workspace={}, rescheduling", workspaceId);
            scheduler.schedule(() -> tryFlush(workspaceId), DEBOUNCE_SECONDS, TimeUnit.SECONDS);
            return;
        }

        try {
            List<PendingDoc> batch = new ArrayList<>();
            PendingDoc doc;
            while ((doc = queue.poll()) != null && batch.size() < MAX_BATCH_SIZE) {
                batch.add(doc);
            }

            if (batch.isEmpty()) return;

            log.info("[WikiTrigger] Flushing batch of {} docs for workspace={}", batch.size(), workspaceId);

            for (PendingDoc pd : batch) {
                if (redisTemplate != null) {
                    try {
                        redisTemplate.opsForList().leftPop(QUEUE_PREFIX + workspaceId);
                    } catch (Exception e) {
                        log.warn("[WikiTrigger] Failed to pop doc from Redis queue: {}", e.getMessage());
                    }
                }
                try {
                    mrpPipelineService.initiateCompile(pd.documentId, workspaceId, pd.userId, true);
                } catch (Exception e) {
                    log.error("[WikiTrigger] Wiki compile failed for doc={}: {}", pd.documentId, e.getMessage());
                    postProcessingCoordinatorProvider.ifAvailable(c -> c.decrementAndCheckCompletion(pd.documentId));
                }
            }

            if (!queue.isEmpty()) {
                lastEnqueueTime.put(workspaceId, System.currentTimeMillis());
                scheduler.schedule(() -> tryFlush(workspaceId), DEBOUNCE_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            releaseLock(lockKey, workspaceId);
        }
    }

    private boolean tryAcquireLock(String lockKey) {
        if (redisTemplate != null) {
            try {
                Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, "locked", LOCK_TTL);
                return Boolean.TRUE.equals(acquired);
            } catch (Exception e) {
                log.warn("[WikiTrigger] Redis lock failed, falling back to local lock: {}", e.getMessage());
            }
        }
        long now = System.currentTimeMillis();
        long expiry = now + LOCK_TTL.toMillis();
        Long existing = localLocks.putIfAbsent(lockKey, expiry);
        if (existing == null) {
            return true;
        }
        if (existing < now) {
            return localLocks.replace(lockKey, existing, expiry);
        }
        return false;
    }

    private void releaseLock(String lockKey, String workspaceId) {
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(lockKey);
                return;
            } catch (Exception e) {
                log.warn("[WikiTrigger] Failed to release Redis lock for workspace={}: {}", workspaceId, e.getMessage());
            }
        }
        localLocks.remove(lockKey);
    }

    @PostConstruct
    public void recoverPendingQueuesFromRedis() {
        if (redisTemplate == null) return;
        try {
            Set<String> keys = redisTemplate.keys(QUEUE_PREFIX + "*");
            if (keys == null || keys.isEmpty()) return;
            for (String key : keys) {
                String wsKey = key.substring(QUEUE_PREFIX.length());
                List<String> items = redisTemplate.opsForList().range(key, 0, -1);
                if (items != null && !items.isEmpty()) {
                    ConcurrentLinkedQueue<PendingDoc> queue = pendingByWorkspace.computeIfAbsent(wsKey, k -> new ConcurrentLinkedQueue<>());
                    for (String item : items) {
                        String[] parts = item.split(":", 2);
                        try {
                            Long docId = Long.valueOf(parts[0]);
                            String userId = parts.length > 1 && !parts[1].isBlank() ? parts[1] : null;
                            queue.add(new PendingDoc(docId, userId));
                        } catch (NumberFormatException nfe) {
                            log.warn("[WikiTrigger] Skipping malformed doc item in Redis: {}", item);
                        }
                    }
                    log.info("[WikiTrigger] Recovered {} pending docs for workspace={} from Redis queue", items.size(), wsKey);
                    lastEnqueueTime.put(wsKey, System.currentTimeMillis());
                    scheduler.schedule(() -> tryFlush(wsKey), 5, TimeUnit.SECONDS);
                }
            }
        } catch (Exception e) {
            log.warn("[WikiTrigger] Error recovering pending queues from Redis: {}", e.getMessage());
        }
    }

    private record PendingDoc(Long documentId, String userId) {}
}
