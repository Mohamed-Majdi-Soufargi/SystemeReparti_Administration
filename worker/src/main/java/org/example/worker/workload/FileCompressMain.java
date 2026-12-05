package org.example.worker.workload;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/** FILE_COMPRESS: gzip the uploaded file. Usage: FileCompressMain <input> <output.gz> */
public final class FileCompressMain {

    public static void main(String[] args) throws IOException {
        Path in = Path.of(args[0]);
        Path out = Path.of(args[1]);
        long total = Files.size(in);
        Progress progress = new Progress();

        try (InputStream is = new BufferedInputStream(Files.newInputStream(in));
             OutputStream os = new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(out)))) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n;
            while ((n = is.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                progress.update(done, total);
            }
        }
        progress.update(total, total);
        long outSize = Files.size(out);
        System.out.println(String.format(Locale.ROOT, "DONE in=%d out=%d ratio=%.3f",
                total, outSize, total == 0 ? 1.0 : (double) outSize / total));
        System.out.flush();
    }

    private FileCompressMain() {}
}
