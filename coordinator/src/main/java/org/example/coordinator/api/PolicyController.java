package org.example.coordinator.api;

import org.example.common.dto.PolicyRequest;
import org.example.common.dto.PolicyView;
import org.example.common.model.Role;
import org.example.coordinator.scheduler.PolicyService;
import org.example.coordinator.security.AuthUser;
import org.example.coordinator.security.JwtAuthFilter;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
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

    /** ADMIN only (contracts section 6). */
    @PutMapping("/policy")
    public PolicyView put(@RequestAttribute(JwtAuthFilter.ATTR) AuthUser user, @RequestBody PolicyRequest request) {
        if (user.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only ADMIN may change the scheduling policy");
        }
        if (request == null || request.policy() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION", "policy is required");
        }
        try {
            policies.set(request.policy());
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION", e.getMessage());
        }
        return get();
    }
}
