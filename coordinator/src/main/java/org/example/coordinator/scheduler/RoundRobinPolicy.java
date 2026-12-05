package org.example.coordinator.scheduler;

import java.util.List;
import java.util.Optional;
import org.example.common.model.SchedulerPolicy;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.db.WorkerCapacity;
import org.springframework.stereotype.Component;

/** Rotate over the eligible workers (by name): the first one after the previous winner. */
@Component
public class RoundRobinPolicy implements PlacementPolicy {

    private String last = "";

    @Override
    public SchedulerPolicy id() {
        return SchedulerPolicy.ROUND_ROBIN;
    }

    @Override
    public synchronized Optional<Choice> choose(TaskRow task, List<WorkerCapacity> eligible) {
        if (eligible.isEmpty()) {
            return Optional.empty();
        }
        WorkerCapacity pick = eligible.stream()
                .filter(w -> w.name().compareTo(last) > 0)
                .findFirst()
                .orElse(eligible.get(0));
        String detail = last.isEmpty() ? "first turn" : "next after " + last;
        last = pick.name();
        return Optional.of(new Choice(pick, detail));
    }
}
