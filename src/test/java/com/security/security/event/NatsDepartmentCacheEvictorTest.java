package com.security.security.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.nats.client.Connection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("NatsDepartmentCacheEvictor Tests")
class NatsDepartmentCacheEvictorTest {

    private CacheManager cacheManager;
    private NatsDepartmentCacheEvictor evictor;

    @BeforeEach
    void setUp() {
        cacheManager = new ConcurrentMapCacheManager(NatsDepartmentCacheEvictor.CACHE_USER_DEPARTMENTS);
        @SuppressWarnings("unchecked")
        ObjectProvider<CacheManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(cacheManager);
        evictor = new NatsDepartmentCacheEvictor(mock(Connection.class), provider, new ObjectMapper());
    }

    @Test
    @DisplayName("Evicts cached userDepartments entry when department.member.added arrives")
    void evictsUserDepartmentsOnMemberAddedEvent() {
        Cache cache = cacheManager.getCache(NatsDepartmentCacheEvictor.CACHE_USER_DEPARTMENTS);
        assertThat(cache).isNotNull();
        cache.put("emp1-0000", List.of("MEMBER"));
        cache.put("emp2-0000", List.of("MEMBER"));

        String payload = """
                {
                  "subject": "department.member.added",
                  "payload": {
                    "departmentId": "58a5c365-06a0-4155-b7cc-26aecadaae73",
                    "userId": "emp1-0000",
                    "role": "HEAD"
                  },
                  "timestamp": "2026-12-10T09:00:00Z"
                }
                """;

        evictor.evictFromEventPayload("department.member.added", payload);

        assertThat(cache.get("emp1-0000")).isNull();
        assertThat(cache.get("emp2-0000")).isNotNull();
    }

    @Test
    @DisplayName("Clears userDepartments cache when RBAC change event has no specific userId")
    void clearsCacheWhenUserIdMissing() {
        Cache cache = cacheManager.getCache(NatsDepartmentCacheEvictor.CACHE_USER_DEPARTMENTS);
        assertThat(cache).isNotNull();
        cache.put("emp1-0000", List.of("MEMBER"));

        evictor.evictFromEventPayload("rbac.permission.changed", "{\"payload\":{\"permission\":\"wiki:read\"}}");

        assertThat(cache.get("emp1-0000")).isNull();
    }
}
