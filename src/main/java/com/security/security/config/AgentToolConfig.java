package com.security.security.config;

import com.security.security.client.MessagingServiceClient;
import com.security.security.entity.WikiPageDraft;
import com.security.security.repository.WikiPageDraftRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import com.fasterxml.jackson.annotation.JsonCreator;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import com.security.security.repository.WikiPageRepository;
import com.security.security.entity.WikiPage;
import com.security.security.entity.enumeration.SecurityClassification;
import com.security.security.entity.enumeration.WikiPageType;
import com.security.security.entity.enumeration.WikiPageDraftStatus;
import com.security.security.service.PermissionUtils;
import com.security.security.service.RAGService;
import com.security.security.service.ScopeNormalizer;
import com.security.security.service.WikiIssueService;
import com.security.security.dto.WikiIssueDTO;
import com.security.security.dtorequest.RAGQueryPayload;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Phase 2 — Agent Tool Registry using @Tool annotation.
 * This class is instantiated per-request in AgentService to hold the current user context.
 */
@Slf4j
public class AgentToolConfig {

    private final VectorStore vectorStore;
    private final MessagingServiceClient messagingClient;
    private final WikiPageRepository wikiPageRepository;
    private final WikiPageDraftRepository wikiPageDraftRepository;
    private final RAGService ragService;
    private final WikiIssueService wikiIssueService;
    private final String userId;
    private final String workspaceId;
    private final RAGQueryPayload.UserPermissionContext permissions;

    public AgentToolConfig(
            VectorStore vectorStore,
            MessagingServiceClient messagingClient,
            WikiPageRepository wikiPageRepository,
            WikiPageDraftRepository wikiPageDraftRepository,
            RAGService ragService,
            WikiIssueService wikiIssueService,
            String userId,
            String workspaceId,
            RAGQueryPayload.UserPermissionContext permissions) {
        this.vectorStore = vectorStore;
        this.messagingClient = messagingClient;
        this.wikiPageRepository = wikiPageRepository;
        this.wikiPageDraftRepository = wikiPageDraftRepository;
        this.ragService = ragService;
        this.wikiIssueService = wikiIssueService;
        this.userId = userId;
        this.workspaceId = workspaceId;
        this.permissions = permissions;
    }

    public record KnowledgeSearchInput(String query) {}
    public record KnowledgeSearchOutput(List<String> results, int count) {}

    @Tool(name = "searchKnowledge", description = "Search the internal knowledge base documents using semantic similarity.")
    public KnowledgeSearchOutput searchKnowledge(
            @ToolParam(description = "Semantic search query for internal knowledge base documents") String query) {
        String safeQuery = query != null ? query : "";
        log.info("[Agent Tool] searchKnowledge: query='{}'", safeQuery);
        List<String> texts = executeVectorSearch(safeQuery, false);
        if (texts.isEmpty()) {
            log.info("[Agent Tool] searchKnowledge: VectorStore returned 0 results, falling back to accessible Wiki DB search for query='{}'", safeQuery);
            texts = searchAccessibleWikiFallback(safeQuery, true);
        }
        return new KnowledgeSearchOutput(texts, texts.size());
    }

    public KnowledgeSearchOutput searchKnowledge(KnowledgeSearchInput input) {
        return searchKnowledge(input != null ? input.query() : "");
    }

    public record SummarizeChatInput(String chatId, int messageCount) {}
    public record SummarizeChatOutput(String summary, int messagesSummarized) {}

    @Tool(name = "summarizeChat", description = "Fetch and summarize the most recent messages from a chat conversation.")
    public SummarizeChatOutput summarizeChat(SummarizeChatInput input) {
        int limit = Math.min(Math.max(input.messageCount(), 10), 100);
        log.info("[Agent Tool] summarizeChat: chatId='{}', limit={}, userId='{}'", input.chatId(), limit, userId);
        List<String> messages = messagingClient.getRecentMessages(input.chatId(), limit, userId);
        if (messages.isEmpty()) {
            return new SummarizeChatOutput("Không có tin nhắn nào trong cuộc trò chuyện này.", 0);
        }
        String joined = String.join("\n", messages);
        return new SummarizeChatOutput(joined, messages.size());
    }

    public record CreateTaskInput(
            String chatId,
            String title,
            String description,
            String deadlineAt,
            List<String> assigneeIds
    ) {}
    public record CreateTaskOutput(boolean success, String taskId, String message) {}

    @Tool(name = "createTask", description = "Create a new task in the current chat conversation. You can optionally specify deadlineAt (ISO 8601 string) and assigneeIds (list of account IDs from getChatInfo).")
    public CreateTaskOutput createTask(CreateTaskInput input) {
        log.info("[Agent Tool] createTask: chatId='{}', title='{}', userId='{}'", input.chatId(), input.title(), userId);
        if (input.chatId() == null || input.chatId().isBlank()) {
            return new CreateTaskOutput(false, null, "Không thể tạo task: không có chatId.");
        }
        Map<String, Object> result = messagingClient.createTask(
                input.chatId(),
                input.title(),
                input.description(),
                input.deadlineAt(),
                input.assigneeIds(),
                userId
        );
        boolean success = (Boolean) result.getOrDefault("success", false);
        String taskId = (String) result.getOrDefault("taskId", "");
        String message = (String) result.getOrDefault("message", "Không thể tạo task.");

        if (success) {
            return new CreateTaskOutput(true, taskId, "✅ Task \"" + input.title() + "\" đã được tạo thành công.");
        }
        return new CreateTaskOutput(false, null, "❌ Không thể tạo task: " + message);
    }

    public record CreatePollInput(
            String chatId,
            String title,
            List<String> options,
            String endsAt
    ) {}
    public record CreatePollOutput(boolean success, String pollId, String message) {}

    @Tool(name = "createPoll", description = "Create a new poll/survey in the current chat room. The poll has a title and a list of options (at least 2 options, up to 10). The parameter 'endsAt' (ISO 8601 string) is strictly optional. Only provide endsAt if the user explicitly requested a specific end time (e.g., 'in 10 minutes', 'until tomorrow'). If the user did not mention any deadline, leave endsAt null or empty so the poll stays open indefinitely. NEVER set endsAt to the current time.")
    public CreatePollOutput createPoll(CreatePollInput input) {
        log.info("[Agent Tool] createPoll: chatId='{}', title='{}', userId='{}'", input.chatId(), input.title(), userId);
        if (input.chatId() == null || input.chatId().isBlank()) {
            return new CreatePollOutput(false, null, "Không thể tạo cuộc bình chọn: không có chatId.");
        }
        if (input.title() == null || input.title().isBlank()) {
            return new CreatePollOutput(false, null, "Không thể tạo cuộc bình chọn: tiêu đề trống.");
        }
        if (input.options() == null || input.options().size() < 2) {
            return new CreatePollOutput(false, null, "Không thể tạo cuộc bình chọn: phải có ít nhất 2 lựa chọn.");
        }

        Map<String, Object> result = messagingClient.createPoll(
                input.chatId(),
                input.title(),
                input.options(),
                input.endsAt(),
                userId
        );
        boolean success = (Boolean) result.getOrDefault("success", false);
        String pollId = (String) result.getOrDefault("pollId", "");
        String message = (String) result.getOrDefault("message", "Không thể tạo cuộc bình chọn.");

        if (success) {
            return new CreatePollOutput(true, pollId, "✅ Cuộc bình chọn \"" + input.title() + "\" đã được tạo thành công.");
        }
        return new CreatePollOutput(false, null, "❌ Không thể tạo cuộc bình chọn: " + message);
    }

    public record GetChatInfoInput(String chatId) {}
    public record GetChatInfoOutput(String name, boolean isGroup, int participantCount) {}

    @Tool(name = "getChatInfo", description = "Get information about the current chat or group.")
    public GetChatInfoOutput getChatInfo(GetChatInfoInput input) {
        log.info("[Agent Tool] getChatInfo: chatId='{}', userId='{}'", input.chatId(), userId);
        Map<String, Object> info = messagingClient.getChatInfo(input.chatId(), userId);
        return new GetChatInfoOutput(
                (String) info.getOrDefault("name", "Unknown"),
                (Boolean) info.getOrDefault("isGroup", false),
                (Integer) info.getOrDefault("participantCount", 0)
        );
    }

    public record SearchWikiInput(String query) {}
    public record SearchWikiOutput(List<String> results) {}

    @Tool(name = "search_wiki", description = "Search the Knowledge Wiki pages by keyword or semantic similarity.")
    public SearchWikiOutput searchWiki(
            @ToolParam(description = "Keyword or semantic query to search Wiki pages") String query) {
        String safeQuery = query != null ? query : "";
        log.info("[Agent Tool] searchWiki: query='{}'", safeQuery);
        List<String> texts = executeVectorSearch(safeQuery, true);
        if (texts.isEmpty()) {
            log.info("[Agent Tool] searchWiki: VectorStore returned 0 results, falling back to accessible WikiPage DB search for query='{}'", safeQuery);
            texts = searchAccessibleWikiFallback(safeQuery, false);
        }
        return new SearchWikiOutput(texts);
    }

    public SearchWikiOutput searchWiki(SearchWikiInput input) {
        return searchWiki(input != null ? input.query() : "");
    }

    public record ReadWikiPageInput(Long id, String slug) {
        @JsonCreator
        public ReadWikiPageInput {}

        public ReadWikiPageInput(Long id) {
            this(id, null);
        }

        public ReadWikiPageInput(String slug) {
            this(null, slug);
        }
    }
    public record ReadWikiPageOutput(String title, String content, String tags) {}

    @Tool(name = "read_wiki_page", description = "Read the full content of a specific Wiki page by slug or numeric ID.")
    public ReadWikiPageOutput readWikiPage(
            @ToolParam(description = "Wiki page slug (e.g. 'source/fitssrc078nckhmrp' or 'index') or exact page title", required = false) String slug,
            @ToolParam(description = "Numeric Wiki page ID", required = false) Long id) {
        log.info("[Agent Tool] readWikiPage: id={}, slug='{}'", id, slug);

        if (id != null) {
            return wikiPageRepository.findById(id)
                    .map(page -> verifyAndReadPage(page, "id=" + id))
                    .orElse(new ReadWikiPageOutput("Not Found", "Không tìm thấy trang wiki với ID này.", ""));
        }

        if (slug != null && !slug.isBlank()) {
            String lookup = slug.trim();
            List<WikiPage> candidates = wikiPageRepository.findSlugCandidates(lookup, this.workspaceId);
            if (!candidates.isEmpty()) {
                return resolveFirstAccessibleCandidate(candidates, "slug=" + lookup);
            }

            List<WikiPage> fallbackCandidates = findFallbackSlugOrTitleCandidates(lookup);
            if (!fallbackCandidates.isEmpty()) {
                return resolveFirstAccessibleCandidate(fallbackCandidates, "slug/title=" + lookup);
            }

            return new ReadWikiPageOutput("Not Found", "Không tìm thấy trang wiki với slug: " + lookup, "");
        }

        return new ReadWikiPageOutput("Invalid Input", "Cần cung cấp slug hoặc id của trang wiki.", "");
    }

    public ReadWikiPageOutput readWikiPage(ReadWikiPageInput input) {
        if (input == null) {
            return new ReadWikiPageOutput("Invalid Input", "Thiếu ID hoặc slug trang wiki cần đọc.", "");
        }
        return readWikiPage(input.slug(), input.id());
    }

    public record ListWikiPagesInput(String workspaceId) {}
    public record ListWikiPagesOutput(List<String> pages) {}

    @Tool(name = "list_wiki_pages", description = "List all available Wiki pages accessible to the user in the workspace.")
    public ListWikiPagesOutput listWikiPages(
            @ToolParam(description = "Optional workspace ID; omit or leave blank to list pages for the current workspace", required = false) String workspaceId) {
        String wsId = (workspaceId != null && !workspaceId.isBlank())
                ? workspaceId.trim()
                : (this.workspaceId != null && !this.workspaceId.isBlank() ? this.workspaceId.trim() : "ALL");
        log.info("[Agent Tool] listWikiPages: requestedWorkspaceId={}, resolvedWorkspaceId={}", workspaceId, wsId);

        List<WikiPage> rawPages;
        if ("ALL".equals(ScopeNormalizer.normalizeWorkspace(wsId))) {
            rawPages = wikiPageRepository.findAll();
        } else {
            Map<Long, WikiPage> uniquePages = new LinkedHashMap<>();
            addAllUniquePages(uniquePages, wikiPageRepository.findByWorkspaceId(wsId));
            for (String globalAlias : List.of("ALL", "GLOBAL", "default-workspace", "workspace-default", "all")) {
                addAllUniquePages(uniquePages, wikiPageRepository.findByWorkspaceId(globalAlias));
            }
            rawPages = new ArrayList<>(uniquePages.values());
        }

        // RBAC: filter pages the current user is allowed to see
        List<String> pages = rawPages.stream()
                .filter(p -> ragService.isPageAccessible(p, permissions, userId))
                .map(p -> String.format("ID: %d | Slug: %s | Title: %s",
                        p.getId(),
                        p.getSlug() != null ? p.getSlug() : "",
                        p.getTitle()))
                .collect(Collectors.toList());
        return new ListWikiPagesOutput(pages);
    }

    public ListWikiPagesOutput listWikiPages(ListWikiPagesInput input) {
        return listWikiPages(input != null ? input.workspaceId() : null);
    }

    private ReadWikiPageOutput resolveFirstAccessibleCandidate(List<WikiPage> candidates, String targetRef) {
        Optional<WikiPage> accessible = candidates.stream()
                .filter(p -> ragService.isPageAccessible(p, permissions, userId))
                .findFirst();
        return accessible
                .map(page -> new ReadWikiPageOutput(page.getTitle(), page.getContent(), page.getTags()))
                .orElseGet(() -> {
                    log.warn("[Agent Tool] readWikiPage: access denied for userId={} on {}", userId, targetRef);
                    return new ReadWikiPageOutput("Access Denied", "Bạn không có quyền xem trang wiki này.", "");
                });
    }

    private List<WikiPage> findFallbackSlugOrTitleCandidates(String lookup) {
        String normalized = lookup.toLowerCase(Locale.ROOT);
        String preferredWs = (this.workspaceId != null && !"ALL".equals(ScopeNormalizer.normalizeWorkspace(this.workspaceId)))
                ? this.workspaceId.trim() : "";
        return wikiPageRepository.findAll().stream()
                .filter(p -> (p.getSlug() != null && p.getSlug().trim().equalsIgnoreCase(normalized))
                        || (p.getTitle() != null && p.getTitle().trim().equalsIgnoreCase(normalized)))
                .sorted(Comparator.comparingInt(p ->
                        (!preferredWs.isEmpty() && preferredWs.equalsIgnoreCase(p.getWorkspaceId())) ? 0 : 1))
                .collect(Collectors.toList());
    }

    private ReadWikiPageOutput verifyAndReadPage(WikiPage page, String targetRef) {
        if (!ragService.isPageAccessible(page, permissions, userId)) {
            log.warn("[Agent Tool] readWikiPage: access denied for userId={} on page {}", userId, targetRef);
            return new ReadWikiPageOutput("Access Denied", "Bạn không có quyền xem trang wiki này.", "");
        }
        return new ReadWikiPageOutput(page.getTitle(), page.getContent(), page.getTags());
    }

    private void addAllUniquePages(Map<Long, WikiPage> target, List<WikiPage> pages) {
        if (pages == null) {
            return;
        }
        for (WikiPage page : pages) {
            if (page != null && page.getId() != null) {
                target.putIfAbsent(page.getId(), page);
            }
        }
    }

    private List<String> executeVectorSearch(String query, boolean wikiOnly) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        try {
            SearchRequest.Builder reqBuilder = SearchRequest.builder()
                    .query(query)
                    .topK(10)
                    .similarityThreshold(0.0);
            applyPermissionFilter(reqBuilder, wikiOnly);
            List<Document> docs = vectorStore.similaritySearch(reqBuilder.build());
            if (docs == null || docs.isEmpty()) {
                return List.of();
            }
            return docs.stream()
                    .filter(this::isVectorDocumentAccessible)
                    .limit(5)
                    .map(doc -> formatVectorDocument(doc, wikiOnly))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.warn("[Agent Tool] Vector search failed (wikiOnly={}): {}", wikiOnly, e.getMessage(), e);
            return List.of();
        }
    }

    private boolean isVectorDocumentAccessible(Document doc) {
        if (doc == null) {
            return false;
        }
        Map<String, Object> metadata = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
        String docWsId = metadata.get("workspaceId") != null ? String.valueOf(metadata.get("workspaceId")) : "ALL";
        String docDeptId = metadata.get("departmentId") != null ? String.valueOf(metadata.get("departmentId")) : "ALL";
        String docAllowedRoles = metadata.get("allowedRoles") != null ? String.valueOf(metadata.get("allowedRoles")) : "ALL";
        SecurityClassification classification = parseClassificationFailClosed(metadata);

        if (!PermissionUtils.isResourceAccessible(docWsId, docDeptId, docAllowedRoles, classification, permissions)) {
            log.warn("[Agent Tool] Blocked unauthorized vector chunk for userId={} (dept={}, allowedRoles={}, ws={})",
                    userId, docDeptId, docAllowedRoles, docWsId);
            return false;
        }

        // Layer-2 live DB check for wiki chunks so post-index role/classification upgrades take effect immediately
        Object rawWikiId = metadata.get("wikiPageId");
        if (rawWikiId != null) {
            try {
                Long wikiId = Long.parseLong(String.valueOf(rawWikiId).trim());
                Optional<WikiPage> livePage = wikiPageRepository.findById(wikiId);
                if (livePage.isPresent() && !ragService.isPageAccessible(livePage.get(), permissions, userId)) {
                    log.warn("[Agent Tool] Blocked stale vector chunk for upgraded WikiPage id={} (userId={})", wikiId, userId);
                    return false;
                }
            } catch (NumberFormatException ignored) {
                // Non-numeric wikiPageId metadata; metadata RBAC check above already ran
            }
        }
        return true;
    }

    private SecurityClassification parseClassificationFailClosed(Map<String, Object> metadata) {
        Object raw = metadata.get("securityClassification");
        if (raw == null) {
            raw = metadata.get("classification");
        }
        if (raw instanceof SecurityClassification sc) {
            return sc;
        }
        if (raw != null) {
            String value = String.valueOf(raw).trim();
            if (!value.isBlank()) {
                try {
                    return SecurityClassification.valueOf(value.toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ignored) {
                    // Fall through to fail-closed INTERNAL
                }
            }
        }
        return SecurityClassification.INTERNAL;
    }

    private void applyPermissionFilter(SearchRequest.Builder reqBuilder, boolean wikiOnly) {
        Filter.Expression permExprAST = ragService.getFilterExpressionAST(permissions, userId);
        if (permExprAST != null) {
            if (wikiOnly) {
                Filter.Expression wikiEq = new Filter.Expression(
                        Filter.ExpressionType.EQ,
                        new Filter.Key("type"),
                        new Filter.Value("wiki")
                );
                reqBuilder.filterExpression(new Filter.Expression(
                        Filter.ExpressionType.AND,
                        wikiEq,
                        new Filter.Group(permExprAST)
                ));
            } else {
                reqBuilder.filterExpression(permExprAST);
            }
            return;
        }

        // Fallback if a test stub provides getFilterExpressionStr without getFilterExpressionAST
        String permExprStr = ragService.getFilterExpressionStr(permissions, userId);
        if (wikiOnly) {
            if (permExprStr != null && !permExprStr.isBlank()) {
                reqBuilder.filterExpression("type == 'wiki' && (" + permExprStr + ")");
            } else {
                reqBuilder.filterExpression(new Filter.Expression(
                        Filter.ExpressionType.EQ,
                        new Filter.Key("type"),
                        new Filter.Value("wiki")
                ));
            }
        } else if (permExprStr != null && !permExprStr.isBlank()) {
            reqBuilder.filterExpression(permExprStr);
        }
    }

    private String formatVectorDocument(Document doc, boolean isWiki) {
        Map<String, Object> metadata = doc.getMetadata() != null ? doc.getMetadata() : Map.of();
        String fileName = String.valueOf(metadata.getOrDefault("fileName", "Document"));
        String slug = metadata.get("slug") != null ? String.valueOf(metadata.get("slug")) : "";
        String wikiPageId = metadata.get("wikiPageId") != null ? String.valueOf(metadata.get("wikiPageId")) : "";

        if (isWiki || !slug.isBlank() || !wikiPageId.isBlank()) {
            return String.format("[ID: %s | Slug: %s | Title: %s]\n%s",
                    wikiPageId.isBlank() ? "?" : wikiPageId,
                    slug,
                    fileName,
                    doc.getText());
        }
        return "[" + fileName + "]\n" + doc.getText();
    }

    private List<String> searchAccessibleWikiFallback(String query, boolean includeFullContent) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String normalizedQuery = query.trim().toLowerCase(Locale.ROOT);
        List<String> tokens = Arrays.stream(normalizedQuery.split("[\\s,.;:!?()\\[\\]/\\-]+"))
                .filter(t -> t.length() >= 2)
                .distinct()
                .collect(Collectors.toList());
        int requiredTokenMatches = tokens.size() <= 2
                ? Math.max(1, tokens.size())
                : Math.max(2, (int) Math.ceil(tokens.size() * 0.5));

        record ScoredPage(WikiPage page, int score) {}

        return wikiPageRepository.findAll().stream()
                .filter(p -> ragService.isPageAccessible(p, permissions, userId))
                .map(p -> {
                    String searchable = (
                            (p.getTitle() != null ? p.getTitle() : "") + " " +
                            (p.getSummary() != null ? p.getSummary() : "") + " " +
                            (p.getTags() != null ? p.getTags() : "") + " " +
                            (p.getContent() != null ? p.getContent() : "")
                    ).toLowerCase(Locale.ROOT);
                    int score = 0;
                    if (searchable.contains(normalizedQuery)) {
                        score = tokens.size() + 10;
                    } else if (!tokens.isEmpty()) {
                        int matched = (int) tokens.stream().filter(searchable::contains).count();
                        if (matched >= requiredTokenMatches) {
                            score = matched;
                        }
                    }
                    return new ScoredPage(p, score);
                })
                .filter(sp -> sp.score() > 0)
                .sorted(Comparator.comparingInt(ScoredPage::score).reversed())
                .limit(5)
                .map(sp -> {
                    WikiPage p = sp.page();
                    String body = includeFullContent
                            ? (p.getContent() != null ? p.getContent() : "")
                            : formatWikiSnippet(p);
                    return String.format("[ID: %d | Slug: %s | Title: %s]\n%s",
                            p.getId(),
                            p.getSlug() != null ? p.getSlug() : "",
                            p.getTitle(),
                            body);
                })
                .collect(Collectors.toList());
    }

    private String formatWikiSnippet(WikiPage page) {
        if (page.getSummary() != null && !page.getSummary().isBlank()) {
            return page.getSummary();
        }
        String content = page.getContent() != null ? page.getContent() : "";
        return content.length() > 500 ? content.substring(0, 500) + "..." : content;
    }

    public record CreateWikiPageInput(String title, String content, String tags, String workspaceId, String note) {}
    public record CreateWikiPageOutput(boolean success, Long draftId, String message) {}

    @Tool(name = "create_wiki_page", description = "Propose a new Knowledge Wiki page. This always creates a PENDING draft that requires admin approval before being published. Never directly publishes content.")
    public CreateWikiPageOutput createWikiPage(CreateWikiPageInput input) {
        log.info("[Agent Tool] createWikiPage (draft): title='{}', userId='{}'", input.title(), userId);
        try {
            String wsId = input.workspaceId() != null && !input.workspaceId().isBlank()
                    ? input.workspaceId()
                    : (this.workspaceId != null && !this.workspaceId.isBlank() ? this.workspaceId : "default-workspace");

            // Generate a slug from title (Unicode-aware slugify)
            String slug = input.title().toLowerCase()
                    .replaceAll("[^\\p{L}\\p{N}\\s-/]", "")
                    .replaceAll("[\\s_]+", "-")
                    .replaceAll("-+", "-")
                    .replaceAll("^-|-$", "")
                    .trim();

            // Create a draft (PENDING) — never publish directly
            WikiPageDraft draft = WikiPageDraft.builder()
                    .title(input.title())
                    .slug(slug)
                    .content(input.content())
                    .tags(input.tags())
                    .workspaceId(wsId)
                    .authorId(userId)
                    .pageType(WikiPageType.CONCEPT)
                    .status(WikiPageDraftStatus.PENDING)
                    .note(input.note() != null ? input.note() : "Đề xuất từ AI Agent")
                    .build();

            WikiPageDraft saved = wikiPageDraftRepository.save(draft);
            return new CreateWikiPageOutput(true, saved.getId(),
                    "Bản thảo wiki \"" + input.title() + "\" đã được gửi chờ Admin phê duyệt (Draft ID: " + saved.getId() + ").");
        } catch (Exception e) {
            log.error("[Agent Tool] createWikiPage draft error", e);
            return new CreateWikiPageOutput(false, null, "Lỗi khi tạo bản thảo wiki: " + e.getMessage());
        }
    }

    public record EditWikiPageInput(Long id, String title, String content, String tags, String note) {}
    public record EditWikiPageOutput(boolean success, Long draftId, String message) {}

    @Tool(name = "edit_wiki_page", description = "Propose an edit to an existing Knowledge Wiki page by its ID. This always creates a PENDING draft for admin review, not a direct edit.")
    public EditWikiPageOutput editWikiPage(EditWikiPageInput input) {
        log.info("[Agent Tool] editWikiPage (draft): id={}, userId='{}'", input.id(), userId);
        return wikiPageRepository.findById(input.id()).map(page -> {
            // RBAC: user must be able to read the page before proposing an edit
            if (!ragService.isPageAccessible(page, permissions, userId)) {
                log.warn("[Agent Tool] editWikiPage: access denied for userId={} on page id={}", userId, input.id());
                return new EditWikiPageOutput(false, null, "Bạn không có quyền chỉnh sửa trang wiki này.");
            }
            try {
                // Build draft based on current page, applying requested changes
                WikiPageDraft draft = WikiPageDraft.builder()
                        .wikiPageId(page.getId())
                        .slug(page.getSlug())
                        .title(input.title() != null ? input.title() : page.getTitle())
                        .content(input.content() != null ? input.content() : page.getContent())
                        .tags(input.tags() != null ? input.tags() : page.getTags())
                        .workspaceId(page.getWorkspaceId())
                        .pageType(page.getPageType())
                        .authorId(userId)
                        .status(WikiPageDraftStatus.PENDING)
                        .baseVersion(page.getVersion())
                        .note(input.note() != null ? input.note() : "Chỉnh sửa đề xuất từ AI Agent")
                        .build();

                WikiPageDraft saved = wikiPageDraftRepository.save(draft);
                return new EditWikiPageOutput(true, saved.getId(),
                        "Bản thảo chỉnh sửa trang \"" + page.getTitle() + "\" đã gửi chờ Admin phê duyệt (Draft ID: " + saved.getId() + ").");
            } catch (Exception e) {
                log.error("[Agent Tool] editWikiPage draft error", e);
                return new EditWikiPageOutput(false, null, "Lỗi khi tạo bản thảo chỉnh sửa: " + e.getMessage());
            }
        }).orElse(new EditWikiPageOutput(false, null, "Không tìm thấy trang wiki với ID: " + input.id()));
    }

    public record ListTasksInput(String chatId) {}
    public record ListTasksOutput(boolean success, List<Map<String, Object>> tasks, String message) {}

    @Tool(name = "listTasks", description = "Get the list of all active plans/tasks in the current chat room.")
    public ListTasksOutput listTasks(ListTasksInput input) {
        log.info("[Agent Tool] listTasks: chatId='{}'", input.chatId());
        if (input.chatId() == null || input.chatId().isBlank()) {
            return new ListTasksOutput(false, List.of(), "Không thể lấy danh sách task: không có chatId.");
        }
        List<Map<String, Object>> tasks = messagingClient.getTasks(input.chatId(), userId);
        return new ListTasksOutput(true, tasks, "Thành công");
    }

    public record UpdateTaskStatusInput(String taskId, String status, String chatId) {}
    public record UpdateTaskStatusOutput(boolean success, String message) {}

    @Tool(name = "updateTaskStatus", description = "Update the status of a specific task. Allowed status values: TODO, IN_PROGRESS, DONE, CANCELLED.")
    public UpdateTaskStatusOutput updateTaskStatus(UpdateTaskStatusInput input) {
        log.info("[Agent Tool] updateTaskStatus: taskId='{}', status='{}', chatId='{}'", input.taskId(), input.status(), input.chatId());
        if (input.taskId() == null || input.taskId().isBlank()) {
            return new UpdateTaskStatusOutput(false, "Không thể cập nhật task: không có taskId.");
        }
        if (input.status() == null || input.status().isBlank()) {
            return new UpdateTaskStatusOutput(false, "Không thể cập nhật task: trạng thái mới trống.");
        }
        Map<String, Object> res = messagingClient.updateTaskStatus(input.taskId(), input.status().toUpperCase(), input.chatId(), userId);
        boolean success = (Boolean) res.getOrDefault("success", false);
        String msg = (String) res.getOrDefault("message", "Lỗi không xác định.");

        return new UpdateTaskStatusOutput(success, msg);
    }

    public record TogglePinMessageInput(String messageId) {}
    public record TogglePinMessageOutput(boolean success, boolean pin, String message) {}

    @Tool(name = "togglePinMessage", description = "Toggle pin state of a specific message (pins if unpinned, unpins if pinned) by its unique messageId.")
    public TogglePinMessageOutput togglePinMessage(TogglePinMessageInput input) {
        log.info("[Agent Tool] togglePinMessage: messageId='{}', userId='{}'", input.messageId(), userId);
        if (input.messageId() == null || input.messageId().isBlank()) {
            return new TogglePinMessageOutput(false, false, "Không thể ghim tin nhắn: không có messageId.");
        }
        Map<String, Object> result = messagingClient.togglePinMessage(input.messageId(), userId);
        boolean success = (Boolean) result.getOrDefault("success", false);
        boolean pin = (Boolean) result.getOrDefault("pin", false);
        String message = (String) result.getOrDefault("message", "Lỗi xử lý.");

        return new TogglePinMessageOutput(success, pin, message);
    }

    public record GetPinnedMessagesInput(String chatId) {}
    public record GetPinnedMessagesOutput(boolean success, List<Map<String, Object>> pinnedMessages, String message) {}

    @Tool(name = "getPinnedMessages", description = "Get list of all pinned/important messages in the current chat room.")
    public GetPinnedMessagesOutput getPinnedMessages(GetPinnedMessagesInput input) {
        log.info("[Agent Tool] getPinnedMessages: chatId='{}'", input.chatId());
        if (input.chatId() == null || input.chatId().isBlank()) {
            return new GetPinnedMessagesOutput(false, List.of(), "Không thể lấy tin nhắn ghim: không có chatId.");
        }
        List<Map<String, Object>> messages = messagingClient.getPinnedMessages(input.chatId(), userId);
        return new GetPinnedMessagesOutput(true, messages, "Thành công");
    }

    public record SearchMessagesInput(String chatId, String query) {}
    public record SearchMessagesOutput(boolean success, List<Map<String, Object>> messages, String message) {}

    @Tool(name = "searchMessages", description = "Search chat history messages in the current chat room by keyword query.")
    public SearchMessagesOutput searchMessages(SearchMessagesInput input) {
        log.info("[Agent Tool] searchMessages: chatId='{}', query='{}'", input.chatId(), input.query());
        if (input.chatId() == null || input.chatId().isBlank()) {
            return new SearchMessagesOutput(false, List.of(), "Không thể tìm kiếm: không có chatId.");
        }
        if (input.query() == null || input.query().isBlank()) {
            return new SearchMessagesOutput(false, List.of(), "Không thể tìm kiếm: từ khóa trống.");
        }
        List<Map<String, Object>> messages = messagingClient.searchMessages(input.chatId(), input.query(), userId);
        return new SearchMessagesOutput(true, messages, "Thành công");
    }

    public record GetWikiIssuesInput(String slug) {}
    public record GetWikiIssuesOutput(List<WikiIssueDTO> issues) {}

    @Tool(name = "get_wiki_issues", description = "Get list of quality issues for a specific wiki page by its slug.")
    public GetWikiIssuesOutput getWikiIssues(GetWikiIssuesInput input) {
        String slug = input != null ? input.slug() : null;
        log.info("[Agent Tool] getWikiIssues: slug='{}'", slug);
        if (slug == null || slug.isBlank()) {
            return new GetWikiIssuesOutput(List.of());
        }
        if (!hasAccessibleWikiSlug(slug)) {
            log.warn("[Agent Tool] getWikiIssues: access denied for userId={} on slug='{}'", userId, slug);
            return new GetWikiIssuesOutput(List.of());
        }
        try {
            List<WikiIssueDTO> issues = wikiIssueService.getIssuesByPage(slug.trim(), workspaceId);
            return new GetWikiIssuesOutput(issues);
        } catch (Exception e) {
            log.error("[Agent Tool] getWikiIssues error", e);
            return new GetWikiIssuesOutput(List.of());
        }
    }

    public record UpdateWikiIssueInput(Long id, String status, String note) {}
    public record UpdateWikiIssueOutput(boolean success, String message) {}

    @Tool(name = "update_wiki_issue", description = "Update the status of a specific wiki quality issue. Allowed status: OPEN, FIXED, IGNORED.")
    public UpdateWikiIssueOutput updateWikiIssue(UpdateWikiIssueInput input) {
        if (input == null || input.id() == null) {
            return new UpdateWikiIssueOutput(false, "Thiếu ID issue cần cập nhật.");
        }
        log.info("[Agent Tool] updateWikiIssue: id={}, status='{}'", input.id(), input.status());
        try {
            Optional<WikiIssueDTO> issueOpt = wikiIssueService.getIssueById(input.id());
            if (issueOpt.isPresent()) {
                String issueSlug = issueOpt.get().getWikiPageSlug();
                if (issueSlug != null && !issueSlug.isBlank() && !hasAccessibleWikiSlug(issueSlug)) {
                    log.warn("[Agent Tool] updateWikiIssue: access denied for userId={} on issueId={} (slug='{}')",
                            userId, input.id(), issueSlug);
                    return new UpdateWikiIssueOutput(false, "Bạn không có quyền cập nhật issue của trang wiki này.");
                }
            }
            com.security.security.dtorequest.UpdateWikiIssueRequest req = new com.security.security.dtorequest.UpdateWikiIssueRequest();
            req.setStatus(input.status());
            req.setResolvedNote(input.note());
            wikiIssueService.updateIssue(input.id(), req, userId);
            return new UpdateWikiIssueOutput(true, "Cập nhật trạng thái issue thành công.");
        } catch (Exception e) {
            log.error("[Agent Tool] updateWikiIssue error", e);
            return new UpdateWikiIssueOutput(false, "Lỗi khi cập nhật issue: " + e.getMessage());
        }
    }

    private boolean hasAccessibleWikiSlug(String slug) {
        String lookup = slug.trim();
        List<WikiPage> candidates = wikiPageRepository.findSlugCandidates(lookup, this.workspaceId);
        if (candidates.isEmpty()) {
            candidates = findFallbackSlugOrTitleCandidates(lookup);
        }
        if (candidates.isEmpty()) {
            return false;
        }
        return candidates.stream().anyMatch(p -> ragService.isPageAccessible(p, permissions, userId));
    }
}
