package org.example.coordinator.service;

import org.example.common.message.Envelope;
import org.example.common.message.TaskCompleted;
import org.example.common.message.TaskFailed;
import org.example.common.message.TaskProgress;
import org.example.common.model.TaskStatus;
import org.example.coordinator.db.TaskRepository;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.leader.LeaderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Worker events -> state machine. Every handler is idempotent: the UPDATE only matches the current
 * attempt, the assigned worker and the expected state, so duplicates and stale results do nothing.
 */
@Service
public class TaskEventHandler {

    private static final Logger log = LoggerFactory.getLogger(TaskEventHandler.class);

    private final TaskRepository tasks;
    private final LeaderService leader;
    private final BillingService billing;

    public TaskEventHandler(TaskRepository tasks, LeaderService leader, BillingService billing) {
        this.tasks = tasks;
        this.leader = leader;
        this.billing = billing;
    }

    @Transactional
    public void started(Envelope env) {
        if (!hasTask(env)) {
            return;
        }
        if (tasks.markRunning(env.taskId(), env.attempt(), env.workerId())) {
            tasks.addEvent(env.taskId(), env.attempt(), leader.term(), "RUNNING", "Started on " + env.workerId());
        } else {
            ignored(env);
        }
    }

    @Transactional
    public void progress(Envelope env) {
        if (!hasTask(env)) {
            return;
        }
        TaskRow t = tasks.find(env.taskId()).orElse(null);
        if (t == null || t.attempt() != env.attempt() || t.status() != TaskStatus.RUNNING) {
            ignored(env);
            return;
        }
        TaskProgress p = env.payloadAs(TaskProgress.class);
        String lines = p.logLines() == null ? "" : String.join(" | ", p.logLines());
        tasks.addEvent(env.taskId(), env.attempt(), leader.term(), "PROGRESS", p.percent() + "% " + lines);
    }

    @Transactional
    public void completed(Envelope env) {
        if (!hasTask(env)) {
            return;
        }
        TaskCompleted p = env.payloadAs(TaskCompleted.class);
        if (tasks.markFinished(env.taskId(), env.attempt(), env.workerId(), TaskStatus.COMPLETED, p.resultFileId())) {
            tasks.addEvent(env.taskId(), env.attempt(), leader.term(), "COMPLETED",
                    "Exit " + p.exitCode() + " in " + p.durationMs() + " ms: " + p.message());
            billing.bill(env.taskId());
            log.info("Task {} COMPLETED on {}", env.taskId(), env.workerId());
        } else {
            ignored(env);
        }
    }

    @Transactional
    public void failed(Envelope env) {
        if (!hasTask(env)) {
            return;
        }
        TaskFailed p = env.payloadAs(TaskFailed.class);
        if (tasks.markFinished(env.taskId(), env.attempt(), env.workerId(), TaskStatus.FAILED, null)) {
            tasks.addEvent(env.taskId(), env.attempt(), leader.term(), "FAILED",
                    p.reason() + " (exit " + p.exitCode() + "): " + p.message());
            // The attempt consumed its reserved resources, so it is billed even though it failed.
            billing.bill(env.taskId());
            log.warn("Task {} FAILED on {}: {}", env.taskId(), env.workerId(), p.reason());
            // A failure is NOT retried. Only LOST tasks are (week 3).
        } else {
            ignored(env);
        }
    }

    private static boolean hasTask(Envelope env) {
        if (env.taskId() == null) {
            log.warn("{} without taskId from {} dropped", env.type(), env.workerId());
            return false;
        }
        return true;
    }

    private static void ignored(Envelope env) {
        log.info("Ignored {} for task {} attempt {} from {} (duplicate, stale attempt, wrong worker or illegal transition)",
                env.type(), env.taskId(), env.attempt(), env.workerId());
    }
}
