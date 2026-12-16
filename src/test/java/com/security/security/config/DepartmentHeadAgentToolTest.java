package com.security.security.config;

import com.security.security.client.MessagingServiceClient;
import com.security.security.client.WorkspaceServiceClient;
import com.security.security.dtorequest.RAGQueryPayload.DepartmentRole;
import com.security.security.dtorequest.RAGQueryPayload.UserPermissionContext;
import com.security.security.entity.WikiPage;
import com.security.security.entity.enumeration.SecurityClassification;
import com.security.security.entity.enumeration.WikiPageType;
import com.security.security.provider.LlmFactory;
import com.security.security.provider.LlmProvider;
import com.security.security.repository.ConversationRepository;
import com.security.security.repository.WikiPageDraftRepository;
import com.security.security.repository.WikiPageRepository;
import com.security.security.service.RAGService;
import com.security.security.service.WikiIssueService;
import io.nats.client.Connection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorFilterExpressionConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import reactor.core.publisher.Flux;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("Department HEAD Agent Tools & Controller Regression Tests")
class DepartmentHeadAgentToolTest {

    private static final String HR_DEPT_ID = "58a5c365-06a0-4155-b7cc-26aecadaae73";
    private static final String IT_DEPT_ID = "it-dept-0000-0000-0000-000000000001";
    private static final String HEAD_USER_ID = "emp1-0000-0000-0000-000000000000";
    private static final String MEMBER_USER_ID = "emp2-0000-0000-0000-000000000000";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WikiPageRepository wikiPageRepository;

    @Autowired
    private WikiPageDraftRepository wikiPageDraftRepository;

    @Autowired
    private ConversationRepository conversationRepository;

    @Autowired
    private RAGService ragService;

    @Autowired
    private WikiIssueService wikiIssueService;

    @MockitoBean
    private VectorStore vectorStore;

    @MockitoBean
    private WorkspaceServiceClient workspaceServiceClient;

    @MockitoBean
    private MessagingServiceClient messagingServiceClient;

    @MockitoBean
    private Connection natsConnection;

    @MockitoBean
    private LlmFactory llmFactory;

    private WikiPage hrHeadPage;
    private WikiPage hrScopedHeadPage;
    private WikiPage itRestrictedPage;

    @BeforeEach
    void setUp() {
        wikiPageDraftRepository.deleteAll();
        wikiPageRepository.deleteAll();
        conversationRepository.deleteAll();

        hrHeadPage = wikiPageRepository.save(WikiPage.builder()
                .title("Quy chế Trưởng phòng Nhân sự HR")
                .slug("hr-head-policy")
                .summary("Tài liệu nội bộ dành riêng cho trưởng phòng HR về đánh giá và tuyển dụng.")
                .content("# Quy chế Trưởng phòng HR\nChỉ trưởng phòng HR được xem mức lương điều chỉnh.")
                .tags("HR, HEAD, FIT_SSRC_078")
                .workspaceId("ALL")
                .departmentId(HR_DEPT_ID)
                .allowedRoles("HEAD")
                .securityClassification(SecurityClassification.INTERNAL)
                .pageType(WikiPageType.ENTITY)
                .build());

        hrScopedHeadPage = wikiPageRepository.save(WikiPage.builder()
                .title("Kế hoạch ngân sách HR")
                .slug("hr-budget-plan")
                .summary("Ngân sách phòng HR theo workspace riêng.")
                .content("Chi tiết ngân sách quý 4 cho phòng HR.")
                .tags("HR, budget")
                .workspaceId("ws-hr-dedicated")
                .departmentId(HR_DEPT_ID)
                .allowedRoles("HEAD")
                .securityClassification(SecurityClassification.INTERNAL)
                .pageType(WikiPageType.TOPIC)
                .build());

        itRestrictedPage = wikiPageRepository.save(WikiPage.builder()
                .title("Hệ thống khóa bảo mật IT")
                .slug("it-secret-keys")
                .summary("Khóa production của phòng IT")
                .content("Secret IT key material")
                .workspaceId("ws-it")
                .departmentId(IT_DEPT_ID)
                .allowedRoles("HEAD")
                .securityClassification(SecurityClassification.RESTRICTED)
                .pageType(WikiPageType.ENTITY)
                .build());

        when(workspaceServiceClient.getUserDepartments(HEAD_USER_ID))
                .thenReturn(List.of(new DepartmentRole(HR_DEPT_ID, "HEAD")));
        when(workspaceServiceClient.getDepartment(HR_DEPT_ID, HEAD_USER_ID))
                .thenReturn(Map.of("id", HR_DEPT_ID, "name", "HR"));
    }

    @AfterEach
    void tearDown() {
        wikiPageDraftRepository.deleteAll();
        wikiPageRepository.deleteAll();
        conversationRepository.deleteAll();
    }

    @Test
    @DisplayName("AgentController resolves HEAD role when x-user-departments is empty and injects HR HEAD context")
    void agentChatResolvesHeadFromEmptyHeaderAndNormalizesDefaultWorkspace() throws Exception {
        LlmProvider mockProvider = mock(LlmProvider.class);
        when(llmFactory.getProvider(any())).thenReturn(mockProvider);
        when(mockProvider.streamChat(anyString(), anyString(), any(AgentToolConfig.class), anyString()))
                .thenReturn(Flux.just("OK"));

        mockMvc.perform(post("/agent/chat")
                        .header("x-internal-gateway-key", "test-gateway-key")
                        .header("x-user-id", HEAD_USER_ID)
                        .header("x-user-role", "WORKSPACE_MEMBER")
                        .header("x-user-roles", "[\"WORKSPACE_MEMBER\"]")
                        .header("x-user-departments", "[]")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "message": "Tìm tài liệu của phòng ban tôi",
                                  "chatId": "wiki-chat-test",
                                  "workspaceId": "default-workspace"
                                }
                                """))
                .andExpect(request().asyncStarted());

        ArgumentCaptor<String> systemPromptCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<AgentToolConfig> toolsCaptor = ArgumentCaptor.forClass(AgentToolConfig.class);
        verify(mockProvider).streamChat(
                systemPromptCaptor.capture(),
                anyString(),
                toolsCaptor.capture(),
                anyString()
        );

        String injectedPrompt = systemPromptCaptor.getValue();
        assertThat(injectedPrompt).contains("WorkspaceId hiện tại: ALL");
        assertThat(injectedPrompt).contains("Phòng ban hiện tại: HR");
        assertThat(injectedPrompt).contains("Phòng ban & vai trò của người dùng: HR (HEAD)");

        // All 4 tools obtained via Spring AI ToolCallbacks expose flat schemas (no "input" wrapper)
        AgentToolConfig tools = toolsCaptor.getValue();
        Map<String, ToolCallback> byName = toolMap(tools);

        for (String toolName : List.of("searchKnowledge", "search_wiki", "read_wiki_page", "list_wiki_pages")) {
            String schema = byName.get(toolName).getToolDefinition().inputSchema();
            assertThat(schema).doesNotContain("\"input\"");
        }

        String listJson = byName.get("list_wiki_pages").call("{\"workspaceId\":\"default-workspace\"}");
        assertThat(listJson).contains("hr-head-policy");
        assertThat(listJson).contains("hr-budget-plan");
        assertThat(listJson).doesNotContain("it-secret-keys");

        String readSchema = byName.get("read_wiki_page").getToolDefinition().inputSchema();
        assertThat(readSchema).contains("\"slug\"").contains("\"id\"");
        assertThat(readSchema).doesNotContain("\"required\" : [ \"slug\", \"id\" ]");

        String readBySlugJson = byName.get("read_wiki_page").call("{\"slug\":\"hr-head-policy\"}");
        assertThat(readBySlugJson).contains("Quy chế Trưởng phòng Nhân sự HR");
        assertThat(readBySlugJson).contains("Chỉ trưởng phòng HR được xem mức lương điều chỉnh.");

        // Case-insensitive slug and page title fallback still respect RBAC
        String readByUpperSlug = byName.get("read_wiki_page").call("{\"slug\":\"HR-HEAD-POLICY\"}");
        assertThat(readByUpperSlug).contains("Chỉ trưởng phòng HR được xem mức lương điều chỉnh.");

        String readByTitle = byName.get("read_wiki_page").call("{\"slug\":\"Quy chế Trưởng phòng Nhân sự HR\"}");
        assertThat(readByTitle).contains("Chỉ trưởng phòng HR được xem mức lương điều chỉnh.");
    }

    @Test
    @DisplayName("HEAD executes searchKnowledge, search_wiki, list_wiki_pages, and read_wiki_page cleanly while MEMBER stays restricted")
    void headToolsRetrieveDepartmentHeadDocsViaVectorAstAndFallback() {
        UserPermissionContext headCtx = UserPermissionContext.builder()
                .workspaceId("ALL")
                .roles(List.of("WORKSPACE_MEMBER"))
                .userDepartments(List.of(new DepartmentRole(HR_DEPT_ID, "HEAD")))
                .build();

        UserPermissionContext memberCtx = UserPermissionContext.builder()
                .workspaceId("ALL")
                .roles(List.of("WORKSPACE_MEMBER"))
                .userDepartments(List.of(new DepartmentRole(HR_DEPT_ID, "MEMBER")))
                .build();

        Document vectorDocHit = new Document(
                "Nội dung tài liệu FIT_SSRC_078_NCKH_MRP dành cho trưởng phòng HR.",
                Map.of(
                        "fileName", "FIT_SSRC_078_NCKH_MRP.pdf",
                        "documentId", "312",
                        "departmentId", HR_DEPT_ID,
                        "allowedRoles", "HEAD",
                        "workspaceId", "ALL",
                        "classification", "INTERNAL"
                )
        );
        Document vectorWikiHit = new Document(
                "Tóm tắt GitHub cho trưởng phòng HR.",
                Map.of(
                        "type", "wiki",
                        "wikiPageId", String.valueOf(hrHeadPage.getId()),
                        "slug", hrHeadPage.getSlug(),
                        "fileName", hrHeadPage.getTitle(),
                        "departmentId", HR_DEPT_ID,
                        "allowedRoles", "HEAD",
                        "workspaceId", "ALL"
                )
        );

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(vectorDocHit))
                .thenReturn(List.of(vectorWikiHit))
                .thenThrow(new IllegalStateException("Simulated vector failure"));

        AgentToolConfig headTools = new AgentToolConfig(
                vectorStore, messagingServiceClient, wikiPageRepository,
                wikiPageDraftRepository, ragService, wikiIssueService,
                HEAD_USER_ID, "ALL", headCtx
        );

        Map<String, ToolCallback> headCallbacks = toolMap(headTools);

        // 1. RAG Search (searchKnowledge): converts Filter.Expression cleanly to PgVector SQL & returns file hit
        String ragRes = headCallbacks.get("searchKnowledge").call("{\"query\":\"FIT_SSRC_078 NCKH HR\"}");
        assertThat(ragRes).contains("FIT_SSRC_078_NCKH_MRP.pdf");

        // 2. Wiki Search (search_wiki): returns [ID | Slug | Title] from vector hit
        String wikiSearchRes = headCallbacks.get("search_wiki").call("{\"query\":\"GitHub HR\"}");
        assertThat(wikiSearchRes).contains("Slug: " + hrHeadPage.getSlug());
        assertThat(wikiSearchRes).contains("ID: " + hrHeadPage.getId());

        // Inspect captured Filter.Expression ASTs passed to VectorStore and verify PgVector SQL conversion
        ArgumentCaptor<SearchRequest> reqCaptor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore, org.mockito.Mockito.times(2)).similaritySearch(reqCaptor.capture());
        PgVectorFilterExpressionConverter converter = new PgVectorFilterExpressionConverter();

        SearchRequest ragReq = reqCaptor.getAllValues().get(0);
        assertThat(ragReq.getFilterExpression()).isNotNull();
        String ragSql = converter.convertExpression(ragReq.getFilterExpression());
        assertThat(ragSql).contains(HR_DEPT_ID);
        assertThat(ragSql).doesNotContain("allowedRoles != 'HEAD'");

        SearchRequest wikiReq = reqCaptor.getAllValues().get(1);
        assertThat(wikiReq.getFilterExpression()).isNotNull();
        String wikiSql = converter.convertExpression(wikiReq.getFilterExpression());
        assertThat(wikiSql).contains("\"type\" == \"wiki\"");
        assertThat(wikiSql).contains(HR_DEPT_ID);

        // 3. Fallback resilience when VectorStore throws: tokenized keyword search still retrieves HEAD doc
        String fallbackSearchRes = headCallbacks.get("search_wiki").call("{\"query\":\"quy chế trưởng phòng HR\"}");
        assertThat(fallbackSearchRes).contains("hr-head-policy");
        assertThat(fallbackSearchRes).doesNotContain("it-secret-keys");

        // 4. Wiki Read: works by BOTH flat slug and numeric ID for HEAD
        String readSlug = headCallbacks.get("read_wiki_page").call("{\"slug\":\"hr-head-policy\"}");
        assertThat(readSlug).contains("Chỉ trưởng phòng HR được xem mức lương điều chỉnh.");

        String readId = headCallbacks.get("read_wiki_page").call("{\"id\":" + hrScopedHeadPage.getId() + "}");
        assertThat(readId).contains("Chi tiết ngân sách quý 4 cho phòng HR.");

        // 5. MEMBER cannot bypass RBAC on HEAD-only slug, title fallback, or list_wiki_pages
        AgentToolConfig memberTools = new AgentToolConfig(
                vectorStore, messagingServiceClient, wikiPageRepository,
                wikiPageDraftRepository, ragService, wikiIssueService,
                MEMBER_USER_ID, "default-workspace", memberCtx
        );
        Map<String, ToolCallback> memberCallbacks = toolMap(memberTools);

        String deniedRead = memberCallbacks.get("read_wiki_page").call("{\"slug\":\"hr-head-policy\"}");
        assertThat(deniedRead).contains("Access Denied");

        String deniedTitleFallback = memberCallbacks.get("read_wiki_page").call("{\"slug\":\"Quy chế Trưởng phòng Nhân sự HR\"}");
        assertThat(deniedTitleFallback).contains("Access Denied");

        String memberList = memberCallbacks.get("list_wiki_pages").call("{\"workspaceId\":\"default-workspace\"}");
        assertThat(memberList).doesNotContain("hr-head-policy");
        assertThat(memberList).doesNotContain("hr-budget-plan");
        assertThat(memberList).doesNotContain("it-secret-keys");

        // 6. Layer-1 PgVector JSONPath MUST group OR clauses so MEMBER cannot short-circuit on workspaceId == ALL
        String memberPgSql = converter.convertExpression(ragService.getFilterExpressionAST(memberCtx, MEMBER_USER_ID));
        assertThat(memberPgSql).contains("($.\"workspaceId\" == \"ALL\" || $.\"workspaceId\" == \"GLOBAL\") && ($.\"departmentId\" == \"ALL\" || $.\"departmentId\" == \"GLOBAL\")");
        assertThat(memberPgSql).contains("$.\"allowedRoles\" != \"HEAD\"");

        // 7. Layer-2 Defense-in-Depth: even if VectorStore leaks a HEAD chunk or stale-metadata chunk, MEMBER sees 0 results
        Document staleUpgradedWikiChunk = new Document(
                "Leaked stale chunk for HEAD-only wiki page.",
                Map.of(
                        "type", "wiki",
                        "wikiPageId", String.valueOf(hrHeadPage.getId()),
                        "slug", hrHeadPage.getSlug(),
                        "fileName", hrHeadPage.getTitle(),
                        "departmentId", HR_DEPT_ID,
                        "allowedRoles", "ALL",
                        "workspaceId", "ALL",
                        "classification", "INTERNAL"
                )
        );
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(vectorDocHit, vectorWikiHit, staleUpgradedWikiChunk));

        String memberRagRes = memberCallbacks.get("searchKnowledge").call("{\"query\":\"FIT_SSRC_078 NCKH\"}");
        assertThat(memberRagRes).doesNotContain("FIT_SSRC_078_NCKH_MRP.pdf");
        assertThat(memberRagRes).doesNotContain("hr-head-policy");
        assertThat(memberRagRes).doesNotContain("Leaked stale chunk");

        String memberWikiSearchRes = memberCallbacks.get("search_wiki").call("{\"query\":\"Quy chế Trưởng phòng\"}");
        assertThat(memberWikiSearchRes).doesNotContain("hr-head-policy");
        assertThat(memberWikiSearchRes).doesNotContain("Leaked stale chunk");

        // 8. Wiki issue tools also enforce page RBAC for MEMBER
        var deniedIssues = memberTools.getWikiIssues(new AgentToolConfig.GetWikiIssuesInput("hr-head-policy"));
        assertThat(deniedIssues.issues()).isEmpty();
    }

    private Map<String, ToolCallback> toolMap(AgentToolConfig tools) {
        return Arrays.stream(ToolCallbacks.from(tools))
                .collect(java.util.stream.Collectors.toMap(
                        tc -> tc.getToolDefinition().name(),
                        tc -> tc
                ));
    }
}
