package com.security.security.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TextSimilarityUtils Tests: Bigram Jaccard & Acronym Matching")
class TextSimilarityUtilsTest {

    @Test
    @DisplayName("Character Bigram Jaccard computes similarity accurately")
    void testBigramJaccard() {
        // Identical strings
        assertThat(TextSimilarityUtils.characterBigramJaccard("PostgreSQL", "PostgreSQL")).isEqualTo(1.0);
        assertThat(TextSimilarityUtils.characterBigramJaccard("redis", "REDIS")).isEqualTo(1.0);

        // Disjoint strings
        assertThat(TextSimilarityUtils.characterBigramJaccard("abcdef", "uvwxyz")).isEqualTo(0.0);

        // Null and edge cases
        assertThat(TextSimilarityUtils.characterBigramJaccard(null, null)).isEqualTo(1.0);
        assertThat(TextSimilarityUtils.characterBigramJaccard("a", null)).isEqualTo(0.0);
        assertThat(TextSimilarityUtils.characterBigramJaccard("a", "b")).isEqualTo(0.0);
        assertThat(TextSimilarityUtils.characterBigramJaccard("a", "a")).isEqualTo(1.0);

        // Similar strings
        double sim = TextSimilarityUtils.characterBigramJaccard("Postgres", "PostgreSQL");
        assertThat(sim).isGreaterThan(0.5);
    }

    @Test
    @DisplayName("isAcronymMatch correctly matches acronyms and full phrases")
    void testAcronymMatching() {
        // Standard abbreviations
        assertThat(TextSimilarityUtils.isAcronymMatch("JWT", "JSON Web Token")).isTrue();
        assertThat(TextSimilarityUtils.isAcronymMatch("JSON Web Token", "JWT")).isTrue(); // Symmetric

        assertThat(TextSimilarityUtils.isAcronymMatch("RBAC", "Role-Based Access Control")).isTrue();
        assertThat(TextSimilarityUtils.isAcronymMatch("AI", "Artificial Intelligence")).isTrue();
        assertThat(TextSimilarityUtils.isAcronymMatch("API", "Application Programming Interface")).isTrue();

        // Acronyms skipping stop words (e.g. "of")
        assertThat(TextSimilarityUtils.isAcronymMatch("POC", "Proof of Concept")).isTrue();
        assertThat(TextSimilarityUtils.isAcronymMatch("PoC", "Proof of Concept")).isTrue();

        // Non-matches
        assertThat(TextSimilarityUtils.isAcronymMatch("XYZ", "Role-Based Access Control")).isFalse();
        assertThat(TextSimilarityUtils.isAcronymMatch("A", "Apple")).isFalse(); // single letter
        assertThat(TextSimilarityUtils.isAcronymMatch("Token", "Token")).isFalse();
        assertThat(TextSimilarityUtils.isAcronymMatch(null, "JSON Web Token")).isFalse();
    }

    @Test
    @DisplayName("areSynonymsOrAliases matches synonyms, acronyms, and high-similarity strings")
    void testSynonymsOrAliases() {
        // Normalized equality
        assertThat(TextSimilarityUtils.areSynonymsOrAliases("json_web_token", "json-web-token")).isTrue();
        assertThat(TextSimilarityUtils.areSynonymsOrAliases("Redis Cache", "redis cache")).isTrue();

        // Acronym match
        assertThat(TextSimilarityUtils.areSynonymsOrAliases("JWT", "JSON Web Token")).isTrue();
        assertThat(TextSimilarityUtils.areSynonymsOrAliases("RBAC", "Role-Based Access Control")).isTrue();

        // High similarity match
        assertThat(TextSimilarityUtils.areSynonymsOrAliases("Microservices Architecture", "Microservice Architecture")).isTrue();

        // Distinct entities should NOT match
        assertThat(TextSimilarityUtils.areSynonymsOrAliases("Redis", "Memcached")).isFalse();
        assertThat(TextSimilarityUtils.areSynonymsOrAliases("PostgreSQL", "MySQL")).isFalse();
    }
}

