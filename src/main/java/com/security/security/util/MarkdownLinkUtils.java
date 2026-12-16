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
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s)\\]>]+");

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
        if (markdown == null || markdown.isBlank() || candidateTitles == null || candidateTitles.isEmpty()) {
            return markdown != null ? markdown : "";
        }

        // Sort titles descending by length to prevent partial matches
        List<String> sortedTitles = new ArrayList<>(candidateTitles);
        sortedTitles.sort((a, b) -> Integer.compare(b.length(), a.length()));

        String currentMarkdown = markdown;
        Set<String> linkedTitles = new HashSet<>();

        for (String title : sortedTitles) {
            String trimmedTitle = title != null ? title.trim() : "";
            if (trimmedTitle.length() < 3 || linkedTitles.contains(trimmedTitle.toLowerCase())) {
                continue;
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
                    String targetSlug = titleToSlug != null ? titleToSlug.get(trimmedTitle.toLowerCase()) : null;

                    String replacement;
                    if (targetSlug != null && !targetSlug.equalsIgnoreCase(matchedText)) {
                        replacement = "[[" + targetSlug + "|" + matchedText + "]]";
                    } else {
                        replacement = "[[" + matchedText + "]]";
                    }

                    currentMarkdown = currentMarkdown.substring(0, start) + replacement + currentMarkdown.substring(end);
                    linkedTitles.add(trimmedTitle.toLowerCase());
                    break; // Link each title at most once in the entire document
                }
            }
        }

        return currentMarkdown;
    }
}

