package org.example.coordinator.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.example.common.dto.TaskCreatedResponse;
import org.example.common.dto.TaskEventView;
import org.example.common.dto.TaskStatusResponse;
import org.example.common.dto.TaskSubmitRequest;
import org.example.common.model.FileKind;
import org.example.common.model.TaskStatus;
import org.example.common.model.TaskType;
import org.example.coordinator.api.ApiException;
import org.example.coordinator.db.FileRow;
import org.example.coordinator.db.TaskRepository;
import org.example.coordinator.db.TaskRow;
import org.example.coordinator.db.UserRef;
import org.example.coordinator.leader.LeaderService;
import org.example.coordinator.messaging.WorkerMessenger;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
public class TaskService {

    private static final int PAGE_SIZE = 50;

    private final TaskRepository tasks;
    private final FileStorage storage;
    private final WorkerMessenger messenger;
    private final LeaderService leader;

    public TaskService(TaskRepository tasks, FileStorage storage, WorkerMessenger messenger,
                       LeaderService leader) {
        this.tasks = tasks;
        this.storage = storage;
        this.messenger = messenger;
        this.leader = leader;
    }

    /** Validate, store, and queue (or reject) a new task. */
    @Transactional
    public TaskCreatedResponse submit(String username, TaskSubmitRequest req, MultipartFile file) {
        validate(req);
        boolean hasFile = file != null && !file.isEmpty();
        if (needsInput(req.type()) && !hasFile) {
            throw bad(req.type() + " needs an input file (multipart part \"file\")");
        }
        UserRef user = tasks.findUser(username).orElseThrow(() ->
                new ApiException(HttpStatus.UNAUTHORIZED, "UNKNOWN_USER", "Unknown user '" + username + "'"));

        long id = tasks.insert(user.id(), user.departmentId(), req);
        tasks.addEvent(id, 0, leader.term(), "SUBMITTED", "Submitted by " + username);

        if (hasFile) {
            try {
                FileStorage.Stored stored = storage.save(id, FileKind.INPUT, file);
                tasks.setInputFile(id, tasks.insertFile(id, FileKind.INPUT, stored.path(), stored.size()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        if (!tasks.anyWorkerCouldFit(req.requiredCpuMillis(), req.requiredMemMb())) {
            tasks.markValidated(id, TaskStatus.REJECTED);
            tasks.addEvent(id, 0, leader.term(), "REJECTED", "No registered offer can ever fit "
                    + req.requiredCpuMillis() + "m / " + req.requiredMemMb() + " MB");
            return new TaskCreatedResponse(id, TaskStatus.REJECTED);
        }
        tasks.markValidated(id, TaskStatus.PENDING);
        tasks.addEvent(id, 0, leader.term(), "PENDING", "Queued");
        return new TaskCreatedResponse(id, TaskStatus.PENDING);
    }

    public TaskRow get(long id) {
        return tasks.find(id).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Task " + id + " not found"));
    }

    public List<TaskRow> list(TaskStatus status, Long departmentId, int page) {
        return tasks.list(status, departmentId, PAGE_SIZE, Math.max(0, page) * PAGE_SIZE);
    }

    public List<TaskEventView> events(long id) {
        get(id);
        return tasks.events(id);
    }

    public FileRow resultFile(long id) {
        return fileOf(get(id).resultFile(), "Task " + id + " has no result file");
    }

    public FileRow inputFile(long id) {
        return fileOf(get(id).inputFile(), "Task " + id + " has no input file");
    }

    /** Worker uploads the result before sending TASK_COMPLETED. Stale attempts are refused. */
    @Transactional
    public long storeResult(long taskId, int attempt, MultipartFile file) {
        TaskRow t = get(taskId);
        if (t.attempt() != attempt || t.status() != TaskStatus.RUNNING) {
            throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_STATE",
                    "Task " + taskId + " is " + t.status() + " at attempt " + t.attempt()
                            + ", cannot accept a result for attempt " + attempt);
        }
        try {
            FileStorage.Stored stored = storage.save(taskId, FileKind.RESULT, file);
            return tasks.insertFile(taskId, FileKind.RESULT, stored.path(), stored.size());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Any non-terminal state -> CANCELLED. A worker running it is told to kill the process. */
    @Transactional
    public TaskStatusResponse cancel(long id) {
        TaskRow t = get(id);
        if (t.status().isTerminal()) {
            throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_STATE",
                    "Task " + id + " is already " + t.status() + " and cannot be cancelled");
        }
        if (!tasks.cancel(id, t.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "ILLEGAL_STATE", "Task " + id + " just changed state, try again");
        }
        tasks.addEvent(id, t.attempt(), leader.term(), "CANCELLED", "Cancelled by user (was " + t.status() + ")");
        boolean onWorker = t.status() == TaskStatus.SCHEDULED || t.status() == TaskStatus.RUNNING;
        if (onWorker && t.workerName() != null) {
            messenger.sendCancel(t.workerName(), id, t.attempt(), "USER_CANCELLED");
        }
        return new TaskStatusResponse(TaskStatus.CANCELLED);
    }

    private static boolean needsInput(TaskType type) {
        return type == TaskType.CSV_STATS || type == TaskType.FILE_COMPRESS;
    }

    private FileRow fileOf(Long fileId, String notFoundMessage) {
        if (fileId == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", notFoundMessage);
        }
        return tasks.findFile(fileId).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", notFoundMessage));
    }

    private static void validate(TaskSubmitRequest r) {
        if (r == null) {
            throw bad("Missing task body");
        }
        if (r.name() == null || r.name().isBlank()) {
            throw bad("name is required");
        }
        if (r.type() == null) {
            throw bad("type is required (CSV_STATS, FILE_COMPRESS, PRIME_COMPUTE or STRESS)");
        }
        if (r.requiredCpuMillis() <= 0 || r.requiredMemMb() <= 0) {
            throw bad("requiredCpuMillis and requiredMemMb must be > 0");
        }
        if (r.priority() < 1 || r.priority() > 3) {
            throw bad("priority must be 1..3 (3 = most urgent)");
        }
        if (r.timeoutSec() <= 0) {
            throw bad("timeoutSec must be > 0");
        }
        if (r.maxRetries() < 0) {
            throw bad("maxRetries must be >= 0");
        }
    }

    private static ApiException bad(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION", message);
    }
}
