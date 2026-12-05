package org.example.worker.workload;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * CSV_STATS: streams a CSV (header + comma-separated rows, no quoted commas) and writes row count
 * plus, for each numeric column, count / min / max / mean / stddev. Constant memory.
 * Usage: CsvStatsMain <input.csv> <output.txt>
 */
public final class CsvStatsMain {

    public static void main(String[] args) throws IOException {
        Path in = Path.of(args[0]);
        Path out = Path.of(args[1]);
        long size = Math.max(1, Files.size(in));
        Progress progress = new Progress();

        try (BufferedReader r = Files.newBufferedReader(in, StandardCharsets.UTF_8)) {
            String header = r.readLine();
            if (header == null) {
                System.err.println("empty CSV");
                System.exit(2);
            }
            String[] names = header.split(",", -1);
            int n = names.length;
            long[] count = new long[n];
            long[] nonEmpty = new long[n];
            double[] mean = new double[n];
            double[] m2 = new double[n];
            double[] min = new double[n];
            double[] max = new double[n];
            boolean[] numeric = new boolean[n];
            Arrays.fill(numeric, true);
            Arrays.fill(min, Double.POSITIVE_INFINITY);
            Arrays.fill(max, Double.NEGATIVE_INFINITY);

            long rows = 0;
            long read = header.length() + 1;
            String line;
            while ((line = r.readLine()) != null) {
                read += line.length() + 1;
                rows++;
                String[] f = line.split(",", -1);
                for (int i = 0; i < n && i < f.length; i++) {
                    String v = f[i].trim();
                    if (v.isEmpty()) {
                        continue;
                    }
                    nonEmpty[i]++;
                    if (!numeric[i]) {
                        continue;
                    }
                    try {
                        double x = Double.parseDouble(v);
                        count[i]++;
                        double d = x - mean[i];
                        mean[i] += d / count[i];
                        m2[i] += d * (x - mean[i]);
                        min[i] = Math.min(min[i], x);
                        max[i] = Math.max(max[i], x);
                    } catch (NumberFormatException e) {
                        numeric[i] = false;
                    }
                }
                progress.update(read, size);
            }
            progress.update(size, size);

            List<String> result = new ArrayList<>();
            result.add("rows=" + rows + " columns=" + n);
            for (int i = 0; i < n; i++) {
                if (numeric[i] && count[i] > 0) {
                    double sd = count[i] > 1 ? Math.sqrt(m2[i] / (count[i] - 1)) : 0;
                    result.add(String.format(Locale.ROOT, "%s: numeric count=%d min=%.4f max=%.4f mean=%.4f stddev=%.4f",
                            names[i].trim(), count[i], min[i], max[i], mean[i], sd));
                } else {
                    result.add(names[i].trim() + ": text nonEmpty=" + nonEmpty[i]);
                }
            }
            Files.write(out, result, StandardCharsets.UTF_8);
            System.out.println("DONE rows=" + rows);
            System.out.flush();
        }
    }

    private CsvStatsMain() {}
}
