package org.example.coordinator.messaging;

import org.example.common.message.Envelope;
import org.example.common.message.Queues;
import org.example.coordinator.service.TaskEventHandler;
import org.example.coordinator.service.WorkerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jms.annotation.JmsListener;
import org.springframework.stereotype.Component;

/**
 * Single consumer of coordinator.events. Dispatches by message type.
 * The container is created stopped (spring.jms.listener.auto-startup=false): EventConsumerGate starts it
 * on the leader only.
 */
@Component
public class CoordinatorEventListener {

    /** Id of the listener container, used by EventConsumerGate. */
    public static final String ID = "coordinatorEvents";

    private static final Logger log = LoggerFactory.getLogger(CoordinatorEventListener.class);

    private final WorkerService workerService;
    private final TaskEventHandler taskEvents;

    public CoordinatorEventListener(WorkerService workerService, TaskEventHandler taskEvents) {
        this.workerService = workerService;
        this.taskEvents = taskEvents;
    }

    @JmsListener(id = ID, destination = Queues.COORDINATOR_EVENTS)
    public void onMessage(String body) {
        Envelope env;
        try {
            env = Envelope.fromJson(body);
        } catch (IllegalArgumentException e) {
            log.warn("Dropping malformed message: {}", e.getMessage());
            return;
        }

        // Any other exception propagates: the broker redelivers and finally moves it to the DLQ.
        switch (env.type()) {
            case WORKER_REGISTER -> workerService.register(env);
            case WORKER_HEARTBEAT -> workerService.heartbeat(env);
            case TASK_STARTED -> taskEvents.started(env);
            case TASK_PROGRESS -> taskEvents.progress(env);
            case TASK_COMPLETED -> taskEvents.completed(env);
            case TASK_FAILED -> taskEvents.failed(env);
            default -> log.debug("Unexpected message type on coordinator.events: {}", env.type());
        }
    }
}
