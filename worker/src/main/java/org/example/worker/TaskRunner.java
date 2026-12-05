package org.example.worker;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.example.common.message.MessageType;
import org.example.common.message.TaskAssignment;
import org.example.common.message.TaskCompleted;
import org.example.common.message.TaskFailed;
import org.example.common.message.TaskProgress;
import org.example.common.message.TaskStarted;
import org.example.common.model.FailureReason;
import org.example.common.model.TaskType;
import org.example.worker.workload.CsvStatsMain;
import org.example.worker.workload.FileCompressMain;
import org.example.worker.workload.PrimeComputeMain;
import org.example.worker.workload.StressMain;

/**
 * Runs one attempt: STARTED -> download input -> child process (timeout enforced) -> upload result
 * -> COMPLETED / FAILED. Every workload is a separate JVM process, never code in the agent itself.
 * TODO week 3: run as the taskrunner user with prlimit.
 */
public final class TaskRunner {
    /** Where events go (the agent sends them as JMS messages). */
    public interface EventSink {
        void send(MessageType type, long taskId, int attempt, Object payload);
    }

    /** What to launch and where its result ends up. */
    private record Spec(String mainClass, List<String> args, int heapMb, Path resultFile, boolean childWritesResult) {}

    private static final Logger log = Logger.getLogger(TaskRunner.class.getName());

    private final WorkerConfig cfg;
    private final EventSink events;
    private final CoordinatorClient client;

    /** Attempts told to stop (user cancel, stale attempt, assignment timeout) and their live child processes. */
    private final Set<String> cancelled = ConcurrentHashMap.newKeySet();
    private final Map<String, Process> processes = new ConcurrentHashMap<>();

    public TaskRunner(WorkerConfig cfg, EventSink events, CoordinatorClient client) {
        this.cfg = cfg;
        this.events = events;
        this.client = client;
    }

    /**
     * Stop one attempt: kill its process, or remember the order if it has not started yet (a cancel is
     * queued right behind its assignment). A cancelled attempt reports nothing back.
     */
    public void cancel(long taskId, int attempt) {
        String key = taskId + ":" + attempt;
        cancelled.add(key);
        Process p = processes.get(key);
        if (p != null) {
            log.info("Killing task " + key);
            stop(p);
        }
    }

    public void run(long taskId, int attempt, TaskAssignment a) {
        String key = taskId + ":" + attempt;
        Path dir = cfg.taskDir().resolve(taskId + "-" + attempt);
        long startNanos = System.nanoTime();
        try {
            if (cancelled.contains(key)) {
                log.info("Task " + key + " was cancelled before it started");
                return;
            }
            Files.createDirectories(dir);
            events.send(MessageType.TASK_STARTED, taskId, attempt, new TaskStarted(Instant.now()));

            boolean needsInput = a.taskType() == TaskType.CSV_STATS || a.taskType() == TaskType.FILE_COMPRESS;
            if (needsInput && a.inputFileId() == null) {
                fail(taskId, attempt, 1, FailureReason.INPUT_ERROR, a.taskType() + " needs an input file");
                return;
            }
            Path input = null;
            if (a.inputFileId() != null) {
                input = dir.resolve("input");
                try {
                    client.downloadInput(taskId, input);
                } catch (Exception e) {
                    fail(taskId, attempt, 1, FailureReason.INPUT_ERROR, "Could not download input: " + e.getMessage());
                    return;
                }
            }
            execute(taskId, attempt, a, dir, input, startNanos);
        } catch (InterruptedException e) {
            // The worker is shutting down (SIGTERM). Report nothing: the task is not at fault. The
            // coordinator sees the worker go OFFLINE, marks the task LOST and retries it elsewhere.
            Thread.currentThread().interrupt();
            Process running = processes.get(key);
            if (running != null) {
                running.destroyForcibly();
            }
            log.warning("Task " + key + " interrupted: worker shutting down, nothing is reported");
        } catch (Exception e) {
            log.log(Level.SEVERE, "Task " + taskId + " crashed in the worker", e);
            fail(taskId, attempt, 1, FailureReason.NONZERO_EXIT, "Worker error: " + e.getMessage());
        } finally {
            processes.remove(key);
            cancelled.remove(key);
            deleteQuietly(dir);
        }
    }

    private Spec spec(TaskAssignment a, Path dir, Path input) {
        int heap = Math.max(64, a.requiredMemMb());
        return switch (a.taskType()) {
            case STRESS -> {
                int seconds = Math.max(0, intParam(a.parameters(), "seconds", 10));
                int memMb = Math.max(0, intParam(a.parameters(), "memMb", 0));
                yield new Spec(StressMain.class.getName(),
                        List.of(String.valueOf(seconds), String.valueOf(memMb), String.valueOf(a.requiredCpuMillis())),
                        memMb + 64, dir.resolve("result.txt"), false);
            }
            case PRIME_COMPUTE -> {
                long limit = Math.max(2, longParam(a.parameters(), "limit", 3_000_000L));
                Path out = dir.resolve("result.txt");
                yield new Spec(PrimeComputeMain.class.getName(), List.of(String.valueOf(limit), out.toString()),
                        heap, out, true);
            }
            case CSV_STATS -> {
                Path out = dir.resolve("result.txt");
                yield new Spec(CsvStatsMain.class.getName(), List.of(input.toString(), out.toString()), heap, out, true);
            }
            case FILE_COMPRESS -> {
                Path out = dir.resolve("result.gz");
                yield new Spec(FileCompressMain.class.getName(), List.of(input.toString(), out.toString()), heap, out, true);
            }
        };
    }

    private void execute(long taskId, int attempt, TaskAssignment a, Path dir, Path input, long startNanos)
            throws IOException, InterruptedException {
        Spec spec = spec(a, dir, input);

        List<String> cmd = new ArrayList<>(sandboxPrefix(a));
        cmd.addAll(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + spec.heapMb() + "m", "-XX:+UseSerialGC",
                "-XX:+ExitOnOutOfMemoryError", // a Java heap OOM exits with code 3
                "-cp", System.getProperty("java.class.path"),
                spec.mainClass()));
        cmd.addAll(spec.args());

        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String key = taskId + ":" + attempt;
        processes.put(key, p);
        if (cancelled.contains(key)) {
            stop(p); // the cancel arrived while the process was starting
        }
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        Thread reader = new Thread(() -> pump(p, taskId, attempt, lines), "task-" + taskId + "-output");
        reader.start();

        boolean finished = p.waitFor(a.timeoutSec(), TimeUnit.SECONDS);
        if (!finished) {
            stop(p);
            p.waitFor();
        }
        reader.join(2000);
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000;

        if (cancelled.contains(key)) {
            log.info("Task " + key + " was cancelled, nothing is reported");
            return;
        }

        if (!finished) {
            fail(taskId, attempt, -1, FailureReason.TIMEOUT, "Exceeded timeout of " + a.timeoutSec() + " s, killed");
            return;
        }
        int exit = p.exitValue();
        if (exit == 0) {
            complete(taskId, attempt, a, spec, lines, durationMs);
        } else if (exit == 124) {
            fail(taskId, attempt, exit, FailureReason.TIMEOUT, "Exceeded timeout of " + a.timeoutSec() + " s (timeout)");
        } else if (exit == 152) {
            fail(taskId, attempt, exit, FailureReason.TIMEOUT, "CPU time limit exceeded (prlimit --cpu)");
        } else if (exit == 137 || exit == 3) {
            fail(taskId, attempt, exit, FailureReason.OOM_KILLED,
                    "Memory limit exceeded (exit " + exit + (exit == 137 ? ", killed by the kernel" : ", Java heap") + ")");
        } else {
            fail(taskId, attempt, exit, FailureReason.NONZERO_EXIT, "Process exited with code " + exit + lastLine(lines));
        }
    }

    private void complete(long taskId, int attempt, TaskAssignment a, Spec spec, List<String> lines, long durationMs)
            throws IOException {
        if (!spec.childWritesResult()) {
            List<String> result = new ArrayList<>();
            result.add("task " + taskId + " attempt " + attempt + " (" + a.name() + ", " + a.taskType() + ")");
            result.add("worker " + cfg.name() + ", duration " + durationMs + " ms");
            synchronized (lines) {
                result.addAll(lines);
            }
            Files.write(spec.resultFile(), result, StandardCharsets.UTF_8);
        }
        if (!Files.exists(spec.resultFile())) {
            fail(taskId, attempt, 1, FailureReason.NONZERO_EXIT, "Workload finished but produced no result file");
            return;
        }

        Long fileId = null;
        String message = "ok";
        try {
            fileId = client.uploadResult(taskId, attempt, spec.resultFile());
        } catch (Exception e) {
            log.warning("Result upload failed for task " + taskId + ": " + e.getMessage());
            message = "ok, but result upload failed: " + e.getMessage();
        }
        events.send(MessageType.TASK_COMPLETED, taskId, attempt, new TaskCompleted(0, fileId, durationMs, message));
    }

    private void fail(long taskId, int attempt, int exitCode, FailureReason reason, String message) {
        events.send(MessageType.TASK_FAILED, taskId, attempt, new TaskFailed(exitCode, reason, message));
    }

    /** Forwards each output line of the child as a TASK_PROGRESS event. */
    private void pump(Process p, long taskId, int attempt, List<String> lines) {
        int pct = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                lines.add(line);
                if (line.startsWith("PROGRESS ")) {
                    try {
                        pct = Integer.parseInt(line.substring("PROGRESS ".length()).trim());
                    } catch (NumberFormatException ignored) {
                        // keep the last percentage
                    }
                }
                events.send(MessageType.TASK_PROGRESS, taskId, attempt, new TaskProgress(pct, List.of(line)));
            }
        } catch (IOException e) {
            // stream closed because the process ended or was killed
        }
    }

    /**
     * Linux node: the task runs as the unprivileged sandbox user, under a wall-clock timeout and kernel resource
     * limits (CPU seconds, processes, open files, file size). Docker workers: no prefix.
     * sudoers lets the agent run only /usr/bin/timeout and /usr/bin/prlimit as that user.
     */
    private List<String> sandboxPrefix(TaskAssignment a) {
        if (cfg.sandboxUser().isBlank()) {
            return List.of();
        }
        return List.of("sudo", "-n", "-u", cfg.sandboxUser(),
                "/usr/bin/timeout", "-k", "3", String.valueOf(a.timeoutSec()),
                "/usr/bin/prlimit",
                "--cpu=" + (a.timeoutSec() + 10),
                "--nproc=" + cfg.prlimitNproc(),
                "--nofile=" + cfg.prlimitNofile(),
                "--fsize=" + (cfg.prlimitFsizeMb() * 1024L * 1024L),
                "--");
    }

    /**
     * Stop a task process. Under sudo the child belongs to another user and cannot be killed with SIGKILL
     * from here, so ask politely first (sudo relays SIGTERM to timeout, which relays it to the task),
     * and only then force.
     */
    private void stop(Process p) {
        if (cfg.sandboxUser().isBlank()) {
            p.destroyForcibly();
            return;
        }
        p.destroy();
        try {
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
    }

    private static String lastLine(List<String> lines) {
        synchronized (lines) {
            if (lines.isEmpty()) {
                return "";
            }
            String last = lines.get(lines.size() - 1);
            return ": " + (last.length() > 200 ? last.substring(0, 200) : last);
        }
    }

    private static int intParam(Map<String, Object> params, String key, int def) {
        return (int) longParam(params, key, def);
    }

    private static long longParam(Map<String, Object> params, String key, long def) {
        Object v = params == null ? null : params.get(key);
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                return def;
            }
        }
        return def;
    }

    private static void deleteQuietly(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // cleanup-tasks.sh (week 3) will catch leftovers
                }
            });
        } catch (IOException ignored) {
            // same
        }
    }
}
