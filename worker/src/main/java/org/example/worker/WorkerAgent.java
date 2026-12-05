package org.example.worker;

import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.example.common.message.Envelope;
import org.example.common.message.MessageType;
import org.example.common.message.Queues;
import org.example.common.message.RunningAttempt;
import org.example.common.message.TaskAssignment;
import org.example.common.message.WorkerHeartbeat;
import org.example.common.message.WorkerRegister;

/**
 * Registers, heartbeats every N s, receives assignments and runs them (STRESS only for now).
 * Not yet: other workloads, task cancel, local outbox for events sent while the broker is down.
 */
public final class WorkerAgent {

    private static final Logger log = Logger.getLogger(WorkerAgent.class.getName());

    private final WorkerConfig cfg;
    private final MetricsCollector metrics;
    private final TaskRunner runner;
    private final Instant startedAt = Instant.now();

    private final AtomicLong highestTermSeen = new AtomicLong(0);
    private final Set<String> seenAttempts = ConcurrentHashMap.newKeySet();
    private final Map<String, RunningAttempt> runningAttempts = new ConcurrentHashMap<>();
    private final AtomicInteger runningTasks = new AtomicInteger(0);

    private final Object sendLock = new Object();
    private volatile boolean needRegister = true;
    private volatile Instant lastRegisterAt = Instant.EPOCH;
    /** Re-register this often. Idempotent, and it lets the coordinator reconcile after any silent gap. */
    private static final long REGISTER_REFRESH_SEC = 10;

    private Connection connection;
    private Session producerSession;
    private MessageProducer producer;
    private Session consumerSession;
    private ScheduledExecutorService scheduler;
    private final ExecutorService executor;

    public WorkerAgent(WorkerConfig cfg) {
        this.cfg = cfg;
        this.metrics = new MetricsCollector(cfg.taskDir());
        this.runner = new TaskRunner(cfg, this::sendEvent, new CoordinatorClient(cfg.coordinatorUrls(), cfg.workerToken()));
        this.executor = Executors.newFixedThreadPool(Math.max(1, cfg.maxTasks()), r -> new Thread(r, "task-runner"));
    }

    public void start() throws JMSException {
        log.info("Worker " + cfg.name() + " (dept " + cfg.department() + ") offer "
                + cfg.offerCpuMillis() + "m / " + cfg.offerMemMb() + " MB / " + cfg.maxTasks() + " slots");
        log.info("Metrics source: " + metrics.source());

        var factory = new ActiveMQConnectionFactory(cfg.brokerUrl(), cfg.brokerUser(), cfg.brokerPassword());
        connection = factory.createConnection();
        connection.setExceptionListener(e -> {
            log.warning("Broker connection problem: " + e.getMessage() + " (will re-register)");
            needRegister = true;
        });

        // One session per thread: JMS sessions are not thread-safe.
        producerSession = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
        producer = producerSession.createProducer(producerSession.createQueue(Queues.COORDINATOR_EVENTS));

        consumerSession = connection.createSession(false, Session.CLIENT_ACKNOWLEDGE);
        MessageConsumer consumer =
                consumerSession.createConsumer(consumerSession.createQueue(Queues.workerTasks(cfg.name())));
        consumer.setMessageListener(this::onTaskMessage);

        connection.start();

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "heartbeat"));
        scheduler.scheduleAtFixedRate(this::tick, 0, cfg.heartbeatSec(), TimeUnit.SECONDS);
    }

    public void close() {
        try {
            if (scheduler != null) {
                scheduler.shutdownNow();
            }
            executor.shutdownNow();
            if (connection != null) {
                connection.close();
            }
        } catch (Exception e) {
            log.log(Level.FINE, "Error while closing", e);
        }
    }

    // ---- outgoing ----

    /** Runs every heartbeat period. Never throws: a dead task would silently stop the heartbeats. */
    private void tick() {
        try {
            boolean refresh = Duration.between(lastRegisterAt, Instant.now()).toSeconds() >= REGISTER_REFRESH_SEC;
            if (needRegister || refresh) {
                sendRegister(!needRegister);
                needRegister = false;
                lastRegisterAt = Instant.now();
            }
            sendHeartbeat();
        } catch (Exception e) {
            log.warning("Tick failed: " + e.getMessage() + " (will re-register on next success)");
            needRegister = true;
        }
    }

    private void sendRegister(boolean refresh) throws JMSException {
        var payload = new WorkerRegister(
                cfg.workerToken(), cfg.name(), cfg.department(), cfg.hostname(),
                cfg.offerCpuMillis(), cfg.offerMemMb(), cfg.maxTasks(),
                highestTermSeen.get(),
                new ArrayList<>(runningAttempts.values()));
        send(Envelope.of(MessageType.WORKER_REGISTER, cfg.name(), null, 0, 0, payload), true, 0);
        log.log(refresh ? Level.FINE : Level.INFO, "Sent WORKER_REGISTER");
    }

    private void sendHeartbeat() throws JMSException {
        MetricsCollector.Sample s = metrics.sample();
        var payload = new WorkerHeartbeat(
                s.cpuUsedMillis(), s.memUsedMb(), s.diskUsedMb(),
                runningTasks.get(),
                Duration.between(startedAt, Instant.now()).toSeconds(),
                "OK");
        send(Envelope.of(MessageType.WORKER_HEARTBEAT, cfg.name(), null, 0, 0, payload),
                false, Queues.HEARTBEAT_TTL_MS);
    }

    /** Task events (STARTED, PROGRESS, COMPLETED, FAILED): persistent, 3 tries, same messageId each time. */
    private void sendEvent(MessageType type, long taskId, int attempt, Object payload) {
        Envelope env = Envelope.of(type, cfg.name(), taskId, attempt, 0, payload);
        for (int i = 1; i <= 3; i++) {
            try {
                send(env, true, 0);
                return;
            } catch (JMSException e) {
                log.warning("Sending " + type + " for task " + taskId + " failed (try " + i + "/3): " + e.getMessage());
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        log.severe("Gave up sending " + type + " for task " + taskId + " attempt " + attempt + " (no outbox yet)");
    }

    private void send(Envelope env, boolean persistent, long ttlMs) throws JMSException {
        synchronized (sendLock) {
            TextMessage m = producerSession.createTextMessage(env.toJson());
            producer.send(m,
                    persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT,
                    Message.DEFAULT_PRIORITY,
                    ttlMs);
        }
    }

    // ---- incoming (runs on the consumer session's thread) ----

    private void onTaskMessage(Message message) {
        try {
            Envelope env = Envelope.fromJson(((TextMessage) message).getText());

            // Term fence: ignore anything from a deposed leader.
            if (env.term() < highestTermSeen.get()) {
                log.warning("Ignored " + env.type() + " task " + env.taskId() + ": stale term "
                        + env.term() + " < " + highestTermSeen.get());
                message.acknowledge();
                return;
            }
            highestTermSeen.accumulateAndGet(env.term(), Math::max);

            switch (env.type()) {
                case TASK_ASSIGNMENT -> handleAssignment(env);
                case TASK_CANCEL -> handleCancel(env);
                default -> log.warning("Unexpected message type on task queue: " + env.type());
            }
            message.acknowledge(); // only after the attempt is recorded and handed to the executor
        } catch (IllegalArgumentException e) {
            log.warning("Dropping malformed message: " + e.getMessage());
            ackQuietly(message);
        } catch (Exception e) {
            log.log(Level.SEVERE, "Failed to handle task message, asking for redelivery", e);
            try {
                consumerSession.recover();
            } catch (JMSException ex) {
                log.log(Level.SEVERE, "recover() failed", ex);
            }
        }
    }

    private void handleAssignment(Envelope env) {
        if (env.taskId() == null) {
            log.warning("TASK_ASSIGNMENT without taskId dropped");
            return;
        }
        long taskId = env.taskId();
        int attempt = env.attempt();
        String key = taskId + ":" + attempt;

        if (!seenAttempts.add(key)) {
            log.info("Duplicate assignment " + key + " ignored");
            return;
        }
        TaskAssignment a = env.payloadAs(TaskAssignment.class);
        log.info("Assignment " + key + ": " + a.taskType() + " (" + a.requiredCpuMillis() + "m / "
                + a.requiredMemMb() + " MB)");

        runningAttempts.put(key, new RunningAttempt(taskId, attempt));
        runningTasks.incrementAndGet();
        executor.submit(() -> {
            try {
                runner.run(taskId, attempt, a);
            } finally {
                runningAttempts.remove(key);
                runningTasks.decrementAndGet();
            }
        });
    }

    private void handleCancel(Envelope env) {
        if (env.taskId() == null) {
            return;
        }
        log.info("Cancel received for task " + env.taskId() + " attempt " + env.attempt());
        runner.cancel(env.taskId(), env.attempt());
    }

    private static void ackQuietly(Message m) {
        try {
            m.acknowledge();
        } catch (JMSException ignored) {
            // nothing more to do
        }
    }
}
