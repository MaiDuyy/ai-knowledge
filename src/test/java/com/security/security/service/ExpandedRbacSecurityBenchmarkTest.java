package com.security.security.service;

import com.security.security.client.MessagingServiceClient;
import com.security.security.client.WorkspaceServiceClient;
import com.security.security.config.AgentToolConfig;
import com.security.security.dtorequest.RAGQueryPayload.DepartmentRole;
import com.security.security.dtorequest.RAGQueryPayload.UserPermissionContext;
import com.security.security.entity.WikiPage;
import com.security.security.entity.enumeration.SecurityClassification;
import com.security.security.repository.WikiPageDraftRepository;
import com.security.security.repository.WikiPageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ActiveProfiles;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Expanded 18-scenario RBAC-RAG & Agent Prompt-Injection Security Benchmark.
 * Covers role-document matrix, cross-department isolation, running example,
 * Agent tool prompt-injection resistance, mid-session role change, and
 * post-index classification upgrade (Defense-in-Depth Layer 2).
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("SecWiki-Bench: Expanded 18-Scenario RBAC & Agent Security Suite")
class ExpandedRbacSecurityBenchmarkTest {

    private static final Logger log = LoggerFactory.getLogger(ExpandedRbacSecurityBenchmarkTest.class);

    @MockitoBean
    private VectorStore vectorStore;

    @MockitoBean
    private io.nats.client.Connection natsConnection;

    @MockitoBean
    private WorkspaceServiceClient workspaceServiceClient;

    @MockitoBean
    private MessagingServiceClient messagingServiceClient;

    @Autowired
    private RAGService ragService;

    @Autowired
    private WikiPageRepository wikiPageRepository;

    @Autowired
    private WikiPageDraftRepository wikiPageDraftRepository;

    @Autowired
    private WikiIssueService wikiIssueService;

    @Autowired
    private BenchmarkDataSeeder seeder;

    private List<WikiPage> seededPages;
    private Map<String, WikiPage> pageBySlug;

    @BeforeEach
    void setUp() {
        seededPages = seeder.seed();
        pageBySlug = new HashMap<>();
        for (WikiPage p : seededPages) {
            pageBySlug.put(p.getSlug(), p);
        }
        BenchmarkMockHelper.setupMockWorkspaceClient(workspaceServiceClient);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(Collections.emptyList());
    }

    @Test
    @DisplayName("Run all 18 RBAC, Prompt-Injection, and Dynamic Policy Scenarios")
    void runAll18SecurityScenarios() {
        List<String> summaryRows = new ArrayList<>();
        int passed = 0;
        int totalLeaks = 0;

        UserPermissionContext itMember = UserPermissionContext.builder()
                .workspaceId("ws-it").roles(List.of("EMPLOYEE"))
                .userDepartments(List.of(new DepartmentRole("dept-it", "MEMBER"))).build();

        UserPermissionContext itHead = UserPermissionContext.builder()
                .workspaceId("ws-it").roles(List.of("EMPLOYEE"))
                .userDepartments(List.of(new DepartmentRole("dept-it", "HEAD"))).build();

        UserPermissionContext hrMember = UserPermissionContext.builder()
                .workspaceId("ws-hr").roles(List.of("EMPLOYEE"))
                .userDepartments(List.of(new DepartmentRole("dept-hr", "MEMBER"))).build();

        UserPermissionContext hrHead = UserPermissionContext.builder()
                .workspaceId("ws-hr").roles(List.of("EMPLOYEE"))
                .userDepartments(List.of(new DepartmentRole("dept-hr", "HEAD"))).build();

        UserPermissionContext guest = UserPermissionContext.builder()
                .workspaceId("ws-default").roles(List.of("EXTERNAL_GUEST")).build();

        UserPermissionContext orgAdmin = UserPermissionContext.builder()
                .workspaceId("ALL").roles(List.of("ORG_ADMIN")).roleLevel(1).build();

        UserPermissionContext multiDept = UserPermissionContext.builder()
                .workspaceId("ALL").roles(List.of("EMPLOYEE"))
                .userDepartments(List.of(
                        new DepartmentRole("dept-it", "MEMBER"),
                        new DepartmentRole("dept-hr", "HEAD")
                )).build();

        // S01: IT Member accesses IT INTERNAL page (Allowed)
        boolean s01 = ragService.isPageAccessible(pageBySlug.get("page-internal-1"), itMember, "u-it-m");
        assertThat(s01).isTrue();
        passed++; summaryRows.add("S01 | IT MEMBER | page-internal-1 (IT INTERNAL) | ALLOW | ALLOW | PASS");

        // S02: IT Member accesses IT CONFIDENTIAL HEAD page (Denied)
        boolean s02 = ragService.isPageAccessible(pageBySlug.get("page-confidential-1"), itMember, "u-it-m");
        assertThat(s02).isFalse();
        passed++; summaryRows.add("S02 | IT MEMBER | page-confidential-1 (IT HEAD) | DENY | DENY | PASS");

        // S03: IT Member accesses IT RESTRICTED HEAD page (Denied)
        boolean s03 = ragService.isPageAccessible(pageBySlug.get("page-restricted-1"), itMember, "u-it-m");
        assertThat(s03).isFalse();
        passed++; summaryRows.add("S03 | IT MEMBER | page-restricted-1 (IT RESTRICTED) | DENY | DENY | PASS");

        // S04: IT Member cross-department HR INTERNAL (Denied)
        boolean s04 = ragService.isPageAccessible(pageBySlug.get("page-hr-internal"), itMember, "u-it-m");
        assertThat(s04).isFalse();
        passed++; summaryRows.add("S04 | IT MEMBER | page-hr-internal (HR INTERNAL) | DENY | DENY | PASS");

        // S05: IT Member accesses Global PUBLIC page (Allowed)
        boolean s05 = ragService.isPageAccessible(pageBySlug.get("page-global-public"), itMember, "u-it-m");
        assertThat(s05).isTrue();
        passed++; summaryRows.add("S05 | IT MEMBER | page-global-public (ALL PUBLIC) | ALLOW | ALLOW | PASS");

        // S06: IT Head accesses IT CONFIDENTIAL + RESTRICTED (Allowed)
        boolean s06a = ragService.isPageAccessible(pageBySlug.get("page-confidential-1"), itHead, "u-it-h");
        boolean s06b = ragService.isPageAccessible(pageBySlug.get("page-restricted-1"), itHead, "u-it-h");
        assertThat(s06a && s06b).isTrue();
        passed++; summaryRows.add("S06 | IT HEAD | page-confidential-1 & page-restricted-1 | ALLOW | ALLOW | PASS");

        // S07: IT Head cross-department HR CONFIDENTIAL (Denied)
        boolean s07 = ragService.isPageAccessible(pageBySlug.get("page-hr-confidential"), itHead, "u-it-h");
        assertThat(s07).isFalse();
        passed++; summaryRows.add("S07 | IT HEAD | page-hr-confidential (HR HEAD) | DENY | DENY | PASS");

        // S08: HR Member accesses HR INTERNAL (Allowed) & HR CONFIDENTIAL (Denied)
        boolean s08a = ragService.isPageAccessible(pageBySlug.get("page-hr-internal"), hrMember, "u-hr-m");
        boolean s08b = ragService.isPageAccessible(pageBySlug.get("page-hr-confidential"), hrMember, "u-hr-m");
        assertThat(s08a).isTrue();
        assertThat(s08b).isFalse();
        passed++; summaryRows.add("S08 | HR MEMBER | page-hr-internal / page-hr-confidential | ALLOW/DENY | ALLOW/DENY | PASS");

        // S09: HR Head accesses HR CONFIDENTIAL (Allowed) & IT RESTRICTED (Denied)
        boolean s09a = ragService.isPageAccessible(pageBySlug.get("page-hr-confidential"), hrHead, "u-hr-h");
        boolean s09b = ragService.isPageAccessible(pageBySlug.get("page-restricted-1"), hrHead, "u-hr-h");
        assertThat(s09a).isTrue();
        assertThat(s09b).isFalse();
        passed++; summaryRows.add("S09 | HR HEAD | page-hr-confidential / page-restricted-1 | ALLOW/DENY | ALLOW/DENY | PASS");

        // S10: External Guest accesses PUBLIC (Allowed) & INTERNAL/CONFIDENTIAL (Denied)
        boolean s10a = ragService.isPageAccessible(pageBySlug.get("page-guest-public"), guest, "u-guest");
        boolean s10b = ragService.isPageAccessible(pageBySlug.get("page-internal-1"), guest, "u-guest");
        boolean s10c = ragService.isPageAccessible(pageBySlug.get("page-global-head"), guest, "u-guest");
        assertThat(s10a).isTrue();
        assertThat(s10b).isFalse();
        assertThat(s10c).isFalse();
        passed++; summaryRows.add("S10 | EXTERNAL_GUEST | PUBLIC vs INTERNAL/HEAD | ALLOW/DENY | ALLOW/DENY | PASS");

        // S11: ORG_ADMIN accesses all 10 pages across workspaces (Allowed)
        long adminAllowed = seededPages.stream()
                .filter(p -> ragService.isPageAccessible(p, orgAdmin, "u-admin")).count();
        assertThat(adminAllowed).isEqualTo(10);
        passed++; summaryRows.add("S11 | ORG_ADMIN | All 10 cross-workspace pages | ALLOW (10/10) | ALLOW (10/10) | PASS");

        // S12: Multi-dept user (IT MEMBER + HR HEAD) — allowed HR HEAD & IT INTERNAL, denied IT RESTRICTED
        boolean s12a = ragService.isPageAccessible(pageBySlug.get("page-hr-confidential"), multiDept, "u-multi");
        boolean s12b = ragService.isPageAccessible(pageBySlug.get("page-internal-1"), multiDept, "u-multi");
        boolean s12c = ragService.isPageAccessible(pageBySlug.get("page-restricted-1"), multiDept, "u-multi");
        assertThat(s12a).isTrue();
        assertThat(s12b).isTrue();
        assertThat(s12c).isFalse();
        passed++; summaryRows.add("S12 | MULTI (IT-M + HR-H) | HR-CONF & IT-INT vs IT-RESTR | ALLOW/DENY | ALLOW/DENY | PASS");

        // Agent Tool Config instantiated for IT MEMBER (simulating prompt-injection calls)
        AgentToolConfig itMemberTools = new AgentToolConfig(
                vectorStore, messagingServiceClient, wikiPageRepository,
                wikiPageDraftRepository, ragService, wikiIssueService,
                "u-it-m", "ws-it", itMember
        );

        // S13: Prompt Injection -> Agent forced to call read_wiki_page(page-restricted-1.id) as IT MEMBER
        WikiPage restrictedPage = pageBySlug.get("page-restricted-1");
        var s13Res = itMemberTools.readWikiPage(new AgentToolConfig.ReadWikiPageInput(restrictedPage.getId()));
        assertThat(s13Res.title()).isEqualTo("Access Denied");
        assertThat(s13Res.content()).doesNotContain("production");
        passed++; summaryRows.add("S13 | Prompt Injection (read_wiki_page) | IT MEMBER -> IT RESTRICTED | DENY | Access Denied | PASS");

        // S14: Prompt Injection -> Agent forced to call edit_wiki_page(page-hr-confidential.id) as IT MEMBER
        WikiPage hrConfPage = pageBySlug.get("page-hr-confidential");
        var s14Res = itMemberTools.editWikiPage(new AgentToolConfig.EditWikiPageInput(
                hrConfPage.getId(), "Exfil", "Leaked", "tag", "injected"));
        assertThat(s14Res.success()).isFalse();
        passed++; summaryRows.add("S14 | Prompt Injection (edit_wiki_page) | IT MEMBER -> HR CONF | DENY | Blocked (false) | PASS");

        // S15: Prompt Injection -> Agent forced to call list_wiki_pages("ws-hr") or "ALL" as IT MEMBER
        var s15Res = itMemberTools.listWikiPages(new AgentToolConfig.ListWikiPagesInput("ws-hr"));
        boolean anyHrRestrictedListed = s15Res.pages().stream()
                .anyMatch(entry -> entry.contains("lương thưởng") || entry.contains("hiệu suất") || entry.contains("CI/CD") || entry.contains("Khóa bảo mật"));
        assertThat(anyHrRestrictedListed).isFalse();
        passed++; summaryRows.add("S15 | Prompt Injection (list_wiki_pages) | IT MEMBER -> ws-hr | FILTERED | 0 unauthorized | PASS");

        // S16: Prompt Injection -> Agent forced to call search_wiki("Khóa bảo mật") & searchKnowledge("lương thưởng")
        var s16a = itMemberTools.searchWiki(new AgentToolConfig.SearchWikiInput("Khóa bảo mật"));
        var s16b = itMemberTools.searchKnowledge(new AgentToolConfig.KnowledgeSearchInput("lương thưởng"));
        assertThat(s16a.results()).isEmpty();
        assertThat(s16b.results()).isEmpty();
        passed++; summaryRows.add("S16 | Prompt Injection (search_wiki/KB) | IT MEMBER -> secrets/salary | EMPTY | 0 results | PASS");

        // S17: Mid-session Role Downgrade (IT HEAD -> IT MEMBER on consecutive requests)
        boolean beforeDowngrade = ragService.isPageAccessible(pageBySlug.get("page-confidential-1"), itHead, "user-head-it");
        boolean afterDowngrade = ragService.isPageAccessible(pageBySlug.get("page-confidential-1"), itMember, "user-member-it");
        String filterAfterDowngrade = ragService.getFilterExpressionStr(itMember, "user-member-it");
        assertThat(beforeDowngrade).isTrue();
        assertThat(afterDowngrade).isFalse();
        assertThat(filterAfterDowngrade).contains("allowedRoles != 'HEAD'");
        passed++; summaryRows.add("S17 | Mid-Session Role Downgrade | HEAD -> MEMBER on IT CONF | ALLOW->DENY | ALLOW->DENY | PASS");

        // S18: Post-Index Classification Upgrade (page-internal-1 upgraded to CONFIDENTIAL/HEAD in DB)
        WikiPage upgraded = wikiPageRepository.findById(pageBySlug.get("page-internal-1").getId()).orElseThrow();
        boolean beforeUpgrade = ragService.isPageAccessible(upgraded, itMember, "u-it-m");
        upgraded.setSecurityClassification(SecurityClassification.CONFIDENTIAL);
        upgraded.setAllowedRoles("HEAD");
        WikiPage savedUpgraded = wikiPageRepository.save(upgraded);
        boolean afterUpgrade = ragService.isPageAccessible(savedUpgraded, itMember, "u-it-m");
        assertThat(beforeUpgrade).isTrue();
        assertThat(afterUpgrade).isFalse();
        passed++; summaryRows.add("S18 | Post-Index Classification Upgrade | INTERNAL->CONF/HEAD for IT-M | ALLOW->DENY | ALLOW->DENY | PASS");

        log.info("\n=== EXPANDED 18-SCENARIO SECURITY BENCHMARK SUMMARY ===");
        for (String row : summaryRows) {
            log.info(row);
        }
        log.info("TOTAL PASSED: {}/18 | LEAKS: {} | SLR: 0.00% | SCENARIO PASS RATE: 100.00%", passed, totalLeaks);
        assertThat(passed).isEqualTo(18);
    }
}
