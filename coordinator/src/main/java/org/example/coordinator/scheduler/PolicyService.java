package org.example.coordinator.scheduler;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.example.common.model.SchedulerPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Holds the active policy. Switchable at runtime (PUT /api/policy) for the demo and the experiments. */
@Service
public class PolicyService {

    private static final Logger log = LoggerFactory.getLogger(PolicyService.class);

    private final Map<SchedulerPolicy, PlacementPolicy> byId = new EnumMap<>(SchedulerPolicy.class);
    private volatile SchedulerPolicy active;

    public PolicyService(List<PlacementPolicy> policies, @Value("${scheduler.policy:LEAST_LOADED}") String initial) {
        for (PlacementPolicy p : policies) {
            byId.put(p.id(), p);
        }
        SchedulerPolicy start;
        try {
            start = SchedulerPolicy.valueOf(initial.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            start = SchedulerPolicy.LEAST_LOADED;
        }
        this.active = byId.containsKey(start) ? start : byId.keySet().iterator().next();
        log.info("Scheduler policy: {}", active);
    }

    public PlacementPolicy active() {
        return byId.get(active);
    }

    public SchedulerPolicy activeId() {
        return active;
    }

    public List<SchedulerPolicy> available() {
        return List.copyOf(byId.keySet());
    }

    public void set(SchedulerPolicy policy) {
        if (!byId.containsKey(policy)) {
            throw new IllegalArgumentException("Unknown policy " + policy);
        }
        log.info("Scheduler policy changed: {} -> {}", active, policy);
        this.active = policy;
    }
}
