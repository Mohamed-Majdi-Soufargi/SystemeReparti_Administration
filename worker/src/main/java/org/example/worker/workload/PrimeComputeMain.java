package org.example.worker.workload;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** PRIME_COMPUTE: CPU-bound trial division, counts the primes up to limit. Usage: PrimeComputeMain <limit> <output> */
public final class PrimeComputeMain {

    public static void main(String[] args) throws IOException {
        long limit = Math.max(2, Long.parseLong(args[0]));
        Path out = Path.of(args[1]);
        Progress progress = new Progress();

        long count = 0;
        long largest = 0;
        for (long n = 2; n <= limit; n++) {
            if (isPrime(n)) {
                count++;
                largest = n;
            }
            if ((n & 0xFFFF) == 0) {
                progress.update(n, limit);
            }
        }
        progress.update(limit, limit);
        Files.write(out, List.of("limit=" + limit, "primes=" + count, "largest=" + largest), StandardCharsets.UTF_8);
        System.out.println("DONE primes=" + count);
        System.out.flush();
    }

    private static boolean isPrime(long n) {
        if (n < 4) {
            return n > 1;
        }
        if ((n & 1) == 0) {
            return false;
        }
        for (long d = 3; d * d <= n; d += 2) {
            if (n % d == 0) {
                return false;
            }
        }
        return true;
    }

    private PrimeComputeMain() {}
}
