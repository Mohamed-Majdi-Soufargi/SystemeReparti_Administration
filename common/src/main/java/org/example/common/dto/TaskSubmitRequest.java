package org.example.common.dto;

import java.util.Map;
import org.example.common.model.TaskType;

/** The "task" JSON part of POST /api/tasks (multipart). */
public record TaskSubmitRequest(
        String name,
        TaskType type,
        int requiredCpuMillis,
        int requiredMemMb,
        int priority,
        int timeoutSec,
        int maxRetries,
        Map<String, Object> parameters) {}
