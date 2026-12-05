package org.example.coordinator.api;

import org.example.common.dto.PolicyRequest;
import org.example.common.dto.PolicyView;
import org.example.coordinator.scheduler.PolicyService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class PolicyController {

    private final PolicyService policies;

    public PolicyController(PolicyService policies) {
        this.policies = policies;
    }

    @GetMapping("/policy")
    public PolicyView get() {
        return new PolicyView(policies.activeId(), policies.available());
    }

    /** TODO: ADMIN only once JWT exists. Open for now. */
    @PutMapping("/policy")
    public PolicyView put(@RequestBody PolicyRequest request) {
        if (request == null || request.policy() == null) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "VALIDATION", "policy is required");
        }
        try {
            policies.set(request.policy());
        } catch (IllegalArgumentException e) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "VALIDATION", e.getMessage());
        }
        return get();
    }
}
