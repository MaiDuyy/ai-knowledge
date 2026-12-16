package com.security.security.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.nats.client.Connection;
import io.nats.client.Dispatcher;
import io.nats.client.Message;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Listens for department membership and RBAC role change events emitted by identity-service
 * over core NATS so cached {@code userDepartments} entries are invalidated immediately.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class NatsDepartmentCacheEvictor {

    static final String CACHE_USER_DEPARTMENTS = "userDepartments";

    private static final List<String> SUBJECTS = List.of(
            "department.member.added",
            "department.member.removed",
            "rbac.role.assigned",
            "rbac.role.revoked",
            "rbac.permission.changed",
            "admin.user.role.changed"
    );

    private static final List<String> USER_ID_FIELDS = List.of(
            "userId",
            "memberId",
            "managerId",
            "oldManagerId",
            "newManagerId",
            "targetUserId"
    );

    private final Connection natsConnection;
    private final ObjectProvider<CacheManager> cacheManagerProvider;
    private final ObjectMapper objectMapper;

    private Dispatcher dispatcher;

    @PostConstruct
    public synchronized void subscribe() {
        if (dispatcher != null) {
            return;
        }
        try {
            dispatcher = natsConnection.createDispatcher(this::handleMessage);
            for (String subject : SUBJECTS) {
                dispatcher.subscribe(subject);
            }
            log.info("[NATS Cache Evictor] Subscribed to department/RBAC invalidation subjects: {}", SUBJECTS);
        } catch (Exception e) {
            log.warn("[NATS Cache Evictor] Could not subscribe to department/RBAC events: {}", e.getMessage());
            dispatcher = null;
        }
    }

    @EventListener
    public void onNatsConnected(NatsConnectedEvent event) {
        subscribe();
    }

    @PreDestroy
    public synchronized void unsubscribe() {
        if (dispatcher == null) {
            return;
        }
        for (String subject : SUBJECTS) {
            try {
                dispatcher.unsubscribe(subject);
            } catch (Exception e) {
                log.debug("[NATS Cache Evictor] Ignore unsubscribe failure for {}: {}", subject, e.getMessage());
            }
        }
        dispatcher = null;
    }

    void handleMessage(Message msg) {
        if (msg == null || msg.getData() == null) {
            return;
        }
        String raw = new String(msg.getData(), StandardCharsets.UTF_8);
        evictFromEventPayload(msg.getSubject(), raw);
    }

    void evictFromEventPayload(String subject, String rawJson) {
        CacheManager cacheManager = cacheManagerProvider.getIfAvailable();
        if (cacheManager == null) {
            return;
        }
        Cache cache = cacheManager.getCache(CACHE_USER_DEPARTMENTS);
        if (cache == null) {
            return;
        }

        Set<String> userIds = extractUserIds(rawJson);
        if (userIds.isEmpty()) {
            log.info("[NATS Cache Evictor] Event '{}' had no specific userId; clearing '{}' cache", subject, CACHE_USER_DEPARTMENTS);
            cache.clear();
            return;
        }

        for (String uid : userIds) {
            cache.evict(uid);
            log.info("[NATS Cache Evictor] Evicted '{}' for userId={} after '{}'", CACHE_USER_DEPARTMENTS, uid, subject);
        }
    }

    private Set<String> extractUserIds(String rawJson) {
        Set<String> userIds = new LinkedHashSet<>();
        if (rawJson == null || rawJson.isBlank()) {
            return userIds;
        }
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            collectUserIds(root.path("payload"), userIds);
            collectUserIds(root, userIds);
        } catch (Exception e) {
            log.warn("[NATS Cache Evictor] Failed to parse event JSON: {}", e.getMessage());
        }
        return userIds;
    }

    private void collectUserIds(JsonNode node, Set<String> out) {
        if (node == null || !node.isObject()) {
            return;
        }
        for (String field : USER_ID_FIELDS) {
            String value = node.path(field).asText("").trim();
            if (!value.isBlank()) {
                out.add(value);
            }
        }
    }
}
