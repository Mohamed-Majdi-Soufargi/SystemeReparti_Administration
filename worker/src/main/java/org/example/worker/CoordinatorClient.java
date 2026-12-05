package org.example.worker;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.example.common.message.Json;

/** REST client for file transfer. Tries every coordinator URL; a 503 (STANDBY) means "try the next". */
public final class CoordinatorClient {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<String> baseUrls;
    private final String token;

    public CoordinatorClient(List<String> baseUrls, String token) {
        this.baseUrls = baseUrls;
        this.token = token;
    }

    /** POST /api/tasks/{id}/result?attempt=N. Returns the new file id. */
    public long uploadResult(long taskId, int attempt, Path file) throws IOException, InterruptedException {
        String boundary = "----mkt" + UUID.randomUUID().toString().replace("-", "");
        byte[] head = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + file.getFileName() + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

        IOException last = new IOException("no coordinator URL configured");
        for (String base : baseUrls) {
            BodyPublisher body = BodyPublishers.concat(
                    BodyPublishers.ofByteArray(head), BodyPublishers.ofFile(file), BodyPublishers.ofByteArray(tail));
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/tasks/" + taskId + "/result?attempt=" + attempt))
                    .timeout(Duration.ofSeconds(60))
                    .header("X-Worker-Token", token)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(body)
                    .build();
            try {
                HttpResponse<String> resp = http.send(req, BodyHandlers.ofString());
                if (resp.statusCode() == 503) {
                    last = new IOException(base + " is STANDBY");
                    continue;
                }
                if (resp.statusCode() / 100 != 2) {
                    // a real answer (e.g. 409 stale attempt): do not try other coordinators
                    throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + base + ": " + resp.body());
                }
                return Json.MAPPER.readTree(resp.body()).path("fileId").asLong();
            } catch (IOException e) {
                last = e; // coordinator unreachable: try the next one
            }
        }
        throw last;
    }

    /** GET /api/tasks/{id}/input into target. Used by the file workloads (week 2). */
    public void downloadInput(long taskId, Path target) throws IOException, InterruptedException {
        IOException last = new IOException("no coordinator URL configured");
        for (String base : baseUrls) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/tasks/" + taskId + "/input"))
                    .timeout(Duration.ofSeconds(60))
                    .header("X-Worker-Token", token)
                    .GET()
                    .build();
            try {
                HttpResponse<Path> resp = http.send(req, BodyHandlers.ofFile(target));
                if (resp.statusCode() == 503) {
                    last = new IOException(base + " is STANDBY");
                    continue;
                }
                if (resp.statusCode() / 100 != 2) {
                    throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + base);
                }
                return;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }
}
