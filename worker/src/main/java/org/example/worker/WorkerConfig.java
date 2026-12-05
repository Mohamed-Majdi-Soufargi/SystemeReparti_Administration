package org.example.worker;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** Worker settings, all from environment variables with dev defaults. */
public record WorkerConfig(
        String name,
        String department,
        String hostname,
        int offerCpuMillis,
        int offerMemMb,
        int maxTasks,
        String brokerUrl,
        String brokerUser,
        String brokerPassword,
        String workerToken,
        int heartbeatSec,
        Path taskDir,
        List<String> coordinatorUrls,
        String sandboxUser,
        int prlimitNproc,
        int prlimitNofile,
        int prlimitFsizeMb) {

    public static WorkerConfig fromEnv() {
        return new WorkerConfig(
                env("WORKER_NAME", "w0"),
                env("WORKER_DEPARTMENT", "A"),
                env("HOSTNAME", localHostName()),
                Integer.parseInt(env("OFFER_CPU_MILLIS", "500")),
                Integer.parseInt(env("OFFER_MEM_MB", "512")),
                Integer.parseInt(env("MAX_TASKS", "1")),
                env("BROKER_URL", "tcp://localhost:61616?ha=true&reconnectAttempts=-1"),
                env("BROKER_USER", "artemis"),
                env("BROKER_PASSWORD", "artemis"),
                env("WORKER_TOKEN", "shared-secret"),
                Integer.parseInt(env("HEARTBEAT_SEC", "5")),
                Path.of(env("TASK_DIR", System.getProperty("java.io.tmpdir") + "/marketplace-tasks")),
                // comma-separated: both coordinators once HA exists; the standby answers 503
                Arrays.asList(env("COORDINATOR_URLS", "http://localhost:8080").split("\\s*,\\s*")),
                // Linux node: run tasks as this unprivileged user through sudo + timeout + prlimit.
                // Empty (the Docker workers): tasks run as the agent's own user.
                env("SANDBOX_USER", ""),
                Integer.parseInt(env("PRLIMIT_NPROC", "256")),
                Integer.parseInt(env("PRLIMIT_NOFILE", "1024")),
                Integer.parseInt(env("PRLIMIT_FSIZE_MB", "512")));
    }

    private static String env(String key, String def) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? def : v;
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
