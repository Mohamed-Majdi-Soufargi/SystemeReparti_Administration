package org.example.common.message;

import java.util.Map;
import org.example.common.model.TaskType;

public record TaskAssignment(
        String name,
        TaskType taskType,
        int requiredCpuMillis,
        int requiredMemMb,
        int timeoutSec,
        Long inputFileId,
        Map<String, Object> parameters) {}
