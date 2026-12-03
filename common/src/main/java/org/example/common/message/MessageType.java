package org.example.common.message;

public enum MessageType {
    WORKER_REGISTER(WorkerRegister.class),
    WORKER_HEARTBEAT(WorkerHeartbeat.class),
    TASK_ASSIGNMENT(TaskAssignment.class),
    TASK_CANCEL(TaskCancel.class),
    TASK_STARTED(TaskStarted.class),
    TASK_PROGRESS(TaskProgress.class),
    TASK_COMPLETED(TaskCompleted.class),
    TASK_FAILED(TaskFailed.class),
    WORKER_OFFLINE(WorkerOffline.class);

    private final Class<?> payloadClass;

    MessageType(Class<?> payloadClass) {
        this.payloadClass = payloadClass;
    }

    public Class<?> payloadClass() {
        return payloadClass;
    }
}
