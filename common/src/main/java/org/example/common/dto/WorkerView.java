package org.example.common.dto;

import java.time.Instant;
import org.example.common.model.WorkerStatus;

/** GET /api/workers: offer vs reserved vs measured. */
public record WorkerView(
        String name,
        String department,
        String hostname,
        WorkerStatus status,
        int offerCpuMillis,
        int offerMemMb,
        int maxTasks,
        int reservedCpuMillis,
        int reservedMemMb,
        int runningTasks,
        int cpuUsedMillis,
        int memUsedMb,
        int diskUsedMb,
        Instant lastHeartbeat) {}
