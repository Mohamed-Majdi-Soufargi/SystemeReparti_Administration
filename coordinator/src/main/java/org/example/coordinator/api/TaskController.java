package org.example.coordinator.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.example.common.dto.FileUploadResponse;
import org.example.common.dto.TaskCreatedResponse;
import org.example.common.dto.TaskEventView;
import org.example.common.dto.TaskStatusResponse;
import org.example.common.dto.TaskSubmitRequest;
import org.example.common.dto.TaskView;
import org.example.common.model.TaskStatus;
import org.example.common.model.TaskType;
import org.example.coordinator.db.FileRow;
import org.example.coordinator.security.AuthUser;
import org.example.coordinator.security.JwtAuthFilter;
import org.example.coordinator.service.FileStorage;
import org.example.coordinator.service.TaskService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * User endpoints read the caller from the JWT (JwtAuthFilter); the worker file endpoints check
 * the X-Worker-Token header instead (contracts section 6).
 */
@RestController
@RequestMapping("/api")
public class TaskController {

    private final TaskService service;
    private final FileStorage storage;
    private final byte[] workerToken;

    public TaskController(TaskService service, FileStorage storage,
                          @Value("${marketplace.worker-token}") String workerToken) {
        this.service = service;
        this.storage = storage;
        this.workerToken = workerToken.getBytes(StandardCharsets.UTF_8);
    }

    // ---- users ----

    /** Contract form: multipart with a "task" JSON part and an optional "file" part. */
    @PostMapping(value = "/tasks", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<TaskCreatedResponse> submitMultipart(
            @RequestAttribute(JwtAuthFilter.ATTR) AuthUser user,
            @RequestPart("task") TaskSubmitRequest task,
            @RequestPart(value = "file", required = false) MultipartFile file) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.submit(user, task, file));
    }

    /** Convenience form for workloads without an input file (STRESS, PRIME_COMPUTE). */
    @PostMapping(value = "/tasks", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TaskCreatedResponse> submitJson(
            @RequestAttribute(JwtAuthFilter.ATTR) AuthUser user,
            @RequestBody TaskSubmitRequest task) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.submit(user, task, null));
    }

    @GetMapping("/tasks")
    public List<TaskView> list(@RequestParam(required = false) TaskStatus status,
                               @RequestParam(required = false) Long departmentId,
                               @RequestParam(defaultValue = "0") int page) {
        return service.list(status, departmentId, page).stream().map(t -> t.toView()).toList();
    }

    @GetMapping("/tasks/{id}")
    public TaskView get(@PathVariable long id) {
        return service.get(id).toView();
    }

    @GetMapping("/tasks/{id}/events")
    public List<TaskEventView> events(@PathVariable long id) {
        return service.events(id);
    }

    @PostMapping("/tasks/{id}/cancel")
    public TaskStatusResponse cancel(@PathVariable long id) {
        return service.cancel(id);
    }

    @GetMapping("/tasks/{id}/result")
    public ResponseEntity<Resource> result(@PathVariable long id) {
        FileRow file = service.resultFile(id);
        String ext = service.get(id).type() == TaskType.FILE_COMPRESS ? ".gz" : ".txt";
        return download(file, "task-" + id + "-result" + ext);
    }

    // ---- workers ----

    @GetMapping("/tasks/{id}/input")
    public ResponseEntity<Resource> input(@PathVariable long id,
                                          @RequestHeader(value = "X-Worker-Token", required = false) String token) {
        requireWorker(token);
        return download(service.inputFile(id), "task-" + id + "-input");
    }

    @PostMapping(value = "/tasks/{id}/result", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public FileUploadResponse uploadResult(@PathVariable long id,
                                           @RequestParam int attempt,
                                           @RequestHeader(value = "X-Worker-Token", required = false) String token,
                                           @RequestPart("file") MultipartFile file) {
        requireWorker(token);
        return new FileUploadResponse(service.storeResult(id, attempt, file));
    }

    // ---- helpers ----

    private void requireWorker(String token) {
        byte[] given = token == null ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(workerToken, given)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Bad or missing worker token");
        }
    }

    private ResponseEntity<Resource> download(FileRow file, String filename) {
        Resource resource = storage.open(file.path());
        if (!resource.exists()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "File is missing on disk");
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(resource);
    }
}
