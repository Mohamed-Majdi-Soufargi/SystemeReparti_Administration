package org.example.coordinator.db;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.example.common.dto.TaskEventView;
import org.example.common.dto.TaskSubmitRequest;
import org.example.common.message.Json;
import org.example.common.model.FileKind;
import org.example.common.model.TaskStatus;
import org.example.common.model.TaskType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * All task SQL. State changes are compare-and-set UPDATEs (status + attempt in the WHERE clause),
 * so duplicates, stale attempts and races between the scheduler and the JMS listener are no-ops.
 */
@Repository
public class TaskRepository {

    private static final String SELECT = """
            SELECT t.id, t.department_id, t.worker_id, w.name AS worker_name, t.name, t.type, t.status,
                   t.req_cpu_m, t.req_mem_mb, t.priority, t.timeout_sec, t.attempt, t.max_retries,
                   t.parameters::text AS parameters, t.input_file, t.result_file,
                   t.submitted_at, t.started_at, t.finished_at
            FROM tasks t LEFT JOIN workers w ON w.id = t.worker_id
            """;

    private static final RowMapper<TaskRow> TASK_MAPPER = (rs, i) -> new TaskRow(
            rs.getLong("id"),
            rs.getLong("department_id"),
            (Long) rs.getObject("worker_id"),
            rs.getString("worker_name"),
            rs.getString("name"),
            TaskType.valueOf(rs.getString("type")),
            TaskStatus.valueOf(rs.getString("status")),
            rs.getInt("req_cpu_m"),
            rs.getInt("req_mem_mb"),
            rs.getInt("priority"),
            rs.getInt("timeout_sec"),
            rs.getInt("attempt"),
            rs.getInt("max_retries"),
            parseParams(rs.getString("parameters")),
            (Long) rs.getObject("input_file"),
            (Long) rs.getObject("result_file"),
            instant(rs.getTimestamp("submitted_at")),
            instant(rs.getTimestamp("started_at")),
            instant(rs.getTimestamp("finished_at")));

    private final JdbcTemplate jdbc;

    public TaskRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- users ----

    public Optional<UserRef> findUser(String username) {
        return jdbc.query("SELECT id, department_id FROM users WHERE username = ?",
                (rs, i) -> new UserRef(rs.getLong("id"), rs.getLong("department_id")), username)
                .stream().findFirst();
    }

    // ---- create / read ----

    public long insert(long userId, long departmentId, TaskSubmitRequest r) {
        String params;
        try {
            params = Json.MAPPER.writeValueAsString(r.parameters() == null ? Map.of() : r.parameters());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("parameters are not serializable", e);
        }
        Long id = jdbc.queryForObject("""
                INSERT INTO tasks(user_id, department_id, name, type, status, req_cpu_m, req_mem_mb,
                                  priority, timeout_sec, max_retries, parameters)
                VALUES (?, ?, ?, ?, 'SUBMITTED', ?, ?, ?, ?, ?, ?::jsonb)
                RETURNING id
                """, Long.class,
                userId, departmentId, r.name(), r.type().name(), r.requiredCpuMillis(), r.requiredMemMb(),
                r.priority(), r.timeoutSec(), r.maxRetries(), params);
        return id;
    }

    public Optional<TaskRow> find(long id) {
        return jdbc.query(SELECT + " WHERE t.id = ?", TASK_MAPPER, id).stream().findFirst();
    }

    public List<TaskRow> list(TaskStatus status, Long departmentId, int limit, int offset) {
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (status != null) {
            sql.append(" AND t.status = ?");
            args.add(status.name());
        }
        if (departmentId != null) {
            sql.append(" AND t.department_id = ?");
            args.add(departmentId);
        }
        sql.append(" ORDER BY t.id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), TASK_MAPPER, args.toArray());
    }

    /**
     * Rank = priority + waited seconds / agingSec (3 = most urgent). A task gains one priority
     * level every agingSec seconds, so a low-priority task eventually outranks newer urgent ones.
     */
    public List<TaskRow> pending(int limit, double agingSec) {
        return jdbc.query(SELECT + """
                 WHERE t.status = 'PENDING'
                 ORDER BY (t.priority + EXTRACT(EPOCH FROM (now() - t.submitted_at)) / ?) DESC,
                          t.submitted_at, t.id
                 LIMIT ?
                """, TASK_MAPPER, agingSec, limit);
    }

    public boolean anyWorkerCouldFit(int cpuM, int memMb) {
        Boolean b = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM workers WHERE offer_cpu_m >= ? AND offer_mem_mb >= ?)",
                Boolean.class, cpuM, memMb);
        return Boolean.TRUE.equals(b);
    }

    public List<WorkerCapacity> onlineCapacities() {
        return jdbc.query("""
                SELECT w.id, w.name, w.department_id, w.offer_cpu_m, w.offer_mem_mb, w.max_tasks,
                       COALESCE(SUM(t.req_cpu_m), 0)  AS res_cpu,
                       COALESCE(SUM(t.req_mem_mb), 0) AS res_mem,
                       COUNT(t.id)                    AS active
                FROM workers w
                LEFT JOIN tasks t ON t.worker_id = w.id AND t.status IN ('SCHEDULED', 'RUNNING')
                WHERE w.status = 'ONLINE'
                GROUP BY w.id
                ORDER BY w.name
                """, (rs, i) -> new WorkerCapacity(
                rs.getLong("id"), rs.getString("name"), rs.getLong("department_id"),
                rs.getInt("offer_cpu_m"), rs.getInt("offer_mem_mb"), rs.getInt("max_tasks"),
                rs.getInt("res_cpu"), rs.getInt("res_mem"), rs.getInt("active")));
    }

    // ---- state transitions (compare-and-set) ----

    /** SUBMITTED -> PENDING or REJECTED. */
    public boolean markValidated(long id, TaskStatus to) {
        String sql = to == TaskStatus.REJECTED
                ? "UPDATE tasks SET status = 'REJECTED', finished_at = now() WHERE id = ? AND status = 'SUBMITTED'"
                : "UPDATE tasks SET status = 'PENDING' WHERE id = ? AND status = 'SUBMITTED'";
        return jdbc.update(sql, id) == 1;
    }

    /** PENDING -> SCHEDULED: books the worker and increments the attempt, atomically. */
    public boolean schedule(long taskId, long workerId) {
        return jdbc.update("""
                UPDATE tasks SET status = 'SCHEDULED', worker_id = ?, attempt = attempt + 1
                WHERE id = ? AND status = 'PENDING'
                """, workerId, taskId) == 1;
    }

    /** SCHEDULED -> PENDING, used when the assignment could not be sent. */
    public boolean unschedule(long taskId, int attempt) {
        return jdbc.update("""
                UPDATE tasks SET status = 'PENDING', worker_id = NULL
                WHERE id = ? AND attempt = ? AND status = 'SCHEDULED'
                """, taskId, attempt) == 1;
    }

    /** SCHEDULED -> RUNNING, only for the current attempt and the assigned worker. */
    public boolean markRunning(long taskId, int attempt, String workerName) {
        return jdbc.update("""
                UPDATE tasks SET status = 'RUNNING', started_at = now()
                WHERE id = ? AND attempt = ? AND status = 'SCHEDULED'
                  AND worker_id = (SELECT id FROM workers WHERE name = ?)
                """, taskId, attempt, workerName) == 1;
    }

    /** RUNNING -> COMPLETED or FAILED, only for the current attempt and the assigned worker. */
    public boolean markFinished(long taskId, int attempt, String workerName, TaskStatus terminal, Long resultFileId) {
        return jdbc.update("""
                UPDATE tasks SET status = ?, finished_at = now(), result_file = COALESCE(?::bigint, result_file)
                WHERE id = ? AND attempt = ? AND status = 'RUNNING'
                  AND worker_id = (SELECT id FROM workers WHERE name = ?)
                """, terminal.name(), resultFileId, taskId, attempt, workerName) == 1;
    }

    // ---- recovery ----

    /** SCHEDULED/RUNNING tasks whose worker is OFFLINE. */
    public List<TaskRow> activeOnOfflineWorkers() {
        return jdbc.query(SELECT + " WHERE t.status IN ('SCHEDULED', 'RUNNING') AND w.status = 'OFFLINE' ORDER BY t.id",
                TASK_MAPPER);
    }

    /** RUNNING tasks of one worker that started more than graceSec ago. */
    public List<TaskRow> runningOn(String workerName, int graceSec) {
        return jdbc.query(SELECT + """
                 WHERE t.status = 'RUNNING' AND w.name = ?
                   AND t.started_at < now() - ? * interval '1 second'
                """, TASK_MAPPER, workerName, graceSec);
    }

    /** SCHEDULED for longer than timeoutSec without a TASK_STARTED (time of the SCHEDULED event of this attempt). */
    public List<TaskRow> startTimedOut(int timeoutSec) {
        return jdbc.query(SELECT + """
                 WHERE t.status = 'SCHEDULED'
                   AND COALESCE((SELECT MAX(e.created_at) FROM task_events e
                                 WHERE e.task_id = t.id AND e.attempt = t.attempt AND e.event_type = 'SCHEDULED'),
                                now()) < now() - ? * interval '1 second'
                """, TASK_MAPPER, timeoutSec);
    }

    /** SCHEDULED/RUNNING -> LOST. */
    public boolean markLost(long taskId, int attempt) {
        return jdbc.update("""
                UPDATE tasks SET status = 'LOST'
                WHERE id = ? AND attempt = ? AND status IN ('SCHEDULED', 'RUNNING')
                """, taskId, attempt) == 1;
    }

    /** LOST -> PENDING (retries left). The attempt number goes up when the scheduler places it again. */
    public boolean retry(long taskId, int attempt) {
        return jdbc.update("""
                UPDATE tasks SET status = 'PENDING', worker_id = NULL, started_at = NULL
                WHERE id = ? AND attempt = ? AND status = 'LOST'
                """, taskId, attempt) == 1;
    }

    /** LOST -> FAILED (no retries left). */
    public boolean failLost(long taskId, int attempt) {
        return jdbc.update("""
                UPDATE tasks SET status = 'FAILED', finished_at = now()
                WHERE id = ? AND attempt = ? AND status = 'LOST'
                """, taskId, attempt) == 1;
    }

    /** Any non-terminal state -> CANCELLED, only if the task is still in the state the caller saw. */
    public boolean cancel(long taskId, TaskStatus expected) {
        return jdbc.update("""
                UPDATE tasks SET status = 'CANCELLED', finished_at = now()
                WHERE id = ? AND status = ?
                """, taskId, expected.name()) == 1;
    }

    public int countEvents(long taskId, String eventType) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM task_events WHERE task_id = ? AND event_type = ?",
                Integer.class, taskId, eventType);
        return n == null ? 0 : n;
    }

    // ---- events ----

    public void addEvent(long taskId, int attempt, long term, String eventType, String message) {
        jdbc.update("INSERT INTO task_events(task_id, attempt, term, event_type, message) VALUES (?, ?, ?, ?, ?)",
                taskId, attempt, term, eventType, message);
    }

    public List<TaskEventView> events(long taskId) {
        return jdbc.query("""
                SELECT id, attempt, term, event_type, message, created_at
                FROM task_events WHERE task_id = ? ORDER BY id
                """, (rs, i) -> new TaskEventView(
                rs.getLong("id"), rs.getInt("attempt"), rs.getLong("term"),
                rs.getString("event_type"), rs.getString("message"),
                rs.getTimestamp("created_at").toInstant()), taskId);
    }

    // ---- files ----

    public long insertFile(long taskId, FileKind kind, String path, long size) {
        Long id = jdbc.queryForObject(
                "INSERT INTO files(task_id, kind, path, size) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class, taskId, kind.name(), path, size);
        return id;
    }

    public void setInputFile(long taskId, long fileId) {
        jdbc.update("UPDATE tasks SET input_file = ? WHERE id = ?", fileId, taskId);
    }

    public Optional<FileRow> findFile(long fileId) {
        return jdbc.query("SELECT id, task_id, kind, path, size FROM files WHERE id = ?",
                (rs, i) -> new FileRow(rs.getLong("id"), rs.getLong("task_id"),
                        FileKind.valueOf(rs.getString("kind")), rs.getString("path"), rs.getLong("size")),
                fileId).stream().findFirst();
    }

    // ---- helpers ----

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static Map<String, Object> parseParams(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return Json.MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Bad parameters JSON in database: " + json, e);
        }
    }
}
