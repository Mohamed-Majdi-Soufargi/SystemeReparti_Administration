package org.example.common.message;

import java.util.List;

public record WorkerRegister(
        String workerToken,
        String name,
        String department,
        String hostname,
        int offerCpuMillis,
        int offerMemMb,
        int maxTasks,
        long highestTermSeen,
        List<RunningAttempt> runningAttempts) {}
