package org.example.coordinator.messaging;

import org.example.common.message.Envelope;
import org.example.common.message.MessageType;
import org.example.common.message.Queues;
import org.example.common.message.TaskCancel;
import org.example.coordinator.leader.LeaderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.stereotype.Component;

/** Coordinator -> worker control messages, stamped with the current leader term. */
@Component
public class WorkerMessenger {

    private static final Logger log = LoggerFactory.getLogger(WorkerMessenger.class);

    private final JmsTemplate jms;
    private final LeaderService leader;

    public WorkerMessenger(JmsTemplate jms, LeaderService leader) {
        this.jms = jms;
        this.leader = leader;
    }

    /** Tell a worker to stop one attempt. Safe to send for an attempt it does not run (no-op there). */
    public void sendCancel(String workerName, long taskId, int attempt, String reason) {
        Envelope env = Envelope.of(MessageType.TASK_CANCEL, workerName, taskId, attempt, leader.term(), new TaskCancel(reason));
        try {
            jms.convertAndSend(Queues.workerTasks(workerName), env.toJson());
            log.info("TASK_CANCEL sent to {} for task {} attempt {} ({})", workerName, taskId, attempt, reason);
        } catch (RuntimeException e) {
            log.warn("Could not send TASK_CANCEL to {}: {}", workerName, e.getMessage());
        }
    }
}
