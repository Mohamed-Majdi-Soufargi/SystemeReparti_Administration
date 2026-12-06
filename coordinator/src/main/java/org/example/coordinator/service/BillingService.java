package org.example.coordinator.service;

import org.example.coordinator.db.BillingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Stretch goal (contracts section 7): the department that submitted a task pays the department that
 * ran the worker for it. Price = CPU-seconds and memory-GB-seconds of the attempt, at least 1 credit.
 * Called only by the state-change winner in TaskEventHandler, so duplicate deliveries never double-bill.
 */
@Service
public class BillingService {

    private static final Logger log = LoggerFactory.getLogger(BillingService.class);

    private final BillingRepository ledger;
    private final double cpuRate;
    private final double memRate;

    public BillingService(BillingRepository ledger,
                          @Value("${billing.cpu.rate:1}") double cpuRate,
                          @Value("${billing.mem.rate:1}") double memRate) {
        this.ledger = ledger;
        this.cpuRate = cpuRate;
        this.memRate = memRate;
    }

    public void bill(long taskId) {
        ledger.findBillable(taskId).ifPresent(task -> {
            int amount = amountFor(task.cpuMillis(), task.memMb(), task.seconds(), cpuRate, memRate);
            ledger.record(task, amount);
            log.info("Billed task {}: department {} -> {} = {} credits ({}m, {} MB for {} s)",
                    taskId, task.fromDepartment(), task.toDepartment(), amount,
                    task.cpuMillis(), task.memMb(), task.seconds());
        });
    }

    static int amountFor(int cpuMillis, int memMb, double seconds, double cpuRate, double memRate) {
        double cpuSeconds = cpuMillis / 1000.0 * seconds;
        double gbSeconds = memMb / 1024.0 * seconds;
        return Math.max(1, (int) Math.ceil(cpuSeconds * cpuRate + gbSeconds * memRate));
    }
}
