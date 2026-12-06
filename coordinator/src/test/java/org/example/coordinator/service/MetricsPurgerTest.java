package org.example.coordinator.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.example.coordinator.db.WorkerRepository;
import org.example.coordinator.leader.LeaderService;
import org.junit.jupiter.api.Test;

class MetricsPurgerTest {

    private final WorkerRepository workers = mock(WorkerRepository.class);
    private final LeaderService leader = mock(LeaderService.class);
    private final MetricsPurger purger = new MetricsPurger(workers, leader, 24);

    @Test
    void standbyDoesNotPurge() {
        when(leader.isLeader()).thenReturn(false);

        purger.purge();

        verifyNoInteractions(workers);
    }

    @Test
    void leaderPurgesWithTheConfiguredRetention() {
        when(leader.isLeader()).thenReturn(true);
        when(workers.purgeMetricsOlderThan(24)).thenReturn(7);

        purger.purge();

        verify(workers).purgeMetricsOlderThan(24);
    }

    @Test
    void aFailedPurgeDoesNotEscape() {
        when(leader.isLeader()).thenReturn(true);
        when(workers.purgeMetricsOlderThan(24)).thenThrow(new RuntimeException("db down"));

        purger.purge();

        verify(workers).purgeMetricsOlderThan(24);
    }
}
