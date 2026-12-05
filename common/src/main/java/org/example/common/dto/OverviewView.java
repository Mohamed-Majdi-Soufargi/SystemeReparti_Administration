package org.example.common.dto;

import java.util.List;

/** GET /api/overview */
public record OverviewView(
        int workersOnline,
        int workersOffline,
        int tasksRunning,
        int tasksPending,
        List<DepartmentCapacity> departments) {}
