package org.example.common.dto;

import java.time.Instant;

/** GET /api/workers/{id}/metrics */
public record MetricPoint(Instant collectedAt, int cpuUsedMillis, int memUsedMb, int diskUsedMb) {}
