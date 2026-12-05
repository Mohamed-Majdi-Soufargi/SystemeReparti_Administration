package org.example.coordinator.db;

import java.time.Instant;
import java.util.Map;
import org.example.common.dto.TaskView;
import org.example.common.model.TaskStatus;
import org.example.common.model.TaskType;

public record TaskRow(
        long id,
        long departmentId,
        Long workerId,
        String workerName,
        String name,
        TaskType type,
        TaskStatus status,
        int reqCpuM,
        int reqMemMb,
        int priority,
        int timeoutSec,
        int attempt,
        int maxRetries,
        Map<String, Object> parameters,
        Long inputFile,
        Long resultFile,
        Instant submittedAt,
        Instant startedAt,
        Instant finishedAt) {

    public TaskView toView() {
        return new TaskView(id, name, type, status, departmentId, workerName, attempt, maxRetries,
                reqCpuM, reqMemMb, priority, timeoutSec, inputFile, resultFile,
                submittedAt, startedAt, finishedAt);
    }
}
