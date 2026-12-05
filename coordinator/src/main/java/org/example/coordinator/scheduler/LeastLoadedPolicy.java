package org.example.coordinator.scheduler;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.example.common.model.SchedulerPolicy;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.db.WorkerCapacity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Highest score = wC*C + wM*M + wL*L with C = free CPU / offered CPU, M = free memory / offered
 * memory, L = 1 - running / slots (all measured before the placement). Ties: fewest tasks, then name.
 */
@Component
public class LeastLoadedPolicy implements PlacementPolicy {

    private static final Comparator<WorkerCapacity> TIE_BREAK =
            Comparator.comparingInt(WorkerCapacity::active).thenComparing(WorkerCapacity::name);

    private final double wCpu;
    private final double wMem;
    private final double wSlots;

    public LeastLoadedPolicy(@Value("${scheduler.weights:0.4,0.4,0.2}") String weights) {
        String[] p = weights.split(",");
        this.wCpu = Double.parseDouble(p[0].trim());
        this.wMem = Double.parseDouble(p[1].trim());
        this.wSlots = Double.parseDouble(p[2].trim());
    }

    @Override
    public SchedulerPolicy id() {
        return SchedulerPolicy.LEAST_LOADED;
    }

    @Override
    public Optional<Choice> choose(TaskRow task, List<WorkerCapacity> eligible) {
        WorkerCapacity best = null;
        double bestScore = 0;
        StringBuilder detail = new StringBuilder("scores ");
        for (WorkerCapacity w : eligible) {
            double s = score(w);
            detail.append(w.name()).append(' ').append(String.format(Locale.ROOT, "%.3f", s)).append(", ");
            boolean better = best == null
                    || s > bestScore + 1e-9
                    || (Math.abs(s - bestScore) <= 1e-9 && TIE_BREAK.compare(w, best) < 0);
            if (better) {
                best = w;
                bestScore = s;
            }
        }
        if (best == null) {
            return Optional.empty();
        }
        detail.setLength(detail.length() - 2);
        return Optional.of(new Choice(best, detail.toString()));
    }

    private double score(WorkerCapacity w) {
        double c = (double) w.freeCpuM() / w.offerCpuM();
        double m = (double) w.freeMemMb() / w.offerMemMb();
        double l = 1.0 - (double) w.active() / w.maxTasks();
        return wCpu * c + wMem * m + wSlots * l;
    }
}
