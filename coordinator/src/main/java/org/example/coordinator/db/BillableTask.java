package org.example.coordinator.db;

/** One finished task attempt, priced from actual run time and the resources it reserved. */
public record BillableTask(long taskId, long fromDepartment, long toDepartment,
                           int cpuMillis, int memMb, double seconds) {}
