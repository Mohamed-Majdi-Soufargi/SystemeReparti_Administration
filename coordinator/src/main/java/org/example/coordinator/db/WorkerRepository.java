package org.example.coordinator.db;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.example.common.dto.MetricPoint;
import org.example.common.dto.WorkerView;
import org.example.common.model.WorkerStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class WorkerRepository {

    private final JdbcTemplate jdbc;

    public WorkerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Long> findDepartmentId(String name) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM departments WHERE name = ?", Long.class, name);
        return ids.stream().findFirst();
    }

    /** Create the worker or update its offer. Always leaves it ONLINE with a fresh heartbeat. */
    public void upsert(String name, long departmentId, String hostname,
                       int offerCpuM, int offerMemMb, int maxTasks) {
        jdbc.update("""
                INSERT INTO workers(name, department_id, hostname, status, offer_cpu_m, offer_mem_mb, max_tasks, last_heartbeat)
                VALUES (?, ?, ?, 'ONLINE', ?, ?, ?, now())
                ON CONFLICT (name) DO UPDATE SET
                    department_id  = EXCLUDED.department_id,
                    hostname       = EXCLUDED.hostname,
                    status         = 'ONLINE',
                    offer_cpu_m    = EXCLUDED.offer_cpu_m,
                    offer_mem_mb   = EXCLUDED.offer_mem_mb,
                    max_tasks      = EXCLUDED.max_tasks,
                    last_heartbeat = now()
                """, name, departmentId, hostname, offerCpuM, offerMemMb, maxTasks);
    }

    public Optional<String> findStatus(String name) {
        return jdbc.queryForList("SELECT status FROM workers WHERE name = ?", String.class, name)
                .stream().findFirst();
    }

    /** @return false if the worker is unknown or OFFLINE: only a (re)registration brings it back, so it gets reconciled first. */
    public boolean recordHeartbeat(String name, int cpuUsedM, int memUsedMb, int diskUsedMb) {
        int updated = jdbc.update("""
                UPDATE workers
                SET last_heartbeat = now(),
                    status = CASE WHEN status = 'DEGRADED' THEN status ELSE 'ONLINE' END
                WHERE name = ? AND status <> 'OFFLINE'
                """, name);
        if (updated == 0) {
            return false;
        }
        jdbc.update("""
                INSERT INTO metrics(worker_id, cpu_used_m, mem_used_mb, disk_used_mb)
                SELECT id, ?, ?, ? FROM workers WHERE name = ?
                """, cpuUsedM, memUsedMb, diskUsedMb, name);
        return true;
    }

    /** @return names of workers that just became OFFLINE. */
    public List<String> markOffline(int offlineSec) {
        return jdbc.queryForList("""
                UPDATE workers SET status = 'OFFLINE'
                WHERE status <> 'OFFLINE' AND last_heartbeat < now() - ? * interval '1 second'
                RETURNING name
                """, String.class, offlineSec);
    }

    /** @return names of workers that just became SUSPECT. */
    public List<String> markSuspect(int suspectSec) {
        return jdbc.queryForList("""
                UPDATE workers SET status = 'SUSPECT'
                WHERE status IN ('ONLINE', 'DEGRADED') AND last_heartbeat < now() - ? * interval '1 second'
                RETURNING name
                """, String.class, suspectSec);
    }

    /** Metric points of one worker inside [from, to], oldest first (contracts section 6). */
    public List<MetricPoint> findMetrics(String name, Instant from, Instant to) {
        return jdbc.query("""
                SELECT m.collected_at, m.cpu_used_m, m.mem_used_mb, m.disk_used_mb
                FROM metrics m JOIN workers w ON w.id = m.worker_id
                WHERE w.name = ? AND m.collected_at >= ? AND m.collected_at <= ?
                ORDER BY m.collected_at
                """,
                (rs, i) -> new MetricPoint(rs.getTimestamp("collected_at").toInstant(),
                        rs.getInt("cpu_used_m"), rs.getInt("mem_used_mb"), rs.getInt("disk_used_mb")),
                name, Timestamp.from(from), Timestamp.from(to));
    }

    /** Contracts section 7: metrics is purged after the retention window. @return rows deleted. */
    public int purgeMetricsOlderThan(int hours) {
        return jdbc.update("DELETE FROM metrics WHERE collected_at < now() - ? * interval '1 hour'", hours);
    }

    /** Offer vs reserved (SCHEDULED/RUNNING tasks) vs measured (latest heartbeat). */
    public List<WorkerView> findAllViews() {
        return jdbc.query("""
                SELECT w.name, d.name AS department, w.hostname, w.status,
                       w.offer_cpu_m, w.offer_mem_mb, w.max_tasks,
                       COALESCE(r.cpu, 0)     AS reserved_cpu,
                       COALESCE(r.mem, 0)     AS reserved_mem,
                       COALESCE(r.running, 0) AS running,
                       COALESCE(m.cpu_used_m, 0)   AS cpu_used,
                       COALESCE(m.mem_used_mb, 0)  AS mem_used,
                       COALESCE(m.disk_used_mb, 0) AS disk_used,
                       w.last_heartbeat
                FROM workers w
                JOIN departments d ON d.id = w.department_id
                LEFT JOIN (
                    SELECT worker_id,
                           SUM(req_cpu_m)  AS cpu,
                           SUM(req_mem_mb) AS mem,
                           COUNT(*) FILTER (WHERE status = 'RUNNING') AS running
                    FROM tasks
                    WHERE status IN ('SCHEDULED', 'RUNNING')
                    GROUP BY worker_id
                ) r ON r.worker_id = w.id
                LEFT JOIN LATERAL (
                    SELECT cpu_used_m, mem_used_mb, disk_used_mb
                    FROM metrics WHERE worker_id = w.id
                    ORDER BY collected_at DESC LIMIT 1
                ) m ON true
                ORDER BY w.name
                """, (rs, i) -> {
            Timestamp hb = rs.getTimestamp("last_heartbeat");
            return new WorkerView(
                    rs.getString("name"),
                    rs.getString("department"),
                    rs.getString("hostname"),
                    WorkerStatus.valueOf(rs.getString("status")),
                    rs.getInt("offer_cpu_m"),
                    rs.getInt("offer_mem_mb"),
                    rs.getInt("max_tasks"),
                    rs.getInt("reserved_cpu"),
                    rs.getInt("reserved_mem"),
                    rs.getInt("running"),
                    rs.getInt("cpu_used"),
                    rs.getInt("mem_used"),
                    rs.getInt("disk_used"),
                    hb == null ? null : hb.toInstant());
        });
    }
}
