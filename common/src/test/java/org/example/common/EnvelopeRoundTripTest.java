package org.example.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.example.common.message.*;
import org.example.common.model.FailureReason;
import org.example.common.model.TaskType;
import org.junit.jupiter.api.Test;

class EnvelopeRoundTripTest {

    /** Serialize to JSON, read it back, and check the payload is identical. */
    private void roundTrip(MessageType type, Long taskId, int attempt, long term, Object payload) {
        Envelope original = Envelope.of(type, "w2", taskId, attempt, term, payload);
        Envelope copy = Envelope.fromJson(original.toJson());

        assertEquals(original.messageId(), copy.messageId());
        assertEquals(type, copy.type());
        assertEquals("w2", copy.workerId());
        assertEquals(taskId, copy.taskId());
        assertEquals(attempt, copy.attempt());
        assertEquals(term, copy.term());
        assertNotNull(copy.timestamp());
        assertEquals(payload, copy.typedPayload());
    }

    @Test
    void register() {
        roundTrip(MessageType.WORKER_REGISTER, null, 0, 0,
                new WorkerRegister("secret", "w2", "C", "worker-w2", 2000, 2048, 3, 3,
                        List.of(new RunningAttempt(42, 1))));
    }

    @Test
    void heartbeat() {
        roundTrip(MessageType.WORKER_HEARTBEAT, null, 0, 0,
                new WorkerHeartbeat(350, 410, 12, 1, 3600, "OK"));
    }

    @Test
    void assignment() {
        roundTrip(MessageType.TASK_ASSIGNMENT, 42L, 1, 3,
                new TaskAssignment("stress-demo", TaskType.STRESS, 400, 400, 120, 17L,
                        Map.of("seconds", 30, "memMb", 200)));
    }

    @Test
    void cancel() {
        roundTrip(MessageType.TASK_CANCEL, 42L, 1, 3, new TaskCancel("USER_CANCELLED"));
    }

    @Test
    void started() {
        roundTrip(MessageType.TASK_STARTED, 42L, 1, 0,
                new TaskStarted(Instant.parse("2026-12-03T10:15:02Z")));
    }

    @Test
    void progress() {
        roundTrip(MessageType.TASK_PROGRESS, 42L, 1, 0,
                new TaskProgress(40, List.of("processed 4000 rows")));
    }

    @Test
    void completed() {
        roundTrip(MessageType.TASK_COMPLETED, 42L, 1, 0,
                new TaskCompleted(0, 18L, 31250, "ok"));
    }

    @Test
    void failed() {
        roundTrip(MessageType.TASK_FAILED, 42L, 1, 0,
                new TaskFailed(137, FailureReason.OOM_KILLED, "exceeded memory limit"));
    }

    @Test
    void offline() {
        roundTrip(MessageType.WORKER_OFFLINE, null, 0, 3, new WorkerOffline("HEARTBEAT_TIMEOUT"));
    }
}
