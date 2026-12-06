package org.example.coordinator.db;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** credit_ledger writes (stretch goal, contracts section 7). */
@Repository
public class BillingRepository {

    private final JdbcTemplate jdbc;

    public BillingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The finished attempt behind a task, if there is one (started and finished). */
    public Optional<BillableTask> findBillable(long taskId) {
        return jdbc.query("""
                SELECT t.id AS task_id, t.department_id AS from_department, w.department_id AS to_department,
                       t.req_cpu_m, t.req_mem_mb,
                       EXTRACT(EPOCH FROM (t.finished_at - t.started_at)) AS seconds
                FROM tasks t JOIN workers w ON w.id = t.worker_id
                WHERE t.id = ? AND t.started_at IS NOT NULL AND t.finished_at IS NOT NULL
                """,
                (rs, i) -> new BillableTask(rs.getLong("task_id"), rs.getLong("from_department"),
                        rs.getLong("to_department"), rs.getInt("req_cpu_m"), rs.getInt("req_mem_mb"),
                        rs.getDouble("seconds")),
                taskId).stream().findFirst();
    }

    /** One ledger row plus the matching balance transfer between the two departments. */
    public void record(BillableTask task, int amount) {
        jdbc.update("""
                INSERT INTO credit_ledger(task_id, from_department, to_department, amount)
                VALUES (?, ?, ?, ?)
                """, task.taskId(), task.fromDepartment(), task.toDepartment(), amount);
        jdbc.update("UPDATE departments SET credit_balance = credit_balance - ? WHERE id = ?",
                amount, task.fromDepartment());
        jdbc.update("UPDATE departments SET credit_balance = credit_balance + ? WHERE id = ?",
                amount, task.toDepartment());
    }
}
