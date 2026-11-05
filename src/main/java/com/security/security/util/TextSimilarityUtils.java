package com.security.security.util;

import java.util.*;

/**
 * Utility class for text similarity, character bigram Jaccard,
 * and acronym matching (e.g., "JWT" ↔ "JSON Web Token").
 * Used in MRP Reduce/Plan phases for scoped entity resolution.
 */
public final class TextSimilarityUtils {

    private static final Set<String> STOP_WORDS = Set.of(
            "of", "and", "the", "in", "for", "to", "a", "an", "on", "with", "by", "at", "from"
    );

    private TextSimilarityUtils() {
        // Prevent instantiation
    }

    /**
     * Computes the Character Bigram Jaccard similarity between two strings.
     * Returns a score in the range [0.0, 1.0].
     */
    public static double characterBigramJaccard(String s1, String s2) {
        if (s1 == null && s2 == null) return 1.0;
        if (s1 == null || s2 == null) return 0.0;

        String norm1 = s1.trim().toLowerCase();
        String norm2 = s2.trim().toLowerCase();

        if (norm1.equals(norm2)) return 1.0;
        if (norm1.length() < 2 || norm2.length() < 2) {
            return norm1.equals(norm2) ? 1.0 : 0.0;
        }

        Set<String> bigrams1 = extractBigrams(norm1);
        Set<String> bigrams2 = extractBigrams(norm2);

        if (bigrams1.isEmpty() && bigrams2.isEmpty()) return 1.0;
        if (bigrams1.isEmpty() || bigrams2.isEmpty()) return 0.0;

        int intersection = 0;
        for (String bg : bigrams1) {
            if (bigrams2.contains(bg)) {
                intersection++;
            }
        }

        int union = bigrams1.size() + bigrams2.size() - intersection;
        return union == 0 ? 0.0 : (double) intersection / union;
    }

    private static Set<String> extractBigrams(String s) {
        Set<String> set = new HashSet<>();
        for (int i = 0; i < s.length() - 1; i++) {
            set.add(s.substring(i, i + 2));
        }
        return set;
    }

    /**
     * Determines whether one of the strings is an acronym of the other.
     * Examples:
     * - "JWT" ↔ "JSON Web Token" -> true
     * - "RBAC" ↔ "Role-Based Access Control" -> true
     * - "POC" ↔ "Proof of Concept" -> true
     */
    public static boolean isAcronymMatch(String s1, String s2) {
        if (s1 == null || s2 == null) return false;

        String t1 = s1.trim();
        String t2 = s2.trim();

        if (t1.isEmpty() || t2.isEmpty()) return false;

        String shortName = t1.length() <= t2.length() ? t1 : t2;
        String longName = t1.length() > t2.length() ? t1 : t2;

        String shortClean = shortName.replaceAll("[^a-zA-Z0-9]", "").toUpperCase();
        if (shortClean.length() < 2 || shortClean.length() >= longName.length()) {
            return false;
        }

        // Split long name into tokens by whitespace and punctuation
        String[] words = longName.split("[\\s\\-_/.]+");
        List<String> cleanWords = new ArrayList<>();
        for (String w : words) {
            String cw = w.replaceAll("[^a-zA-Z0-9]", "");
            if (!cw.isEmpty()) {
                cleanWords.add(cw);
            }
        }

        if (cleanWords.isEmpty()) return false;

        // Strategy 1: First letter of every word
        StringBuilder sbAll = new StringBuilder();
        for (String w : cleanWords) {
            sbAll.append(Character.toUpperCase(w.charAt(0)));
        }
        if (sbAll.toString().equals(shortClean)) {
            return true;
        }

        // Strategy 2: First letter of non-stop words
        StringBuilder sbNoStop = new StringBuilder();
        for (String w : cleanWords) {
            if (!STOP_WORDS.contains(w.toLowerCase())) {
                sbNoStop.append(Character.toUpperCase(w.charAt(0)));
            }
        }
        if (sbNoStop.length() >= 2 && sbNoStop.toString().equals(shortClean)) {
            return true;
        }

        // Strategy 3: CamelCase capital letters in longName
        StringBuilder sbCapitals = new StringBuilder();
        for (int i = 0; i < longName.length(); i++) {
            char c = longName.charAt(i);
            if (Character.isUpperCase(c)) {
                sbCapitals.append(c);
            }
        }
        if (sbCapitals.length() >= 2 && sbCapitals.toString().equals(shortClean)) {
            return true;
        }

        return false;
    }

    /**
     * Returns true if two names refer to the same concept/entity via:
     * 1. Normalized exact equality (ignoring non-alphanumeric and case)
     * 2. Acronym match (e.g., JWT ↔ JSON Web Token)
     * 3. High Character Bigram Jaccard (>= 0.75)
     */
    public static boolean areSynonymsOrAliases(String name1, String name2) {
        if (name1 == null && name2 == null) return true;
        if (name1 == null || name2 == null) return false;

        String norm1 = name1.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
        String norm2 = name2.replaceAll("[^a-zA-Z0-9]", "").toLowerCase();
        if (!norm1.isEmpty() && norm1.equals(norm2)) {
            return true;
        }

        if (isAcronymMatch(name1, name2)) {
            return true;
        }

        return characterBigramJaccard(name1, name2) >= 0.75;
    }
}

