package org.example.coordinator.api;

import org.example.coordinator.leader.LeaderService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** GET /api/leader: answered by both coordinators (the standby filter lets it through). */
@RestController
@RequestMapping("/api/leader")
public class LeaderController {

    private final LeaderService leader;

    public LeaderController(LeaderService leader) {
        this.leader = leader;
    }

    @GetMapping
    public LeaderService.Status get() {
        return leader.status();
    }
}
