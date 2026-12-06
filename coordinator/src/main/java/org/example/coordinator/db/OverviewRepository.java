package org.example.coordinator.db;

import java.util.List;
import org.example.common.dto.DepartmentCapacity;
import org.example.common.dto.OverviewView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OverviewRepository {

    private final JdbcTemplate jdbc;

    public OverviewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public OverviewView overview() {
        List<DepartmentCapacity> departments = jdbc.query("""
                SELECT d.id, d.name, d.credit_balance,
                       COALESCE(SUM(w.offer_cpu_m)  FILTER (WHERE w.status = 'ONLINE'), 0) AS offer_cpu,
                       COALESCE(SUM(w.offer_mem_mb) FILTER (WHERE w.status = 'ONLINE'), 0) AS offer_mem,
                       COALESCE(SUM(r.cpu), 0) AS reserved_cpu,
                       COALESCE(SUM(r.mem), 0) AS reserved_mem,
                       COUNT(w.id) FILTER (WHERE w.status = 'ONLINE') AS online
                FROM departments d
                LEFT JOIN workers w ON w.department_id = d.id
                LEFT JOIN (
                    SELECT worker_id, SUM(req_cpu_m) AS cpu, SUM(req_mem_mb) AS mem
                    FROM tasks WHERE status IN ('SCHEDULED', 'RUNNING') GROUP BY worker_id
                ) r ON r.worker_id = w.id
                GROUP BY d.id, d.name, d.credit_balance
                ORDER BY d.name
                """, (rs, i) -> new DepartmentCapacity(
                rs.getLong("id"), rs.getString("name"),
                rs.getInt("offer_cpu"), rs.getInt("offer_mem"),
                rs.getInt("reserved_cpu"), rs.getInt("reserved_mem"),
                rs.getInt("online"), rs.getInt("credit_balance")));

        return new OverviewView(
                count("SELECT COUNT(*) FROM workers WHERE status = 'ONLINE'"),
                count("SELECT COUNT(*) FROM workers WHERE status <> 'ONLINE'"),
                count("SELECT COUNT(*) FROM tasks WHERE status = 'RUNNING'"),
                count("SELECT COUNT(*) FROM tasks WHERE status = 'PENDING'"),
                departments);
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }
}
