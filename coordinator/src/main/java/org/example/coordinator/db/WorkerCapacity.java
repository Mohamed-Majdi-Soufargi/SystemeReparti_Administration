package org.example.coordinator.db;

/** One ONLINE worker with what is already reserved on it (derived from SCHEDULED/RUNNING tasks). */
public record WorkerCapacity(
        long id,
        String name,
        long departmentId,
        int offerCpuM,
        int offerMemMb,
        int maxTasks,
        int reservedCpuM,
        int reservedMemMb,
        int active) {

    public int freeCpuM() {
        return offerCpuM - reservedCpuM;
    }

    public int freeMemMb() {
        return offerMemMb - reservedMemMb;
    }

    public WorkerCapacity reserve(int cpuM, int memMb) {
        return new WorkerCapacity(id, name, departmentId, offerCpuM, offerMemMb, maxTasks,
                reservedCpuM + cpuM, reservedMemMb + memMb, active + 1);
    }
}
