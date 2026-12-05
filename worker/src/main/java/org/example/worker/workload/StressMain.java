package org.example.worker.workload;

/**
 * The STRESS workload, run as a CHILD PROCESS of the agent (never in the agent's own JVM):
 * holds M MB of memory and burns about cpuMillis of CPU for N seconds (duty cycle over
 * ceil(cpuMillis/1000) threads), so measured load follows what the task declared.
 * Usage: StressMain <seconds> <memMb> [cpuMillis]
 */
public final class StressMain {

    public static void main(String[] args) throws InterruptedException {
        int seconds = Math.max(0, Integer.parseInt(args[0]));
        int memMb = Math.max(0, Integer.parseInt(args[1]));
        int cpuMillis = args.length > 2 ? Math.max(1, Integer.parseInt(args[2])) : 1000;

        byte[][] held = new byte[memMb][];
        for (int i = 0; i < memMb; i++) {
            held[i] = new byte[1024 * 1024];
            java.util.Arrays.fill(held[i], (byte) 1); // touch every page so it is really resident
        }
        System.out.println("HELD " + memMb + " MB");
        System.out.flush();

        int threads = Math.max(1, (cpuMillis + 999) / 1000);
        double duty = Math.min(1.0, cpuMillis / (1000.0 * threads));
        long total = seconds * 1_000_000_000L;
        long start = System.nanoTime();
        long end = start + total;
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> burn(end, duty), "burn-" + i);
            t.setDaemon(true);
            t.start();
        }

        Progress progress = new Progress();
        while (true) {
            long elapsed = System.nanoTime() - start;
            if (elapsed >= total) {
                break;
            }
            progress.update(elapsed, total);
            Thread.sleep(100);
        }
        progress.update(total, total);
        System.out.println("DONE seconds=" + seconds + " memMb=" + memMb + " cpuMillis=" + cpuMillis
                + " held=" + (held.length >= 0));
        System.out.flush();
    }

    /** Busy for duty * 100 ms, idle for the rest, repeated until the deadline. */
    private static void burn(long endNanos, double duty) {
        double sink = 0;
        while (System.nanoTime() < endNanos) {
            long slice = System.nanoTime();
            long busyUntil = slice + (long) (duty * 100_000_000L);
            while (System.nanoTime() < busyUntil) {
                for (int i = 1; i < 1000; i++) {
                    sink += Math.sqrt(i);
                }
            }
            long rest = (slice + 100_000_000L) - System.nanoTime();
            if (rest > 0) {
                try {
                    Thread.sleep(rest / 1_000_000, (int) (rest % 1_000_000));
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
        if (sink < 0) {
            System.out.println(sink); // never true, keeps the JIT from removing the loop
        }
    }

    private StressMain() {}
}
