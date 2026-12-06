package org.example.coordinator.service;

import org.example.coordinator.db.WorkerRepository;
import org.example.coordinator.leader.LeaderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Heartbeat timeouts: ONLINE -> SUSPECT after 10 s, -> OFFLINE after 15 s (configurable). Then recovery
 * runs. All @Scheduled work shares one thread, so this never overlaps the scheduler.
 *
 * Only the leader detects failures. After every takeover (and every start) it waits leader.grace.sec (15 s)
 * first: the heartbeats stored in the database are from before the switch, so without this every healthy
 * worker would look dead and its running tasks would be lost and retried for nothing.
 */
@Component
public class FailureDetector {

    private static final Logger log = LoggerFactory.getLogger(FailureDetector.class);

    private final WorkerRepository workers;
    private final RecoveryService recovery;
    private final LeaderService leader;
    private final int suspectSec;
    private final int offlineSec;
    private long graceLoggedTerm = -1;

    public FailureDetector(WorkerRepository workers, RecoveryService recovery, LeaderService leader,
                           @Value("${worker.suspect.sec:10}") int suspectSec,
                           @Value("${worker.offline.sec:15}") int offlineSec) {
        this.workers = workers;
        this.recovery = recovery;
        this.leader = leader;
        this.suspectSec = suspectSec;
        this.offlineSec = offlineSec;
    }

    @Scheduled(fixedDelay = 1000)
    public void check() {
        if (!leader.isLeader() || !leader.graceOver()) {
            return;
        }
        if (graceLoggedTerm != leader.term()) {
            graceLoggedTerm = leader.term();
            log.info("Takeover grace period over (term {}), failure detection is active", graceLoggedTerm);
        }

        // Offline first, so a worker that jumped past both thresholds is not reported as SUSPECT.
        for (String name : workers.markOffline(offlineSec)) {
            log.warn("Worker {} is OFFLINE (no heartbeat for {} s)", name, offlineSec);
        }
        for (String name : workers.markSuspect(suspectSec)) {
            log.warn("Worker {} is SUSPECT (no heartbeat for {} s)", name, suspectSec);
        }

        try {
            recovery.sweepOfflineWorkers();
        } catch (RuntimeException e) {
            log.error("Recovery sweep failed, will retry next second", e);
        }
        try {
            recovery.timeoutAssignments();
        } catch (RuntimeException e) {
            log.error("Assignment timeout check failed, will retry next second", e);
        }
    }
}
