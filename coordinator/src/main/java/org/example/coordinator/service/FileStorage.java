package org.example.coordinator.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.example.common.model.FileKind;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

/** Task input/result files on the coordinator's disk: <root>/<taskId>/<kind>-<uuid>. */
@Component
public class FileStorage {

    public record Stored(String path, long size) {}

    private final Path root;

    public FileStorage(@Value("${marketplace.storage-dir}") String dir) {
        this.root = Path.of(dir).toAbsolutePath();
    }

    public Stored save(long taskId, FileKind kind, MultipartFile file) throws IOException {
        Path dir = root.resolve(Long.toString(taskId));
        Files.createDirectories(dir);
        Path target = dir.resolve(kind.name().toLowerCase() + "-" + UUID.randomUUID());
        file.transferTo(target);
        return new Stored(target.toString(), Files.size(target));
    }

    public Resource open(String path) {
        return new FileSystemResource(path);
    }
}
