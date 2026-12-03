package org.example.common.model;

public enum TaskStatus {
    SUBMITTED, PENDING, SCHEDULED, RUNNING, COMPLETED, FAILED, LOST, REJECTED, CANCELLED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == REJECTED || this == CANCELLED;
    }
}
