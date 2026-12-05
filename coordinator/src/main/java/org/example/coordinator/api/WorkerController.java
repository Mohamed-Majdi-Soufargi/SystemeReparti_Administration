package org.example.coordinator.api;

import java.util.List;
import org.example.common.dto.WorkerView;
import org.example.coordinator.db.WorkerRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class WorkerController {

    private final WorkerRepository workers;

    public WorkerController(WorkerRepository workers) {
        this.workers = workers;
    }

    /** TODO: JWT (any logged-in user) once auth exists. Open for now. */
    @GetMapping("/workers")
    public List<WorkerView> workers() {
        return workers.findAllViews();
    }
}
