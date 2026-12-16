package com.security.security.provider;

/**
 * Raised when an LLM stream terminates abnormally due to generation limits or safety filters
 * (e.g., {@code MAX_TOKENS}, {@code SAFETY}, {@code RECITATION}) rather than normal completion.
 */
public class LlmStreamTruncatedException extends RuntimeException {

    private final String finishReason;

    public LlmStreamTruncatedException(String finishReason, String message) {
        super(message);
        this.finishReason = finishReason;
    }

    public String getFinishReason() {
        return finishReason;
    }
}
