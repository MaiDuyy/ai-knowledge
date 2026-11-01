package com.security.security.service.tika;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SemanticMarkdownChunker HTML Table Normalization Tests")
class SemanticMarkdownChunkerTest {

    private SemanticMarkdownChunker chunker;

    @BeforeEach
    void setUp() {
        chunker = new SemanticMarkdownChunker();
    }

    @Test
    @DisplayName("normalizeHtmlTables converts inline HTML table into Markdown pipe table")
    void testNormalizeHtmlTableToMarkdown() {
        String input = "# Benchmark Report\n\n"
                + "Below is the detailed evaluation result across all enterprise test cases:\n\n"
                + "<table>\n"
                + "  <thead>\n"
                + "    <tr><th>Metric</th><th>Baseline</th><th>Upgraded</th></tr>\n"
                + "  </thead>\n"
                + "  <tbody>\n"
                + "    <tr><td>Recall</td><td>73.3%</td><td>86.5%</td></tr>\n"
                + "    <tr><td>Latency</td><td>755ms</td><td>120ms</td></tr>\n"
                + "  </tbody>\n"
                + "</table>\n\n"
                + "Conclusion of the benchmark evaluation demonstrates substantial speedup and quality gains.";

        String normalized = chunker.normalizeHtmlTables(input);

        // Raw HTML tags should be eliminated
        assertThat(normalized).doesNotContain("<table>");
        assertThat(normalized).doesNotContain("<tr>");
        assertThat(normalized).doesNotContain("<td>");

        // GFM table format should be present
        assertThat(normalized).contains("| Metric | Baseline | Upgraded |");
        assertThat(normalized).contains("| Recall | 73.3% | 86.5% |");
        assertThat(normalized).contains("| Latency | 755ms | 120ms |");

        // When document has sufficient token volume, chunker produces chunks containing the markdown table
        String substantialDoc = input + "\n\n" + "This paragraph provides additional contextual details and analysis for enterprise deployment scenarios. ".repeat(6);
        List<SemanticMarkdownChunker.ChunkResult> chunks = chunker.chunk(substantialDoc);
        assertThat(chunks).isNotEmpty();
        String combined = chunks.stream().map(SemanticMarkdownChunker.ChunkResult::text).reduce("", (a, b) -> a + "\n" + b);
        assertThat(combined).contains("| Metric | Baseline | Upgraded |");
    }
}

