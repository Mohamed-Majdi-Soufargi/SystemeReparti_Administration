package org.example.common.dto;

public record DepartmentCapacity(
        long departmentId,
        String name,
        int offerCpuMillis,
        int offerMemMb,
        int reservedCpuMillis,
        int reservedMemMb,
        int workersOnline,
        int creditBalance) {}
