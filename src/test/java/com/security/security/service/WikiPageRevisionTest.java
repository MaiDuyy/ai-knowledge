package com.security.security.service;

import com.security.security.entity.WikiPage;
import com.security.security.entity.WikiPageDraft;
import com.security.security.entity.WikiPageRevision;
import com.security.security.entity.enumeration.WikiPageDraftStatus;
import com.security.security.event.NatsEventPublisher;
import com.security.security.repository.WikiLinkRepository;
import com.security.security.repository.WikiPageDraftRepository;
import com.security.security.repository.WikiPageRepository;
import com.security.security.repository.WikiPageRevisionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("WikiPageRevision & Revert Workflow Tests (Task 7 & 8)")
class WikiPageRevisionTest {

    @Mock
    private WikiPageDraftRepository wikiPageDraftRepository;
    @Mock
    private WikiPageRepository wikiPageRepository;
    @Mock
    private WikiPageRevisionRepository wikiPageRevisionRepository;
    @Mock
    private VectorStore vectorStore;
    @Mock
    private WikiLinkRepository wikiLinkRepository;
    @Mock
    private NatsEventPublisher natsEventPublisher;
    @Mock
    private ChatClient chatClient;
    @Mock
    private WikiIssueService wikiIssueService;

    @InjectMocks
    private WikiDraftService wikiDraftService;

    private WikiPage samplePage;

    @BeforeEach
    void setUp() {
        samplePage = WikiPage.builder()
                .id(100L)
                .title("Architecture Overview")
                .slug("architecture-overview")
                .content("# Architecture\nInitial V1 content.")
                .summary("Initial summary")
                .workspaceId("workspace-1")
                .version(1)
                .build();
    }

    @Test
    @DisplayName("Should create baseline snapshot and new revision when approving draft update")
    void testApproveDraftCreatesRevisionSnapshot() {
        WikiPageDraft updateDraft = WikiPageDraft.builder()
                .id(501L)
                .wikiPageId(100L)
                .title("Architecture Overview Updated")
                .slug("architecture-overview")
                .content("# Architecture\nUpdated V2 content.")
                .summary("Updated summary")
                .workspaceId("workspace-1")
                .baseVersion(1)
                .authorId("user-author")
                .reviewerNote("Added security section")
                .build();

        when(wikiPageDraftRepository.findById(501L)).thenReturn(Optional.of(updateDraft));
        when(wikiPageRepository.findById(100L)).thenReturn(Optional.of(samplePage));
        when(wikiPageRevisionRepository.findByWikiPageIdAndRevisionNumber(eq(100L), anyInt()))
                .thenReturn(Optional.empty());
        when(wikiPageRepository.save(any(WikiPage.class))).thenAnswer(inv -> inv.getArgument(0));
        when(wikiPageDraftRepository.save(any(WikiPageDraft.class))).thenAnswer(inv -> inv.getArgument(0));

        WikiPageDraft result = wikiDraftService.approveDraft(501L, "reviewer-bob", true);

        assertThat(result.getStatus()).isEqualTo(WikiPageDraftStatus.APPROVED);

        // Verify that revisions were captured
        ArgumentCaptor<WikiPageRevision> revCaptor = ArgumentCaptor.forClass(WikiPageRevision.class);
        verify(wikiPageRevisionRepository, atLeast(1)).save(revCaptor.capture());

        List<WikiPageRevision> savedRevs = revCaptor.getAllValues();
        assertThat(savedRevs).isNotEmpty();

        // Baseline or new revision should match page content
        boolean hasV1orV2 = savedRevs.stream().anyMatch(r -> r.getWikiPageId().equals(100L));
        assertThat(hasV1orV2).isTrue();
    }

    @Test
    @DisplayName("Should revert WikiPage to target revision and bump version")
    void testRevertWikiPageSuccess() {
        WikiPageRevision historicalRev = WikiPageRevision.builder()
                .id(1L)
                .wikiPageId(100L)
                .revisionNumber(1)
                .title("Architecture Overview V1")
                .slug("architecture-overview")
                .content("# Architecture\nOriginal restored content.")
                .summary("Original summary")
                .workspaceId("workspace-1")
                .build();

        samplePage.setVersion(3); // Currently at version 3
        samplePage.setContent("# Architecture\nVersion 3 content with errors.");

        when(wikiPageRepository.findById(100L)).thenReturn(Optional.of(samplePage));
        when(wikiPageRevisionRepository.findByWikiPageIdAndRevisionNumber(100L, 1))
                .thenReturn(Optional.of(historicalRev));
        when(wikiPageRepository.save(any(WikiPage.class))).thenAnswer(inv -> inv.getArgument(0));

        WikiPage reverted = wikiDraftService.revertWikiPage(100L, 1, "admin-alice");

        assertThat(reverted.getTitle()).isEqualTo("Architecture Overview V1");
        assertThat(reverted.getContent()).isEqualTo("# Architecture\nOriginal restored content.");
        assertThat(reverted.getVersion()).isEqualTo(4); // Incremented from 3 to 4

        // Verify rollback snapshot was recorded
        ArgumentCaptor<WikiPageRevision> captor = ArgumentCaptor.forClass(WikiPageRevision.class);
        verify(wikiPageRevisionRepository, atLeast(1)).save(captor.capture());

        WikiPageRevision lastSavedRev = captor.getValue();
        assertThat(lastSavedRev.getRevisionNumber()).isEqualTo(4);
        assertThat(lastSavedRev.getChangeSummary()).contains("Reverted to revision 1");
        assertThat(lastSavedRev.getRevisedBy()).isEqualTo("admin-alice");
    }

    @Test
    @DisplayName("Should throw IllegalArgumentException when reverting non-existent page or revision")
    void testRevertWikiPageNotFound() {
        when(wikiPageRepository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> wikiDraftService.revertWikiPage(999L, 1, "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Wiki page not found");

        when(wikiPageRepository.findById(100L)).thenReturn(Optional.of(samplePage));
        when(wikiPageRevisionRepository.findByWikiPageIdAndRevisionNumber(100L, 99))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> wikiDraftService.revertWikiPage(100L, 99, "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Revision 99 not found");
    }
}
