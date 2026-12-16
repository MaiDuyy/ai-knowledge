package com.security.security.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MarkdownLinkUtils Tests: Forbidden Spans & Safe Wikilink Injection")
class MarkdownLinkUtilsTest {

    @Test
    @DisplayName("computeForbiddenSpans correctly identifies code fences, inline code, headings, images, and links")
    void testComputeForbiddenSpans() {
        String markdown = """
                # Introduction to Auth

                This is a regular paragraph with `inline_code_block` inside it.

                ```python
                def authenticate():
                    # Auth inside code
                    return True
                ```

                Here is an image: ![Diagram](image://12345678-1234-1234-1234-123456789abc)
                And a link: [Website](https://example.com/auth)
                And an existing wikilink: [[Security Policy]].
                """;

        List<int[]> spans = MarkdownLinkUtils.computeForbiddenSpans(markdown);

        assertThat(spans).isNotEmpty();

        // Heading span check
        int headingPos = markdown.indexOf("# Introduction to Auth");
        assertThat(MarkdownLinkUtils.overlapsForbidden(headingPos, headingPos + 10, spans)).isTrue();

        // Code fence check
        int codePos = markdown.indexOf("def authenticate():");
        assertThat(MarkdownLinkUtils.overlapsForbidden(codePos, codePos + 10, spans)).isTrue();

        // Inline code check
        int inlinePos = markdown.indexOf("inline_code_block");
        assertThat(MarkdownLinkUtils.overlapsForbidden(inlinePos, inlinePos + 10, spans)).isTrue();

        // Image check
        int imgPos = markdown.indexOf("![Diagram]");
        assertThat(MarkdownLinkUtils.overlapsForbidden(imgPos, imgPos + 10, spans)).isTrue();

        // Safe paragraph position should NOT be forbidden
        int safePos = markdown.indexOf("This is a regular paragraph");
        assertThat(MarkdownLinkUtils.overlapsForbidden(safePos, safePos + 10, spans)).isFalse();
    }

    @Test
    @DisplayName("injectWikilinks injects wikilink on first mention outside forbidden spans")
    void testInjectWikilinksSafeRegionsOnly() {
        String markdown = """
                # JWT Authentication Overview

                In our system, JWT Authentication is required for API access.
                Do not confuse JWT Authentication with sessions.

                ```bash
                curl -H "Authorization: Bearer <token>" # JWT Authentication inside code
                ```

                Check out [External Article](https://example.com/jwt-auth).
                """;

        Set<String> titles = Set.of("JWT Authentication", "API access");
        Map<String, String> titleToSlug = Map.of(
                "jwt authentication", "jwt-authentication",
                "api access", "api-access"
        );

        String result = MarkdownLinkUtils.injectWikilinks(markdown, titles, titleToSlug);

        // Heading must NOT have wikilink injected
        assertThat(result).contains("# JWT Authentication Overview");

        // First occurrence in regular paragraph MUST be linked with piped syntax
        assertThat(result).contains("[[jwt-authentication|JWT Authentication]] is required");

        // Second occurrence in the same paragraph should NOT be linked again (link each at most once)
        assertThat(result).contains("Do not confuse JWT Authentication with sessions.");

        // Code block must remain untouched
        assertThat(result).contains("# JWT Authentication inside code");

        // External markdown link must remain untouched
        assertThat(result).contains("[External Article](https://example.com/jwt-auth)");
    }

    @Test
    @DisplayName("injectWikilinks does not link partial words due to Unicode boundary")
    void testUnicodeWordBoundaryPreventsSubstringMatch() {
        String markdown = "We use authentication and caching mechanisms.";

        // Titles "auth" and "cache" should NOT match substrings "authentication" or "caching"
        Set<String> titles = Set.of("auth", "cache");
        Map<String, String> titleToSlug = Map.of("auth", "auth", "cache", "cache");

        String result = MarkdownLinkUtils.injectWikilinks(markdown, titles, titleToSlug);

        // Should not inject links inside words
        assertThat(result).isEqualTo(markdown);
    }
}

