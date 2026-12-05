package org.example.common.dto;

import java.time.Instant;
import org.example.common.model.TaskStatus;
import org.example.common.model.TaskType;

/** GET /api/tasks and GET /api/tasks/{id}. workerId is the worker name (w0, w1...) or null. */
public record TaskView(
        long id,
        String name,
        TaskType type,
        TaskStatus status,
        Long departmentId,
        String workerId,
        int attempt,
        int maxRetries,
        int requiredCpuMillis,
        int requiredMemMb,
        int priority,
        int timeoutSec,
        Long inputFileId,
        Long resultFileId,
        Instant submittedAt,
        Instant startedAt,
        Instant finishedAt) {}
