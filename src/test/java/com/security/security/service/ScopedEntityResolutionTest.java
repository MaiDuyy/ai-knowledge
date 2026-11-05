package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.security.security.entity.SourceChunkExtract;
import com.security.security.entity.SourceCompilationPlan;
import com.security.security.entity.WikiPage;
import com.security.security.entity.enumeration.SourceChunkStatus;
import com.security.security.provider.LlmFactory;
import com.security.security.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("Scoped Entity Resolution & Alias Mapping Tests")
class ScopedEntityResolutionTest {

    @Mock
    private LlmFactory llmFactory;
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
    private com.security.security.event.NatsEventPublisher natsEventPublisher;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private ObjectProvider<PostProcessingCoordinator> postProcessingCoordinatorProvider;

    private ObjectMapper objectMapper = new ObjectMapper();
    private MrpPipelineService mrpPipelineService;

    @BeforeEach
    void setUp() {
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
                Optional.of(transactionManager),
                postProcessingCoordinatorProvider
        );
    }

    @Test
    @DisplayName("findCandidatePages returns native query results when available")
    void testFindCandidatePagesNativeSuccess() {
        WikiPage p1 = WikiPage.builder().id(1L).title("JSON Web Token").slug("json-web-token").build();
        when(wikiPageRepository.findSimilarPagesByTitle("ws-1", "JWT", 0.25, 5))
                .thenReturn(List.of(p1));

        List<WikiPage> result = mrpPipelineService.findCandidatePages("ws-1", "JWT", 5);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getTitle()).isEqualTo("JSON Web Token");
    }

    @Test
    @DisplayName("findCandidatePages falls back gracefully to in-memory matching on exception")
    void testFindCandidatePagesFallbackOnException() {
        when(wikiPageRepository.findSimilarPagesByTitle(anyString(), anyString(), anyDouble(), anyInt()))
                .thenThrow(new RuntimeException("Function SIMILARITY not found (H2 or missing pg_trgm)"));

        WikiPage p1 = WikiPage.builder().id(1L).title("Role-Based Access Control").slug("rbac").build();
        WikiPage p2 = WikiPage.builder().id(2L).title("Unrelated Entity").slug("unrelated").build();

        when(wikiPageRepository.findByWorkspaceId("ws-1")).thenReturn(List.of(p1, p2));

        List<WikiPage> result = mrpPipelineService.findCandidatePages("ws-1", "RBAC", 5);

        assertThat(result).isNotEmpty();
        assertThat(result.get(0).getTitle()).isEqualTo("Role-Based Access Control");
    }

    @Test
    @DisplayName("parseAliasMap extracts aliasMap from planJson wrapper or returns empty")
    void testParseAliasMap() {
        String wrapperJson = """
                {
                  "planItems": [
                    {"title": "JSON Web Token", "slug": "json-web-token", "action": "CREATE"}
                  ],
                  "aliasMap": {
                    "JWT": "json-web-token",
                    "JsonWebToken": "json-web-token"
                  }
                }
                """;

        Map<String, String> aliasMap = mrpPipelineService.parseAliasMap(wrapperJson);
        assertThat(aliasMap).containsEntry("JWT", "json-web-token");
        assertThat(aliasMap).containsEntry("JsonWebToken", "json-web-token");

        // Array json returns empty map gracefully
        String arrayJson = """
                [
                  {"title": "JSON Web Token", "slug": "json-web-token", "action": "CREATE"}
                ]
                """;
        assertThat(mrpPipelineService.parseAliasMap(arrayJson)).isEmpty();
        assertThat(mrpPipelineService.parseAliasMap(null)).isEmpty();
    }

    @Test
    @DisplayName("parsePlanItems parses both wrapper object and direct array")
    void testParsePlanItems() {
        String wrapperJson = """
                {
                  "planItems": [
                    {"title": "Page 1", "slug": "page-1", "action": "CREATE"}
                  ],
                  "aliasMap": {"P1": "page-1"}
                }
                """;

        List<Map<String, Object>> items1 = mrpPipelineService.parsePlanItems(wrapperJson);
        assertThat(items1).hasSize(1);
        assertThat(items1.get(0).get("title")).isEqualTo("Page 1");

        String arrayJson = """
                [
                  {"title": "Page 2", "slug": "page-2", "action": "CREATE"}
                ]
                """;
        List<Map<String, Object>> items2 = mrpPipelineService.parsePlanItems(arrayJson);
        assertThat(items2).hasSize(1);
        assertThat(items2.get(0).get("title")).isEqualTo("Page 2");
    }

    @Test
    @DisplayName("runCoverageCheck uses aliasMap to prevent false-positive coverage gap warnings")
    void testCoverageCheckWithAliasMap() throws Exception {
        SourceCompilationPlan plan = SourceCompilationPlan.builder()
                .id(100L)
                .sourceDocumentId(200L)
                .planJson("""
                        {
                          "planItems": [
                            {"title": "JSON Web Token", "slug": "json-web-token", "action": "CREATE"}
                          ],
                          "aliasMap": {
                            "jwt": "json-web-token"
                          }
                        }
                        """)
                .build();

        // Simulate 4 mentions of "jwt" in chunk extract
        SourceChunkExtract chunk = SourceChunkExtract.builder()
                .sourceDocumentId(200L)
                .chunkIndex(0)
                .status(SourceChunkStatus.DONE)
                .extractJson("""
                        {
                          "entities": [
                            {"name": "jwt", "type": "standard", "description": "Token standard"}
                          ],
                          "concepts": []
                        }
                        """)
                .build();

        when(sourceChunkExtractRepository.findBySourceDocumentIdAndStatus(200L, SourceChunkStatus.DONE))
                .thenReturn(List.of(chunk, chunk, chunk, chunk));

        List<Map<String, Object>> planItems = List.of(
                Map.of("title", "JSON Web Token", "slug", "json-web-token")
        );

        // Invoke private runCoverageCheck via reflection
        Method method = MrpPipelineService.class.getDeclaredMethod("runCoverageCheck", SourceCompilationPlan.class, List.class);
        method.setAccessible(true);
        method.invoke(mrpPipelineService, plan, planItems);

        // Since "jwt" is mapped via aliasMap to "json-web-token" (which is in planItems),
        // no coverage gap warning should be appended to plan.reviewNote
        assertThat(plan.getReviewNote()).isNullOrEmpty();
        verify(sourceCompilationPlanRepository, never()).save(any());
    }
}

