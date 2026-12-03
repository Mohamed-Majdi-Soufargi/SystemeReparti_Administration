package org.example.common.message;

import org.example.common.model.FailureReason;

public record TaskFailed(int exitCode, FailureReason reason, String message) {}
