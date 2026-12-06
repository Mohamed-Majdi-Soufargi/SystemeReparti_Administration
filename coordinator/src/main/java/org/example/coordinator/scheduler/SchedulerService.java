package org.example.coordinator.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.example.common.message.Envelope;
import org.example.common.message.MessageType;
import org.example.common.message.Queues;
import org.example.common.message.TaskAssignment;
import org.example.coordinator.db.TaskRepository;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.db.WorkerCapacity;
import org.example.coordinator.leader.LeaderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Single-threaded scheduler (Spring's default scheduling pool has one thread, shared with the
 * failure detector). It only acts while this coordinator is the leader. Eligibility uses the
 * reservation ledger (SCHEDULED/RUNNING tasks), never live measurements.
 *
 * Order: priority plus age (aging). Locality: the active policy runs on the submitter's department
 * first, and only if no worker there is eligible on all the other departments.
 * Anti-starvation: a task that waited longer than scheduler.starvation.sec and only lacks free
 * capacity (it fits some online offer) stops lower-ranked tasks from being placed until it fits.
 *
 * Failover: the reservation transaction re-checks the lease (LeaderService.guard) so a deposed leader
 * can never book capacity, and every message and event carries the leader term.
 */
@Service
public class SchedulerService {

    private static final Logger log = LoggerFactory.getLogger(SchedulerService.class);

    private final TaskRepository tasks;
    private final PolicyService policies;
    private final JmsTemplate jms;
    private final TransactionTemplate tx;
    private final LeaderService leader;
    private final double agingSec;
    private final long starvationSec;

    public SchedulerService(TaskRepository tasks, PolicyService policies, JmsTemplate jms, TransactionTemplate tx,
                            LeaderService leader,
                            @Value("${scheduler.aging.sec:60}") double agingSec,
                            @Value("${scheduler.starvation.sec:120}") long starvationSec) {
        this.tasks = tasks;
        this.policies = policies;
        this.jms = jms;
        this.tx = tx;
        this.leader = leader;
        this.agingSec = agingSec;
        this.starvationSec = starvationSec;
    }

    @Scheduled(fixedDelay = 500)
    public void tick() {
        if (!leader.isLeader()) {
            return; // standby: the leader schedules
        }
        List<TaskRow> pending = tasks.pending(50, agingSec);
        if (pending.isEmpty()) {
            return;
        }
        long term = leader.term();
        PlacementPolicy policy = policies.active();
        List<WorkerCapacity> caps = new ArrayList<>(tasks.onlineCapacities());

        for (TaskRow t : pending) {
            List<WorkerCapacity> eligible = new ArrayList<>();
            List<String> rejected = new ArrayList<>();
            for (WorkerCapacity w : caps) {
                String why = rejectionReason(t, w);
                if (why == null) {
                    eligible.add(w);
                } else {
                    rejected.add(w.name() + " (" + why + ")");
                }
            }

            // Locality: own department first, then everybody else.
            List<WorkerCapacity> own = eligible.stream().filter(w -> w.departmentId() == t.departmentId()).toList();
            boolean overflow = own.isEmpty();
            List<WorkerCapacity> pool = overflow ? eligible : own;

            Optional<PlacementPolicy.Choice> pick = pool.isEmpty() ? Optional.empty() : policy.choose(t, pool);
            if (pick.isEmpty()) {
                if (isStarving(t, caps)) {
                    log.info("Task {} has waited too long for capacity: holding back lower-ranked tasks", t.id());
                    break;
                }
                continue; // stays PENDING, tried again next tick
            }
            WorkerCapacity w = pick.get().worker();

            String decision = "Placed on " + w.name() + " by " + policy.id()
                    + (overflow ? " (overflow: own department has no eligible worker)" : " (own department)")
                    + (pick.get().detail().isBlank() ? "" : ": " + pick.get().detail())
                    + (rejected.isEmpty() ? "" : "; rejected: " + String.join("; ", rejected));
            Integer attempt = reserve(t, w, decision, term);
            if (attempt == null) {
                if (!leader.isLeader()) {
                    log.warn("Leadership lost while scheduling, stopping this round");
                    return;
                }
                continue; // someone else changed the task, skip it
            }
            caps.set(caps.indexOf(w), w.reserve(t.reqCpuM(), t.reqMemMb()));
            sendAssignment(t, w, attempt, term);
        }
    }

    private boolean isStarving(TaskRow t, List<WorkerCapacity> caps) {
        if (Duration.between(t.submittedAt(), Instant.now()).toSeconds() < starvationSec) {
            return false;
        }
        // only waiting for capacity, not for a worker that does not exist or is offline
        return caps.stream().anyMatch(w -> w.offerCpuM() >= t.reqCpuM() && w.offerMemMb() >= t.reqMemMb());
    }

    /** Lease check + reservation + attempt increment + decision log, in one DB transaction. */
    private Integer reserve(TaskRow t, WorkerCapacity w, String decision, long term) {
        return tx.execute(status -> {
            if (!leader.guard()) {
                return null; // not (or no longer) the leader: book nothing
            }
            if (!tasks.schedule(t.id(), w.id())) {
                return null;
            }
            int attempt = t.attempt() + 1;
            tasks.addEvent(t.id(), attempt, term, "DECISION", decision);
            tasks.addEvent(t.id(), attempt, term, "SCHEDULED", "Reserved " + t.reqCpuM() + "m / "
                    + t.reqMemMb() + " MB on " + w.name());
            return attempt;
        });
    }

    /** After commit. If the broker refuses, give the task back so it is placed again. */
    private void sendAssignment(TaskRow t, WorkerCapacity w, int attempt, long term) {
        var payload = new TaskAssignment(t.name(), t.type(), t.reqCpuM(), t.reqMemMb(),
                t.timeoutSec(), t.inputFile(), t.parameters());
        Envelope env = Envelope.of(MessageType.TASK_ASSIGNMENT, w.name(), t.id(), attempt, term, payload);
        try {
            jms.convertAndSend(Queues.workerTasks(w.name()), env.toJson());
            log.info("Task {} attempt {} assigned to {} (term {})", t.id(), attempt, w.name(), term);
        } catch (RuntimeException e) {
            log.error("Could not send assignment for task {} to {}: {}", t.id(), w.name(), e.getMessage());
            if (tasks.unschedule(t.id(), attempt)) {
                tasks.addEvent(t.id(), attempt, term, "PENDING",
                        "Assignment to " + w.name() + " could not be sent, back to the queue");
            }
        }
    }

    /** @return null if the worker is eligible, otherwise the reason it is not. */
    static String rejectionReason(TaskRow t, WorkerCapacity w) {
        if (w.freeCpuM() < t.reqCpuM()) {
            return "CPU: need " + t.reqCpuM() + "m, free " + w.freeCpuM() + "m";
        }
        if (w.freeMemMb() < t.reqMemMb()) {
            return "memory: need " + t.reqMemMb() + " MB, free " + w.freeMemMb() + " MB";
        }
        if (w.active() >= w.maxTasks()) {
            return "slots full " + w.active() + "/" + w.maxTasks();
        }
        return null;
    }
}
