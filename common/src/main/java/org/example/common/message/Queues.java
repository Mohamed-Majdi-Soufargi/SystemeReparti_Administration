package org.example.common.message;

/** Queue names and delivery constants. See docs/contracts.md section 3. */
public final class Queues {

    /** worker -> coordinator */
    public static final String COORDINATOR_EVENTS = "coordinator.events";

    /** Heartbeats are non-persistent with this TTL. */
    public static final long HEARTBEAT_TTL_MS = 15_000;

    /** coordinator -> one worker */
    public static String workerTasks(String workerId) {
        return "worker." + workerId + ".tasks";
    }

    private Queues() {}
}
