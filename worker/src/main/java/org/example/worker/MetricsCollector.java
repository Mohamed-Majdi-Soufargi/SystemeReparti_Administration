package org.example.worker;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * Measured usage for the heartbeat.
 * Linux: the cgroup v2 of this process (container cgroup in Docker, service cgroup under systemd),
 * so the numbers belong to this worker and not to the shared host.
 * Anything else (Windows dev run): JVM figures, only so the pipeline can be tested.
 */
public final class MetricsCollector {

    public record Sample(int cpuUsedMillis, int memUsedMb, int diskUsedMb) {}

    private final Path taskDir;
    private final Path cgroupDir;
    private long lastUsageUsec = -1;
    private long lastNanos;

    public MetricsCollector(Path taskDir) {
        this.taskDir = taskDir;
        this.cgroupDir = findCgroupDir();
    }

    public String source() {
        return cgroupDir != null ? "cgroup v2 at " + cgroupDir : "JVM fallback (no cgroup v2 found)";
    }

    public synchronized Sample sample() {
        int cpu = 0;
        int mem = 0;
        if (cgroupDir != null) {
            try {
                cpu = cgroupCpuMillis();
                mem = cgroupMemMb();
            } catch (IOException | RuntimeException e) {
                // keep zeros: a failed read must not kill the heartbeat
            }
        } else {
            cpu = jvmCpuMillis();
            mem = jvmMemMb();
        }
        return new Sample(cpu, mem, diskUsedMb());
    }

    // ---- cgroup v2 ----

    private static Path findCgroupDir() {
        Path base = Path.of("/sys/fs/cgroup");
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/cgroup"))) {
                if (line.startsWith("0::")) {
                    String rel = line.substring(3);
                    Path dir = (rel.equals("/") || rel.isEmpty()) ? base : base.resolve(rel.substring(1));
                    if (Files.isReadable(dir.resolve("cpu.stat")) && Files.isReadable(dir.resolve("memory.current"))) {
                        return dir;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // not Linux, or no cgroup v2
        }
        return null;
    }

    /** CPU used since the previous sample, in millicores (usage_usec delta / wall-clock delta). */
    private int cgroupCpuMillis() throws IOException {
        long usage = -1;
        for (String line : Files.readAllLines(cgroupDir.resolve("cpu.stat"))) {
            if (line.startsWith("usage_usec ")) {
                usage = Long.parseLong(line.substring("usage_usec ".length()).trim());
                break;
            }
        }
        if (usage < 0) {
            return 0;
        }
        long now = System.nanoTime();
        int millis = 0;
        if (lastUsageUsec >= 0) {
            double wallUsec = (now - lastNanos) / 1000.0;
            if (wallUsec > 0) {
                millis = (int) Math.round((usage - lastUsageUsec) / wallUsec * 1000.0);
            }
        }
        lastUsageUsec = usage;
        lastNanos = now;
        return Math.max(0, millis);
    }

    private int cgroupMemMb() throws IOException {
        long bytes = Long.parseLong(Files.readString(cgroupDir.resolve("memory.current")).trim());
        return (int) (bytes / (1024 * 1024));
    }

    // ---- JVM fallback ----

    private static int jvmCpuMillis() {
        try {
            var os = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            double load = os.getProcessCpuLoad(); // 0..1 of the whole machine, negative if unknown
            return load < 0 ? 0 : (int) Math.round(load * os.getAvailableProcessors() * 1000);
        } catch (RuntimeException | LinkageError e) {
            return 0;
        }
    }

    private static int jvmMemMb() {
        Runtime rt = Runtime.getRuntime();
        return (int) ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
    }

    // ---- task area ----

    private int diskUsedMb() {
        if (!Files.isDirectory(taskDir)) {
            return 0;
        }
        try (Stream<Path> files = Files.walk(taskDir)) {
            long bytes = files.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
            return (int) (bytes / (1024 * 1024));
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }
}
