package com.security.security.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Extraction Granularity & Relaxed Substance Filter Tests")
class ExtractionGranularityTest {

    @Test
    @DisplayName("fromString parses case-insensitively and falls back to STANDARD")
    void testFromStringParsing() {
        assertThat(ExtractionGranularity.fromString("focused")).isEqualTo(ExtractionGranularity.FOCUSED);
        assertThat(ExtractionGranularity.fromString("STANDARD")).isEqualTo(ExtractionGranularity.STANDARD);
        assertThat(ExtractionGranularity.fromString("Exhaustive")).isEqualTo(ExtractionGranularity.EXHAUSTIVE);
        assertThat(ExtractionGranularity.fromString(null)).isEqualTo(ExtractionGranularity.STANDARD);
        assertThat(ExtractionGranularity.fromString("")).isEqualTo(ExtractionGranularity.STANDARD);
        assertThat(ExtractionGranularity.fromString("UNKNOWN_VALUE")).isEqualTo(ExtractionGranularity.STANDARD);
    }

    @Test
    @DisplayName("buildMapSystemPrompt injects correct granularity instructions")
    void testPromptDirectives() {
        String focusedPrompt = MrpProductionPrompts.buildMapSystemPrompt(ExtractionGranularity.FOCUSED);
        assertThat(focusedPrompt).contains("EXTRACTION GRANULARITY: FOCUSED");
        assertThat(focusedPrompt).contains("3-5 of the most core, essential entities");

        String standardPrompt = MrpProductionPrompts.buildMapSystemPrompt(ExtractionGranularity.STANDARD);
        assertThat(standardPrompt).contains("EXTRACTION GRANULARITY: STANDARD");
        assertThat(standardPrompt).contains("5-12 key entities and concepts");

        String exhaustivePrompt = MrpProductionPrompts.buildMapSystemPrompt(ExtractionGranularity.EXHAUSTIVE);
        assertThat(exhaustivePrompt).contains("EXTRACTION GRANULARITY: EXHAUSTIVE");
        assertThat(exhaustivePrompt).contains("Extract all technical entities, domain concepts, configuration parameters");
    }

    @Test
    @DisplayName("buildMapSystemPrompt contains relaxed substance filter (allowing single-mention with definitions)")
    void testRelaxedSubstanceFilter() {
        String prompt = MrpProductionPrompts.buildMapSystemPrompt(ExtractionGranularity.STANDARD);

        // Relaxed rule: allows single mention with clear definition/config parameter
        assertThat(prompt).contains("You MAY extract an entity or concept mentioned only once IF it has a clear definition");
        assertThat(prompt).contains("carry clear technical significance");

        // Old rigid filter requirement (at least twice) is removed
        assertThat(prompt).doesNotContain("mentioned at least twice");

        // MAP_SYSTEM_PROMPT backward compatibility check
        assertThat(MrpProductionPrompts.MAP_SYSTEM_PROMPT).isEqualTo(prompt);
    }
}

