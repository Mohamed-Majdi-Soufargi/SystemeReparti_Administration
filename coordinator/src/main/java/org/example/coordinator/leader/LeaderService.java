package org.example.coordinator.leader;

import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Leader election by a lease row in PostgreSQL (table leader_lease, one row, name = 'coordinator').
 *
 * - Every coordinator instance tries to take or renew the lease every leader.renew.sec (2 s). One atomic
 *   UPDATE decides: it succeeds if we already hold the lease, nobody holds it, or it has expired. The
 *   database clock is used, so the instances need no synchronized clocks.
 * - Taking the lease from somebody else increments the term (the fencing token). Every instance gets a new
 *   random id at each process start, so a restarted coordinator also gets a new term.
 * - A lease lasts leader.lease.sec (6 s). The leader also fences itself locally: it stops acting one second
 *   before its lease can expire, even if the database cannot be reached or the JVM was paused.
 * - guard() runs inside every scheduling/recovery transaction and takes a row lock on the lease. A
 *   coordinator that lost the lease can no longer write, and a takeover waits for in-flight transactions.
 * - A leader that loses the lease exits (fail-stop). Docker restarts it as a standby, with no stale state.
 */
@Component
public class LeaderService {

    public record Status(String role, long term, String holder, String instance) {}

    private static final Logger log = LoggerFactory.getLogger(LeaderService.class);

    private static final String ACQUIRE = """
            UPDATE leader_lease
            SET holder = ?,
                term = CASE WHEN holder = ? THEN term ELSE term + 1 END,
                expires_at = now() + ? * interval '1 second'
            WHERE name = 'coordinator' AND (holder = ? OR holder IS NULL OR expires_at < now())
            RETURNING term
            """;

    private final JdbcTemplate jdbc;
    private final String instance;
    private final int leaseSec;
    private final int renewSec;
    private final int graceSec;
    private final boolean exitOnLoss;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "leader-lease");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean leader;
    private volatile long term;
    private volatile long deadlineNanos;     // local self-fence: no action after this instant
    private volatile long graceUntilNanos;   // failure detection waits until this instant after a takeover

    public LeaderService(JdbcTemplate jdbc,
                         @Value("${marketplace.instance-id:coordinator}") String idPrefix,
                         @Value("${leader.lease.sec:6}") int leaseSec,
                         @Value("${leader.renew.sec:2}") int renewSec,
                         @Value("${leader.grace.sec:15}") int graceSec,
                         @Value("${leader.exit.on.loss:true}") boolean exitOnLoss) {
        this.jdbc = jdbc;
        this.instance = idPrefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        this.leaseSec = leaseSec;
        this.renewSec = renewSec;
        this.graceSec = graceSec;
        this.exitOnLoss = exitOnLoss;
    }

    /** Started when the application is fully up, so the JMS consumer gate and the scheduler exist. */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        jdbc.update("INSERT INTO leader_lease(name, holder, term) VALUES ('coordinator', NULL, 0) ON CONFLICT (name) DO NOTHING");
        executor.scheduleWithFixedDelay(this::renewSafely, 0, renewSec, TimeUnit.SECONDS);
        log.info("Coordinator instance {} competes for the lease (lease {} s, renew {} s, grace {} s)",
                instance, leaseSec, renewSec, graceSec);
    }

    // ---- state read by the rest of the application ----

    /** True only while this instance holds a valid lease (and has renewed it recently enough). */
    public boolean isLeader() {
        return leader && System.nanoTime() - deadlineNanos < 0;
    }

    /** The current term; the fencing token stamped on every coordinator message and event. */
    public long term() {
        return term;
    }

    /** False for graceSec after a takeover: heartbeats stored in the database are stale until workers report again. */
    public boolean graceOver() {
        return isLeader() && System.nanoTime() - graceUntilNanos >= 0;
    }

    public String instance() {
        return instance;
    }

    /**
     * Must be called inside a database transaction that is about to change scheduling or recovery state.
     * Re-checks the lease in the database and keeps a shared row lock until the transaction ends, so a
     * coordinator that lost the lease cannot commit, and a takeover waits for transactions in flight.
     */
    public boolean guard() {
        if (!isLeader()) {
            return false;
        }
        List<Integer> rows = jdbc.queryForList("""
                SELECT 1 FROM leader_lease
                WHERE name = 'coordinator' AND holder = ? AND term = ? AND expires_at > now()
                FOR SHARE
                """, Integer.class, instance, term);
        return !rows.isEmpty();
    }

    /** For GET /api/leader: our own role plus the holder and term currently recorded in the database. */
    public Status status() {
        String role = isLeader() ? "LEADER" : "STANDBY";
        try {
            Map<String, Object> row = jdbc.queryForMap("SELECT holder, term FROM leader_lease WHERE name = 'coordinator'");
            Object holder = row.get("holder");
            return new Status(role, ((Number) row.get("term")).longValue(),
                    holder == null ? null : holder.toString(), instance);
        } catch (RuntimeException e) {
            return new Status(role, term, null, instance);
        }
    }

    // ---- lease renewal ----

    private void renewSafely() {
        try {
            renew();
        } catch (Throwable t) { // never let the executor die: a dead renewer would silently end the leadership
            log.error("Lease renewal failed unexpectedly", t);
        }
    }

    private void renew() {
        long started = System.nanoTime();
        List<Long> rows;
        try {
            rows = jdbc.queryForList(ACQUIRE, Long.class, instance, instance, leaseSec, instance);
        } catch (RuntimeException e) {
            log.warn("Cannot reach the database to renew the lease: {}", e.getMessage());
            if (leader && System.nanoTime() - deadlineNanos >= 0) {
                lost("the lease could not be renewed before it expired (database unreachable)");
            }
            return;
        }
        if (rows.isEmpty()) { // somebody else holds a valid lease
            if (leader) {
                lost("another coordinator holds the lease");
            }
            return;
        }
        long newTerm = rows.get(0);
        deadlineNanos = started + TimeUnit.SECONDS.toNanos(Math.max(1, leaseSec - 1));
        if (!leader) {
            term = newTerm;
            graceUntilNanos = started + TimeUnit.SECONDS.toNanos(graceSec);
            leader = true;
            log.info("This coordinator ({}) is now the LEADER, term {}. Failure detection starts in {} s",
                    instance, newTerm, graceSec);
        } else if (newTerm != term) {
            lost("the term changed from " + term + " to " + newTerm + " behind our back");
        }
    }

    private void lost(String reason) {
        leader = false;
        if (exitOnLoss) {
            log.error("Leadership lost ({}). Exiting so that Docker restarts this coordinator as a standby", reason);
            Thread exit = new Thread(() -> System.exit(1), "leader-exit");
            exit.start();
        } else {
            log.error("Leadership lost ({}). Staying up as a standby (leader.exit.on.loss=false)", reason);
        }
    }

    /** Graceful stop (docker stop, SIGTERM): hand the lease over at once instead of making the standby wait. */
    @PreDestroy
    public void release() {
        executor.shutdownNow();
        boolean wasLeader = leader;
        leader = false;
        if (wasLeader) {
            try {
                jdbc.update("UPDATE leader_lease SET expires_at = to_timestamp(0) WHERE name = 'coordinator' AND holder = ? AND term = ?",
                        instance, term);
                log.info("Lease released, a standby can take over at once");
            } catch (RuntimeException e) {
                log.warn("Could not release the lease: {}", e.getMessage());
            }
        }
    }
}
