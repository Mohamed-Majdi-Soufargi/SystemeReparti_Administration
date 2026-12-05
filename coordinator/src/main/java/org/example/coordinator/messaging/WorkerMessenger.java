package org.example.coordinator.messaging;

import org.example.common.message.Envelope;
import org.example.common.message.MessageType;
import org.example.common.message.Queues;
import org.example.common.message.TaskCancel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.stereotype.Component;

/** Coordinator -> worker control messages. */
@Component
public class WorkerMessenger {

    private static final Logger log = LoggerFactory.getLogger(WorkerMessenger.class);

    private final JmsTemplate jms;
    private final long term;

    public WorkerMessenger(JmsTemplate jms, @Value("${marketplace.term:1}") long term) {
        this.jms = jms;
        this.term = term;
    }

    /** Tell a worker to stop one attempt. Safe to send for an attempt it does not run (no-op there). */
    public void sendCancel(String workerName, long taskId, int attempt, String reason) {
        Envelope env = Envelope.of(MessageType.TASK_CANCEL, workerName, taskId, attempt, term, new TaskCancel(reason));
        try {
            jms.convertAndSend(Queues.workerTasks(workerName), env.toJson());
            log.info("TASK_CANCEL sent to {} for task {} attempt {} ({})", workerName, taskId, attempt, reason);
        } catch (RuntimeException e) {
            log.warn("Could not send TASK_CANCEL to {}: {}", workerName, e.getMessage());
        }
    }
}
