package com.security.security.util;

import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Utility for Markdown span analysis and safe [[wikilink]] injection.
 * Prevents inserting links into code blocks, headers, images, existing links, or URLs.
 */
@Slf4j
public final class MarkdownLinkUtils {

    // Regex for forbidden spans
    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("(?s)```.*?```");
    private static final Pattern INLINE_CODE_PATTERN = Pattern.compile("`[^`\n]+`");
    private static final Pattern HEADING_PATTERN = Pattern.compile("(?m)^#{1,6}\\s+.*$");
    private static final Pattern IMAGE_TAG_PATTERN = Pattern.compile("!\\[[^\\]]*\\]\\([^\\)]*\\)");
    private static final Pattern MD_LINK_PATTERN = Pattern.compile("\\[[^\\]]+\\]\\([^\\)]+\\)");
    private static final Pattern WIKILINK_PATTERN = Pattern.compile("\\[\\[[^\\]]+\\]\\]");
    private static final Pattern WIKILINK_CAPTURE_PATTERN = Pattern.compile("\\[\\[([^\\]|]+?)(?:(\\\\?\\|)([^\\]]+))?\\]\\]");
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s)\\]>]+");
    // Strips leaked MRP prompt placeholders like "[Source Context: NEW CLAIMS TO MERGE]"
    private static final Pattern LEAKED_SOURCE_CONTEXT_PATTERN = Pattern.compile("\\s*\\[Source Context:\\s*[^\\]]*\\]");

    private MarkdownLinkUtils() {
        // Prevent instantiation
    }

    /**
     * Computes all character spans [start, end] where wikilinks must NOT be injected.
     * Returns a sorted, merged list of non-overlapping intervals.
     */
    public static List<int[]> computeForbiddenSpans(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return Collections.emptyList();
        }

        List<int[]> rawSpans = new ArrayList<>();
        addMatches(rawSpans, CODE_FENCE_PATTERN.matcher(markdown));
        addMatches(rawSpans, INLINE_CODE_PATTERN.matcher(markdown));
        addMatches(rawSpans, HEADING_PATTERN.matcher(markdown));
        addMatches(rawSpans, IMAGE_TAG_PATTERN.matcher(markdown));
        addMatches(rawSpans, MD_LINK_PATTERN.matcher(markdown));
        addMatches(rawSpans, WIKILINK_PATTERN.matcher(markdown));
        addMatches(rawSpans, URL_PATTERN.matcher(markdown));

        return mergeSpans(rawSpans);
    }

    private static void addMatches(List<int[]> spans, Matcher matcher) {
        while (matcher.find()) {
            spans.add(new int[]{matcher.start(), matcher.end()});
        }
    }

    public static List<int[]> mergeSpans(List<int[]> spans) {
        if (spans.isEmpty()) return spans;

        spans.sort(Comparator.comparingInt(a -> a[0]));
        List<int[]> merged = new ArrayList<>();
        int[] current = spans.get(0);

        for (int i = 1; i < spans.size(); i++) {
            int[] next = spans.get(i);
            if (next[0] <= current[1]) {
                current[1] = Math.max(current[1], next[1]);
            } else {
                merged.add(current);
                current = next;
            }
        }
        merged.add(current);
        return merged;
    }

    public static boolean overlapsForbidden(int start, int end, List<int[]> spans) {
        for (int[] span : spans) {
            if (start < span[1] && end > span[0]) {
                return true;
            }
        }
        return false;
    }

    /**
     * Safely injects [[wikilink]] syntax into markdown for the first occurrence of each title.
     * Titles are matched using Unicode word boundaries and strictly outside forbidden spans.
     */
    public static String injectWikilinks(String markdown, Set<String> candidateTitles, Map<String, String> titleToSlug) {
        return injectWikilinks(markdown, candidateTitles, titleToSlug, null, null);
    }

    /**
     * Safely injects [[wikilink]] syntax into markdown for the first occurrence of each title,
     * excluding the current page itself (prevents self-links like {@code [[High-Water Mark]]} inside
     * the High-Water Mark page).
     */
    public static String injectWikilinks(
            String markdown,
            Set<String> candidateTitles,
            Map<String, String> titleToSlug,
            String currentSlug,
            String currentTitle) {
        if (markdown == null || markdown.isBlank() || candidateTitles == null || candidateTitles.isEmpty()) {
            return markdown != null ? markdown : "";
        }

        String currentSlugLower = currentSlug != null ? currentSlug.trim().toLowerCase(Locale.ROOT) : null;
        String currentBareSlug = currentSlugLower != null ? WikiSlugResolver.stripTypePrefix(currentSlugLower) : null;
        String currentTitleLower = currentTitle != null ? currentTitle.trim().toLowerCase(Locale.ROOT) : null;

        // Sort titles descending by length to prevent partial matches
        List<String> sortedTitles = new ArrayList<>(candidateTitles);
        sortedTitles.sort((a, b) -> Integer.compare(b.length(), a.length()));

        String currentMarkdown = markdown;
        Set<String> linkedTitles = new HashSet<>();

        for (String title : sortedTitles) {
            String trimmedTitle = title != null ? title.trim() : "";
            String lowerTitle = trimmedTitle.toLowerCase(Locale.ROOT);
            if (trimmedTitle.length() < 3 || linkedTitles.contains(lowerTitle)) {
                continue;
            }
            if (currentTitleLower != null && lowerTitle.equals(currentTitleLower)) {
                continue;
            }
            String candidateSlug = titleToSlug != null ? titleToSlug.get(lowerTitle) : null;
            if (candidateSlug != null && currentSlugLower != null) {
                String candLower = candidateSlug.trim().toLowerCase(Locale.ROOT);
                if (candLower.equals(currentSlugLower)
                        || WikiSlugResolver.stripTypePrefix(candLower).equals(currentBareSlug)) {
                    continue;
                }
            }

            List<int[]> forbiddenSpans = computeForbiddenSpans(currentMarkdown);

            // Unicode word boundary pattern
            Pattern pattern = Pattern.compile(
                    "(?<![\\p{L}\\p{N}_])" + Pattern.quote(trimmedTitle) + "(?![\\p{L}\\p{N}_])",
                    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
            );

            Matcher matcher = pattern.matcher(currentMarkdown);
            while (matcher.find()) {
                int start = matcher.start();
                int end = matcher.end();

                if (!overlapsForbidden(start, end, forbiddenSpans)) {
                    String matchedText = matcher.group();
                    String targetSlug = candidateSlug;

                    String replacement;
                    if (targetSlug != null && !targetSlug.equalsIgnoreCase(matchedText)) {
                        replacement = "[[" + targetSlug + "|" + matchedText + "]]";
                    } else {
                        replacement = "[[" + matchedText + "]]";
                    }

                    currentMarkdown = currentMarkdown.substring(0, start) + replacement + currentMarkdown.substring(end);
                    linkedTitles.add(lowerTitle);
                    break; // Link each title at most once in the entire document
                }
            }
        }

        return currentMarkdown;
    }

    /**
     * WeKnora-inspired content link normalizer ({@code RepairContentLinks} + self-link stripping):
     * <ol>
     *   <li>Skips fenced code blocks and inline code.</li>
     *   <li>Unwraps any self-link pointing to {@code currentSlug}/{@code currentTitle} back to plain text.</li>
     *   <li>Rewrites resolvable links (title, bare slug, mismatched prefix/casing) to canonical
     *       {@code [[canonical-slug|label]]} via {@link WikiSlugResolver.Index}.</li>
     *   <li>Preserves unresolved links as-is (safe for future pages &amp; RBAC — frontend hides
     *       inaccessible targets on display).</li>
     *   <li>Strips leaked MRP prompt markers such as {@code [Source Context: NEW CLAIMS TO MERGE]}.</li>
     * </ol>
     */
    public static String normalizeAndRepairContentLinks(
            String markdown,
            String currentSlug,
            String currentTitle,
            WikiSlugResolver.Index slugIndex) {
        if (markdown == null || markdown.isBlank()) {
            return markdown != null ? markdown : "";
        }

        // Compute code-only spans so code examples are never modified
        List<int[]> codeSpans = new ArrayList<>();
        addMatches(codeSpans, CODE_FENCE_PATTERN.matcher(markdown));
        addMatches(codeSpans, INLINE_CODE_PATTERN.matcher(markdown));
        codeSpans = mergeSpans(codeSpans);

        String currentSlugCanonical = currentSlug != null ? currentSlug.trim() : "";
        String currentSlugLower = currentSlugCanonical.toLowerCase(Locale.ROOT);
        String currentBareSlug = WikiSlugResolver.stripTypePrefix(currentSlugLower);
        String currentTitleLower = currentTitle != null ? currentTitle.trim().toLowerCase(Locale.ROOT) : "";
        Set<String> selfAliases = new HashSet<>();
        if (!currentSlugCanonical.isEmpty()) {
            selfAliases.add(currentSlugLower);
            if (!currentBareSlug.isEmpty()) {
                selfAliases.add(currentBareSlug);
            }
            for (String alias : WikiSlugResolver.candidateDanglingAliases(currentSlugCanonical, currentTitle)) {
                selfAliases.add(alias.toLowerCase(Locale.ROOT));
            }
        }
        if (!currentTitleLower.isEmpty()) {
            selfAliases.add(currentTitleLower);
            String slugifiedTitle = WikiSlugResolver.slugify(currentTitle);
            if (!slugifiedTitle.isEmpty()) {
                selfAliases.add(slugifiedTitle);
            }
        }

        Matcher matcher = WIKILINK_CAPTURE_PATTERN.matcher(markdown);
        StringBuilder out = new StringBuilder(markdown.length());
        int lastEnd = 0;

        while (matcher.find()) {
            if (overlapsForbidden(matcher.start(), matcher.end(), codeSpans)) {
                continue;
            }
            out.append(markdown, lastEnd, matcher.start());

            String rawTarget = WikiSlugResolver.cleanRawTarget(matcher.group(1));
            String pipeSep = matcher.group(2); // "|" or "\|" or null
            String rawLabel = matcher.group(3) != null ? matcher.group(3).trim() : null;
            String displayText = (rawLabel != null && !rawLabel.isEmpty()) ? rawLabel : rawTarget;

            if (rawTarget.isEmpty()) {
                out.append(matcher.group(0));
                lastEnd = matcher.end();
                continue;
            }

            String targetLower = rawTarget.toLowerCase(Locale.ROOT);
            String targetSlugified = WikiSlugResolver.slugify(rawTarget);
            String targetBare = WikiSlugResolver.stripTypePrefix(targetLower);
            String resolved = slugIndex != null ? slugIndex.resolveLiveSlug(rawTarget) : null;

            boolean isSelfLink = (!currentSlugLower.isEmpty() && (
                    selfAliases.contains(targetLower)
                            || (!targetSlugified.isEmpty() && selfAliases.contains(targetSlugified))
                            || (!targetBare.isEmpty() && selfAliases.contains(targetBare))
                            || (resolved != null && resolved.equalsIgnoreCase(currentSlugCanonical))
            ));

            if (isSelfLink) {
                // Unwrap self-link to clean plain text
                out.append(displayText);
            } else if (resolved != null) {
                // Canonicalize to [[canonical-slug|displayText]] (preserving escaped pipe inside tables)
                String sep = (pipeSep != null && pipeSep.startsWith("\\")) ? "\\|" : "|";
                if (resolved.equalsIgnoreCase(displayText)) {
                    out.append("[[").append(resolved).append("]]");
                } else {
                    out.append("[[").append(resolved).append(sep).append(displayText).append("]]");
                }
            } else {
                // Keep unresolved link intact (WeKnora #5172 / RBAC safe)
                out.append(matcher.group(0));
            }

            lastEnd = matcher.end();
        }
        out.append(markdown, lastEnd, markdown.length());

        // Remove leaked MRP prompt markers outside code blocks
        String result = out.toString();
        result = stripLeakedSourceContextOutsideCode(result);
        return result;
    }

    private static String stripLeakedSourceContextOutsideCode(String markdown) {
        if (!markdown.contains("[Source Context:")) {
            return markdown;
        }
        List<int[]> codeSpans = new ArrayList<>();
        addMatches(codeSpans, CODE_FENCE_PATTERN.matcher(markdown));
        addMatches(codeSpans, INLINE_CODE_PATTERN.matcher(markdown));
        codeSpans = mergeSpans(codeSpans);

        Matcher m = LEAKED_SOURCE_CONTEXT_PATTERN.matcher(markdown);
        StringBuilder sb = new StringBuilder(markdown.length());
        int lastEnd = 0;
        while (m.find()) {
            if (overlapsForbidden(m.start(), m.end(), codeSpans)) {
                continue;
            }
            sb.append(markdown, lastEnd, m.start());
            lastEnd = m.end();
        }
        sb.append(markdown, lastEnd, markdown.length());
        return sb.toString();
    }
}

