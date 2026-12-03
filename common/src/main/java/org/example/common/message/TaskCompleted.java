package org.example.common.message;

public record TaskCompleted(int exitCode, Long resultFileId, long durationMs, String message) {}
