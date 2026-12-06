package org.example.coordinator.api;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.example.common.dto.MetricPoint;
import org.example.common.dto.WorkerView;
import org.example.coordinator.db.WorkerRepository;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class WorkerController {

    private final WorkerRepository workers;

    public WorkerController(WorkerRepository workers) {
        this.workers = workers;
    }

    /** Any logged-in user (JWT is enforced by JwtAuthFilter). */
    @GetMapping("/workers")
    public List<WorkerView> workers() {
        return workers.findAllViews();
    }

    /** Metric history of one worker (contracts section 6); defaults to the last hour. */
    @GetMapping("/workers/{id}/metrics")
    public List<MetricPoint> metrics(@PathVariable String id,
                                     @RequestParam(required = false) Instant from,
                                     @RequestParam(required = false) Instant to) {
        if (workers.findStatus(id).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Worker '" + id + "' not found");
        }
        Instant end = to == null ? Instant.now() : to;
        Instant start = from == null ? end.minus(Duration.ofHours(1)) : from;
        if (start.isAfter(end)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION", "'from' must not be after 'to'");
        }
        return workers.findMetrics(id, start, end);
    }
}
