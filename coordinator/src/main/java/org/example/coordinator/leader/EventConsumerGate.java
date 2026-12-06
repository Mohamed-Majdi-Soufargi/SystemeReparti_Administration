package org.example.coordinator.leader;

import org.example.coordinator.messaging.CoordinatorEventListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jms.config.JmsListenerEndpointRegistry;
import org.springframework.jms.listener.MessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Only the leader consumes coordinator.events. The listener container is created stopped
 * (spring.jms.listener.auto-startup=false) and started here once this instance holds the lease.
 * A standby never has a consumer, so no message is ever buffered in a coordinator that is not leading.
 * Losing leadership is fail-stop (see LeaderService), so there is no need to stop the container again.
 */
@Component
public class EventConsumerGate {

    private static final Logger log = LoggerFactory.getLogger(EventConsumerGate.class);

    private final JmsListenerEndpointRegistry registry;
    private final LeaderService leader;

    public EventConsumerGate(JmsListenerEndpointRegistry registry, LeaderService leader) {
        this.registry = registry;
        this.leader = leader;
    }

    @Scheduled(fixedDelay = 1000)
    public void sync() {
        if (!leader.isLeader()) {
            return;
        }
        try {
            MessageListenerContainer container = registry.getListenerContainer(CoordinatorEventListener.ID);
            if (container != null && !container.isRunning()) {
                container.start();
                log.info("Consuming coordinator.events (term {})", leader.term());
            }
        } catch (RuntimeException e) {
            log.warn("Could not start the coordinator.events consumer yet, will retry: {}", e.getMessage());
        }
    }
}
