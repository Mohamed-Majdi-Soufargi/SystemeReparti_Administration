package org.example.coordinator.db;

import java.util.List;
import java.util.Optional;
import org.example.common.model.Role;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class UserRepository {

    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserRow> findByUsername(String username) {
        return jdbc.query("""
                SELECT id, username, password_hash, role, department_id
                FROM users WHERE username = ?
                """,
                (rs, i) -> new UserRow(rs.getLong("id"), rs.getString("username"),
                        rs.getString("password_hash"), Role.valueOf(rs.getString("role")),
                        rs.getLong("department_id")),
                username).stream().findFirst();
    }

    /** Usernames still holding the placeholder hash from deploy/init.sql. */
    public List<String> placeholderUsernames() {
        return jdbc.queryForList("SELECT username FROM users WHERE password_hash = 'CHANGE_ME'", String.class);
    }

    public int replacePlaceholderHash(String username, String hash) {
        return jdbc.update("UPDATE users SET password_hash = ? WHERE username = ? AND password_hash = 'CHANGE_ME'",
                hash, username);
    }
}
