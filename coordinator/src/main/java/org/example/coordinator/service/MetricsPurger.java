package org.example.coordinator.service;

import org.example.coordinator.db.WorkerRepository;
import org.example.coordinator.leader.LeaderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Contracts section 7: metrics is purged after 24 h. Only the leader deletes; a run is cheap and
 * idempotent, so losing leadership between the check and the DELETE is harmless.
 */
@Component
public class MetricsPurger {

    private static final Logger log = LoggerFactory.getLogger(MetricsPurger.class);

    private final WorkerRepository workers;
    private final LeaderService leader;
    private final int retentionHours;

    public MetricsPurger(WorkerRepository workers, LeaderService leader,
                         @Value("${metrics.retention.hours:24}") int retentionHours) {
        this.workers = workers;
        this.leader = leader;
        this.retentionHours = retentionHours;
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 3_600_000)
    public void purge() {
        if (!leader.isLeader()) {
            return;
        }
        try {
            int removed = workers.purgeMetricsOlderThan(retentionHours);
            if (removed > 0) {
                log.info("Purged {} metric points older than {} h", removed, retentionHours);
            }
        } catch (RuntimeException e) {
            // Shared single-threaded scheduler: never let a purge failure kill the other jobs' schedule.
            log.error("Metrics purge failed, will retry on the next run", e);
        }
    }
}
