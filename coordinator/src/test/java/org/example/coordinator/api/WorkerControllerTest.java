package org.example.coordinator.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.example.common.dto.MetricPoint;
import org.example.coordinator.db.WorkerRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

class WorkerControllerTest {

    private final WorkerRepository workers = mock(WorkerRepository.class);
    private final WorkerController controller = new WorkerController(workers);

    @Test
    void unknownWorkerIs404() {
        when(workers.findStatus("w9")).thenReturn(Optional.empty());
        ApiException e = assertThrows(ApiException.class, () -> controller.metrics("w9", null, null));
        assertEquals(HttpStatus.NOT_FOUND, e.status());
    }

    @Test
    void invertedRangeIs400() {
        when(workers.findStatus("w0")).thenReturn(Optional.of("ONLINE"));
        Instant to = Instant.parse("2026-12-06T10:00:00Z");
        ApiException e = assertThrows(ApiException.class,
                () -> controller.metrics("w0", to.plusSeconds(1), to));
        assertEquals(HttpStatus.BAD_REQUEST, e.status());
    }

    @Test
    void defaultsToTheLastHour() {
        when(workers.findStatus("w0")).thenReturn(Optional.of("ONLINE"));
        MetricPoint point = new MetricPoint(Instant.parse("2026-12-06T10:00:00Z"), 100, 200, 3);
        when(workers.findMetrics(eq("w0"), any(), any())).thenReturn(List.of(point));

        assertEquals(List.of(point), controller.metrics("w0", null, null));

        ArgumentCaptor<Instant> start = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> end = ArgumentCaptor.forClass(Instant.class);
        verify(workers).findMetrics(eq("w0"), start.capture(), end.capture());
        assertEquals(Duration.ofHours(1), Duration.between(start.getValue(), end.getValue()));
    }
}
