package org.example.coordinator.scheduler;

import java.util.List;
import java.util.Optional;
import org.example.common.model.SchedulerPolicy;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.db.WorkerCapacity;

/** Strategy interface. Implementations are Spring beans, picked by SchedulerPolicy id. */
public interface PlacementPolicy {

    /** The winner plus a short human explanation that goes into the decision log. */
    record Choice(WorkerCapacity worker, String detail) {}

    SchedulerPolicy id();

    /** @param eligible non-empty, workers that already passed the CPU / memory / slot filter, ordered by name */
    Optional<Choice> choose(TaskRow task, List<WorkerCapacity> eligible);
}
