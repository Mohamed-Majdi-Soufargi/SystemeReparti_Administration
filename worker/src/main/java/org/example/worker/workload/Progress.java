package org.example.worker.workload;

/** Prints "PROGRESS n" on stdout at every 10% step. The agent turns these lines into TASK_PROGRESS events. */
final class Progress {

    private int next = 10;

    void update(long done, long total) {
        int pct = total <= 0 ? 100 : (int) Math.min(100, done * 100 / total);
        while (next <= 100 && pct >= next) {
            System.out.println("PROGRESS " + next);
            System.out.flush();
            next += 10;
        }
    }
}
