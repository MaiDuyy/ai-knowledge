package com.security.security.service;

/**
 * Extraction granularity levels for the MRP Map phase.
 * Controls how deeply entities and concepts are extracted from source documents.
 */
public enum ExtractionGranularity {
    FOCUSED("Focused: Extract 3-5 core essential entities and concepts only. Prioritize high-level architecture, central platforms, or governing rules."),
    STANDARD("Standard: Extract 5-12 key entities and concepts. Include important tools, architectures, and design patterns. An entity mentioned only once may be extracted if it has a clear definition, technical specification, or operational rule."),
    EXHAUSTIVE("Exhaustive: Extract all technical entities, domain concepts, configuration parameters, components, and standards mentioned. Even single mentions with a clear technical definition, parameter, or role must be extracted.");

    private final String description;

    ExtractionGranularity(String description) {
        this.description = description;
    }

    public String getDescription() {
        return description;
    }

    public static ExtractionGranularity fromString(String value) {
        if (value == null || value.trim().isEmpty()) {
            return STANDARD;
        }
        try {
            return ExtractionGranularity.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return STANDARD;
        }
    }
}

