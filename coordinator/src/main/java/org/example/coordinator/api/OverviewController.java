package org.example.coordinator.api;

import org.example.common.dto.OverviewView;
import org.example.coordinator.db.OverviewRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class OverviewController {

    private final OverviewRepository overview;

    public OverviewController(OverviewRepository overview) {
        this.overview = overview;
    }

    @GetMapping("/overview")
    public OverviewView overview() {
        return overview.overview();
    }
}
