package com.security.security.util;

import com.security.security.entity.WikiPage;
import com.security.security.repository.WikiPageRepository;

import java.text.Normalizer;
import java.util.*;

/**
 * Shared slug/link resolution utility inspired by WeKnora's {@code resolveDeadSlug} mechanism.
 *
 * <p>Provides deterministic resolution from raw wikilink targets or stored {@code wiki_links.to_slug}
 * values to canonical live page slugs, handling case differences, titles, missing type prefixes
 * ({@code concept/}, {@code entity/}, {@code topic/}, {@code source/}), escaped table pipes,
 * section anchors, and Vietnamese diacritic/hyphen variations.</p>
 */
public final class WikiSlugResolver {

    public static final List<String> TYPE_PREFIXES = List.of("concept/", "entity/", "topic/", "source/");

    private WikiSlugResolver() {
    }

    public static final class Index {
        private final Map<String, String> slugLowerToCanonical = new HashMap<>();
        private final Map<String, String> bareSlugToCanonical = new HashMap<>();
        private final Map<String, String> titleLowerToCanonical = new HashMap<>();
        private final Map<String, String> slugifiedToCanonical = new HashMap<>();
        private final Map<String, String> asciiSlugToCanonical = new HashMap<>();

        public void register(String slug, String title) {
            if (slug == null || slug.isBlank()) {
                return;
            }
            String canonical = slug.trim();
            String lowerSlug = canonical.toLowerCase(Locale.ROOT);
            slugLowerToCanonical.putIfAbsent(lowerSlug, canonical);

            String bare = stripTypePrefix(lowerSlug);
            if (!bare.isEmpty()) {
                bareSlugToCanonical.putIfAbsent(bare, canonical);
            }

            String slugifiedSlug = slugify(canonical);
            if (!slugifiedSlug.isEmpty()) {
                slugifiedToCanonical.putIfAbsent(slugifiedSlug, canonical);
                String bareSlugified = stripTypePrefix(slugifiedSlug);
                if (!bareSlugified.isEmpty()) {
                    slugifiedToCanonical.putIfAbsent(bareSlugified, canonical);
                }
            }

            String asciiFull = toAsciiCompact(bare);
            if (asciiFull.length() >= 3) {
                asciiSlugToCanonical.putIfAbsent(asciiFull, canonical);
            }

            if (title != null && !title.isBlank()) {
                String lowerTitle = title.trim().toLowerCase(Locale.ROOT);
                titleLowerToCanonical.putIfAbsent(lowerTitle, canonical);

                String slugifiedTitle = slugify(title);
                if (!slugifiedTitle.isEmpty()) {
                    slugifiedToCanonical.putIfAbsent(slugifiedTitle, canonical);
                }

                String asciiTitle = toAsciiCompact(title);
                if (asciiTitle.length() >= 3) {
                    asciiSlugToCanonical.putIfAbsent(asciiTitle, canonical);
                }
            }
        }

        public Map<String, String> getTitleLowerToCanonical() {
            return Collections.unmodifiableMap(titleLowerToCanonical);
        }

        /**
         * Resolves a target strictly against live pages in this index (returns {@code null} if no
         * live page matches). Used when building the Wiki Graph or checking link health.
         */
        public String resolveLiveSlug(String rawTarget) {
            String cleaned = cleanRawTarget(rawTarget);
            if (cleaned.isEmpty()) {
                return null;
            }
            String lower = cleaned.toLowerCase(Locale.ROOT);

            // 1. Direct case-insensitive slug match
            String bySlug = slugLowerToCanonical.get(lower);
            if (bySlug != null) return bySlug;

            // 2. Direct title match
            String byTitle = titleLowerToCanonical.get(lower);
            if (byTitle != null) return byTitle;

            // 3. Slugified full or title match
            String slugified = slugify(cleaned);
            if (!slugified.isEmpty()) {
                String bySlugified = slugLowerToCanonical.get(slugified);
                if (bySlugified != null) return bySlugified;

                String fromSlugifiedIndex = slugifiedToCanonical.get(slugified);
                if (fromSlugifiedIndex != null) return fromSlugifiedIndex;

                // 4. Type-prefixed slug match (e.g. "jwt-auth" -> "concept/jwt-auth")
                String bareSlugified = stripTypePrefix(slugified);
                for (String prefix : TYPE_PREFIXES) {
                    String prefixed = slugLowerToCanonical.get(prefix + bareSlugified);
                    if (prefixed != null) return prefixed;
                }

                // 5. Bare slug fallback across prefixes (e.g. "entity/foo" -> "concept/foo")
                String byBare = bareSlugToCanonical.get(bareSlugified);
                if (byBare != null) return byBare;
            }

            // 6. Bare raw lower match
            String bareLower = stripTypePrefix(lower);
            if (!bareLower.isEmpty()) {
                String byBareRaw = bareSlugToCanonical.get(bareLower);
                if (byBareRaw != null) return byBareRaw;
            }

            // 7. Accent-folded compact fallback (handles Vietnamese diacritic / hyphen drift)
            String asciiCompact = toAsciiCompact(bareLower.isEmpty() ? lower : bareLower);
            if (asciiCompact.length() >= 3) {
                String byAscii = asciiSlugToCanonical.get(asciiCompact);
                if (byAscii != null) return byAscii;
            }

            return null;
        }

        /**
         * Resolves a wikilink target for persisting into {@code wiki_links}.
         * Returns the canonical live slug when found, otherwise preserves a clean dangling slug
         * so future pages can be linked once published.
         */
        public String resolveForPersistence(String rawTarget) {
            String cleaned = cleanRawTarget(rawTarget);
            if (cleaned.isEmpty()) {
                return null;
            }

            String live = resolveLiveSlug(cleaned);
            if (live != null) {
                return live;
            }

            // Preserve valid path-like dangling slug (e.g. "concept/future-page")
            if (cleaned.contains("/") && cleaned.toLowerCase(Locale.ROOT).matches("[a-z0-9][a-z0-9/_-]*")) {
                return cleaned.toLowerCase(Locale.ROOT);
            }

            String slugified = slugify(cleaned);
            return slugified.isEmpty() ? null : slugified;
        }
    }

    public static Index fromPages(Collection<WikiPage> pages) {
        Index index = new Index();
        if (pages != null) {
            for (WikiPage p : pages) {
                if (p != null) {
                    index.register(p.getSlug(), p.getTitle());
                }
            }
        }
        return index;
    }

    public static Index fromMetadata(Collection<WikiPageRepository.WikiPageMetadata> pages) {
        Index index = new Index();
        if (pages != null) {
            for (WikiPageRepository.WikiPageMetadata p : pages) {
                if (p != null) {
                    index.register(p.getSlug(), p.getTitle());
                }
            }
        }
        return index;
    }

    /**
     * Generates candidate dangling {@code to_slug} values that older pages may have stored
     * before a page with {@code canonicalSlug} / {@code title} existed.
     */
    public static Set<String> candidateDanglingAliases(String canonicalSlug, String title) {
        Set<String> aliases = new LinkedHashSet<>();
        if (canonicalSlug == null || canonicalSlug.isBlank()) {
            return aliases;
        }
        String canonical = canonicalSlug.trim();
        String lowerSlug = canonical.toLowerCase(Locale.ROOT);
        String bare = stripTypePrefix(lowerSlug);

        if (!lowerSlug.equals(canonical)) {
            aliases.add(lowerSlug);
        }
        if (!bare.isEmpty() && !bare.equals(canonical)) {
            aliases.add(bare);
            for (String prefix : TYPE_PREFIXES) {
                String alt = prefix + bare;
                if (!alt.equals(canonical)) {
                    aliases.add(alt);
                }
            }
        }

        if (title != null && !title.isBlank()) {
            String slugifiedTitle = slugify(title);
            if (!slugifiedTitle.isEmpty() && !slugifiedTitle.equals(canonical)) {
                aliases.add(slugifiedTitle);
                for (String prefix : TYPE_PREFIXES) {
                    String alt = prefix + slugifiedTitle;
                    if (!alt.equals(canonical)) {
                        aliases.add(alt);
                    }
                }
            }
        }

        aliases.remove(canonical);
        return aliases;
    }

    /**
     * Cleans raw link target text: removes escaped markdown table trailing backslash (`\|`),
     * strips `#section` anchors, and trims whitespace.
     */
    public static String cleanRawTarget(String rawTarget) {
        if (rawTarget == null) {
            return "";
        }
        String cleaned = rawTarget.trim();
        // Handle escaped pipe in Markdown tables: [[slug\|Label]] -> target captured as "slug\"
        while (cleaned.endsWith("\\")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        // Strip optional section anchor: [[slug#section]] -> "slug"
        int hashIdx = cleaned.indexOf('#');
        if (hashIdx >= 0) {
            cleaned = cleaned.substring(0, hashIdx).trim();
        }
        // Strip leading slash if present
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1).trim();
        }
        return cleaned;
    }

    public static String stripTypePrefix(String slugLower) {
        if (slugLower == null) {
            return "";
        }
        for (String prefix : TYPE_PREFIXES) {
            if (slugLower.startsWith(prefix)) {
                return slugLower.substring(prefix.length());
            }
        }
        return slugLower;
    }

    /** Slugify a plain text title — strips special chars except hyphens and path separators. */
    public static String slugify(String title) {
        if (title == null) {
            return "";
        }
        return title.toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}\\s-/]", "")
                .replaceAll("[\\s_]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "")
                .trim();
    }

    private static String toAsciiCompact(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String replaced = value
                .replace('đ', 'd')
                .replace('Đ', 'd');
        String normalized = Normalizer.normalize(replaced, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        return normalized.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]", "");
    }
}
