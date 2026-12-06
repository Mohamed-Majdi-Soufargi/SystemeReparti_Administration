package org.example.coordinator.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.example.common.message.RunningAttempt;
import org.example.common.message.WorkerRegister;
import org.example.common.model.TaskStatus;
import org.example.coordinator.db.TaskRepository;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.leader.LeaderService;
import org.example.coordinator.messaging.WorkerMessenger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Failure recovery:
 *  - a worker goes OFFLINE        -> its SCHEDULED/RUNNING tasks become LOST
 *  - LOST with retries left       -> PENDING again (the scheduler gives it attempt + 1), else FAILED
 *  - SCHEDULED without TASK_STARTED within assignment.start.timeout.sec -> PENDING again
 *  - a worker (re)registers       -> reconcile what it reports with what the database believes
 * Only LOST tasks are retried: a FAILED task (non-zero exit, timeout, OOM) is never retried blindly.
 * Every transition is a compare-and-set on (status, attempt), so running this twice does nothing.
 * Every pass starts with LeaderService.guard(): a coordinator that is not the leader changes nothing.
 */
@Service
public class RecoveryService {

    private static final Logger log = LoggerFactory.getLogger(RecoveryService.class);

    private final TaskRepository tasks;
    private final WorkerMessenger messenger;
    private final TransactionTemplate tx;
    private final LeaderService leader;
    private final int startTimeoutSec;
    private final int ghostGraceSec;

    public RecoveryService(TaskRepository tasks, WorkerMessenger messenger, TransactionTemplate tx,
                           LeaderService leader,
                           @Value("${assignment.start.timeout.sec:10}") int startTimeoutSec,
                           @Value("${reconcile.ghost.grace.sec:5}") int ghostGraceSec) {
        this.tasks = tasks;
        this.messenger = messenger;
        this.tx = tx;
        this.leader = leader;
        this.startTimeoutSec = startTimeoutSec;
        this.ghostGraceSec = ghostGraceSec;
    }

    /**
     * Tasks still SCHEDULED/RUNNING on a worker that is OFFLINE become LOST. Runs every second and
     * is idempotent, so a task is recovered even if an earlier pass failed half-way.
     */
    @Transactional
    public void sweepOfflineWorkers() {
        if (!leader.guard()) {
            return;
        }
        for (TaskRow t : tasks.activeOnOfflineWorkers()) {
            loseTask(t, "worker " + t.workerName() + " is OFFLINE (heartbeat timeout)");
        }
    }

    /** SCHEDULED without TASK_STARTED in time: give the task back, and make sure a late consumer drops it. */
    public void timeoutAssignments() {
        for (TaskRow t : tasks.startTimedOut(startTimeoutSec)) {
            Boolean reverted = tx.execute(status -> {
                if (!leader.guard()) {
                    return false;
                }
                if (!tasks.unschedule(t.id(), t.attempt())) {
                    return false;
                }
                tasks.addEvent(t.id(), t.attempt(), leader.term(), "PENDING", "No TASK_STARTED from " + t.workerName()
                        + " within " + startTimeoutSec + " s, back to the queue");
                return true;
            });
            if (Boolean.TRUE.equals(reverted)) {
                log.warn("Task {} attempt {}: {} did not start it within {} s", t.id(), t.attempt(), t.workerName(), startTimeoutSec);
                if (t.workerName() != null) {
                    // queued behind the assignment: a worker that comes back late cancels it right after
                    messenger.sendCancel(t.workerName(), t.id(), t.attempt(), "ASSIGNMENT_TIMEOUT");
                }
            }
        }
    }

    /** A worker registered (start, reconnect or the periodic refresh). */
    @Transactional
    public void reconcile(WorkerRegister r) {
        if (!leader.guard()) {
            log.debug("Not the leader: reconciliation of {} skipped", r.name());
            return;
        }
        List<RunningAttempt> reported = r.runningAttempts() == null ? List.of() : r.runningAttempts();
        Set<String> keys = new HashSet<>();

        // 1. attempts the worker runs but the coordinator no longer wants -> stop them
        for (RunningAttempt ra : reported) {
            keys.add(ra.taskId() + ":" + ra.attempt());
            TaskRow t = tasks.find(ra.taskId()).orElse(null);
            boolean sameAttempt = t != null && t.attempt() == ra.attempt() && r.name().equals(t.workerName());
            boolean current = sameAttempt && (t.status() == TaskStatus.SCHEDULED || t.status() == TaskStatus.RUNNING);
            boolean justFinished = sameAttempt && t.status() == TaskStatus.COMPLETED;
            if (!current && !justFinished) {
                log.warn("Worker {} still runs task {} attempt {}, which is no longer current: cancelling it",
                        r.name(), ra.taskId(), ra.attempt());
                messenger.sendCancel(r.name(), ra.taskId(), ra.attempt(), "STALE_ATTEMPT");
            }
        }

        // 2. RUNNING tasks the coordinator gives to this worker but it does not report -> they died with it
        for (TaskRow t : tasks.runningOn(r.name(), ghostGraceSec)) {
            if (!keys.contains(t.id() + ":" + t.attempt())) {
                loseTask(t, "worker " + r.name() + " registered without running this attempt (restarted?)");
            }
        }
    }

    /** SCHEDULED/RUNNING -> LOST -> PENDING (retry) or FAILED. Must run inside a transaction. */
    private void loseTask(TaskRow t, String reason) {
        if (!tasks.markLost(t.id(), t.attempt())) {
            return; // already handled
        }
        long term = leader.term();
        tasks.addEvent(t.id(), t.attempt(), term, "LOST", reason);

        int losses = tasks.countEvents(t.id(), "LOST");
        if (losses <= t.maxRetries()) {
            if (tasks.retry(t.id(), t.attempt())) {
                tasks.addEvent(t.id(), t.attempt(), term, "PENDING", "Retry " + losses + " of " + t.maxRetries()
                        + ": back to the queue, attempt " + (t.attempt() + 1) + " next");
            }
            log.warn("Task {} attempt {} LOST ({}): retry {} of {}", t.id(), t.attempt(), reason, losses, t.maxRetries());
        } else {
            if (tasks.failLost(t.id(), t.attempt())) {
                tasks.addEvent(t.id(), t.attempt(), term, "FAILED",
                        "Lost " + losses + " time(s), no retries left (maxRetries " + t.maxRetries() + ")");
            }
            log.warn("Task {} attempt {} LOST ({}): no retries left, FAILED", t.id(), t.attempt(), reason);
        }
    }
}
