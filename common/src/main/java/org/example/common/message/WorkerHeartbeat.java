package org.example.common.message;

public record WorkerHeartbeat(
        int cpuUsedMillis,
        int memUsedMb,
        int diskUsedMb,
        int runningTasks,
        long uptimeSec,
        String connectivity) {}
