package com.security.security.service;

/**
 * 6-class Query Intent for RAG query understanding and routing.
 */
public enum QueryIntent {
    GREETING,
    CHITCHAT,
    FACTUAL_RAG,
    SUMMARIZATION,
    COMPARISON,
    TROUBLESHOOTING;

    public static QueryIntent fromString(String val) {
        if (val == null || val.isBlank()) return FACTUAL_RAG;
        String normalized = val.trim().toUpperCase();
        return switch (normalized) {
            case "GREETING", "HELLO" -> GREETING;
            case "CHITCHAT", "THANKS", "THANK_YOU", "CLARIFICATION" -> CHITCHAT;
            case "SUMMARIZE", "SUMMARIZATION", "SUMMARY" -> SUMMARIZATION;
            case "COMPARE", "COMPARISON" -> COMPARISON;
            case "TROUBLESHOOT", "TROUBLESHOOTING", "DEBUG", "ERROR" -> TROUBLESHOOTING;
            case "KB_SEARCH", "FOLLOW_UP", "FACTUAL_RAG", "FACTUAL" -> FACTUAL_RAG;
            default -> FACTUAL_RAG;
        };
    }
}

