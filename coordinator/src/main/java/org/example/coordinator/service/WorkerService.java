package org.example.coordinator.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import org.example.common.message.Envelope;
import org.example.common.message.WorkerHeartbeat;
import org.example.common.message.WorkerRegister;
import org.example.coordinator.db.WorkerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Worker registry: handles WORKER_REGISTER and WORKER_HEARTBEAT. Both are idempotent. */
@Service
public class WorkerService {

    private static final Logger log = LoggerFactory.getLogger(WorkerService.class);

    private final WorkerRepository workers;
    private final RecoveryService recovery;
    private final byte[] token;

    public WorkerService(WorkerRepository workers, RecoveryService recovery,
                         @Value("${marketplace.worker-token}") String token) {
        this.workers = workers;
        this.recovery = recovery;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    public void register(Envelope env) {
        WorkerRegister r = env.payloadAs(WorkerRegister.class);

        byte[] given = r.workerToken() == null ? new byte[0] : r.workerToken().getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(token, given)) {
            log.warn("Registration of '{}' rejected: bad worker token", r.name());
            return;
        }
        if (r.name() == null || !r.name().equals(env.workerId())) {
            log.warn("Registration rejected: envelope workerId '{}' does not match name '{}'", env.workerId(), r.name());
            return;
        }
        Optional<Long> dept = workers.findDepartmentId(r.department());
        if (dept.isEmpty()) {
            log.warn("Registration of '{}' rejected: unknown department '{}'", r.name(), r.department());
            return;
        }

        boolean wasOnline = workers.findStatus(r.name()).map("ONLINE"::equals).orElse(false);
        workers.upsert(r.name(), dept.get(), r.hostname(), r.offerCpuMillis(), r.offerMemMb(), r.maxTasks());
        // the 10 s refresh of a healthy worker is routine: only real (re)registrations are worth a line
        if (wasOnline) {
            log.debug("Worker {} re-registered (refresh)", r.name());
        } else {
            log.info("Worker {} registered: dept {}, offer {}m / {} MB / {} slots, highestTermSeen {}",
                    r.name(), r.department(), r.offerCpuMillis(), r.offerMemMb(), r.maxTasks(), r.highestTermSeen());
        }

        recovery.reconcile(r);
    }

    public void heartbeat(Envelope env) {
        WorkerHeartbeat hb = env.payloadAs(WorkerHeartbeat.class);
        boolean known = workers.recordHeartbeat(env.workerId(), hb.cpuUsedMillis(), hb.memUsedMb(), hb.diskUsedMb());
        if (!known) {
            log.info("Heartbeat from '{}' ignored: unknown or OFFLINE, waiting for it to register again", env.workerId());
        }
    }
}
