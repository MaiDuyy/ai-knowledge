package com.security.security.service;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("MrpPipelineService Refine Continuation & Wikilink Injection Tests")
class MrpRefineContinuationAndWikilinkTest {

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
    @DisplayName("continueIfTruncated queries LLM for remainder and stitches content seamlessly")
    void testContinueIfTruncatedSuccess() {
        String partial = "# Architecture\n\nThis is the first half of the architecture documentation...";
        String continuationPiece = "and here is the second half with complete details.";

        when(llmProvider.streamChat(anyString(), anyString(), isNull(), anyString()))
                .thenReturn(Flux.just(continuationPiece));

        String result = mrpPipelineService.continueIfTruncated(
                llmProvider,
                "system prompt",
                "original input context",
                partial,
                2
        );

        assertThat(result).contains(partial);
        assertThat(result).contains(continuationPiece);
    }

    @Test
    @DisplayName("injectWikilinks delegates safely to MarkdownLinkUtils without corrupting headers or code")
    void testInjectWikilinksSafeDelegation() {
        String markdown = """
                # Zero Trust Model

                The Zero Trust Model requires continuous verification.

                ```json
                {"model": "Zero Trust Model"}
                ```
                """;

        String result = mrpPipelineService.injectWikilinks(markdown, Set.of("Zero Trust Model"));

        // Heading must remain unchanged
        assertThat(result).contains("# Zero Trust Model");

        // Code block must remain unchanged
        assertThat(result).contains("{\"model\": \"Zero Trust Model\"}");

        // Paragraph occurrence must be linked
        assertThat(result).contains("[[Zero Trust Model]] requires continuous verification.");
    }
}

