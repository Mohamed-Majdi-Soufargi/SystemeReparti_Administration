package org.example.coordinator.scheduler;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.example.common.model.SchedulerPolicy;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.db.WorkerCapacity;
import org.springframework.stereotype.Component;

/**
 * Smallest leftover capacity after the placement:
 * leftover = (free CPU - task CPU) / offered CPU + (free mem - task mem) / offered mem.
 * Ties: fewest tasks, then name.
 */
@Component
public class BestFitPolicy implements PlacementPolicy {

    private static final Comparator<WorkerCapacity> TIE_BREAK =
            Comparator.comparingInt(WorkerCapacity::active).thenComparing(WorkerCapacity::name);

    @Override
    public SchedulerPolicy id() {
        return SchedulerPolicy.BEST_FIT;
    }

    @Override
    public Optional<Choice> choose(TaskRow task, List<WorkerCapacity> eligible) {
        WorkerCapacity best = null;
        double bestLeft = 0;
        StringBuilder detail = new StringBuilder("leftover ");
        for (WorkerCapacity w : eligible) {
            double left = (double) (w.freeCpuM() - task.reqCpuM()) / w.offerCpuM()
                    + (double) (w.freeMemMb() - task.reqMemMb()) / w.offerMemMb();
            detail.append(w.name()).append(' ').append(String.format(Locale.ROOT, "%.3f", left)).append(", ");
            boolean better = best == null
                    || left < bestLeft - 1e-9
                    || (Math.abs(left - bestLeft) <= 1e-9 && TIE_BREAK.compare(w, best) < 0);
            if (better) {
                best = w;
                bestLeft = left;
            }
        }
        if (best == null) {
            return Optional.empty();
        }
        detail.setLength(detail.length() - 2);
        return Optional.of(new Choice(best, detail.toString()));
    }
}
