package org.example.coordinator.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.jsonwebtoken.JwtException;
import org.example.common.model.Role;
import org.example.coordinator.db.UserRow;
import org.junit.jupiter.api.Test;

class JwtServiceTest {

    private static final String SECRET = "test-secret-at-least-32-bytes-long-1234";
    private static final UserRow ALICE = new UserRow(2, "alice", "hash", Role.USER, 1);

    @Test
    void roundTripsTheUserClaims() {
        JwtService jwt = new JwtService(SECRET, 3600);
        AuthUser parsed = jwt.parse(jwt.issue(ALICE));
        assertEquals(2, parsed.id());
        assertEquals("alice", parsed.username());
        assertEquals(Role.USER, parsed.role());
        assertEquals(1, parsed.departmentId());
    }

    @Test
    void rejectsATokenSignedWithAnotherSecret() {
        JwtService issuer = new JwtService(SECRET, 3600);
        JwtService other = new JwtService("other-secret-at-least-32-bytes-long-5678", 3600);
        String token = issuer.issue(ALICE);
        assertThrows(JwtException.class, () -> other.parse(token));
    }

    @Test
    void rejectsAnExpiredToken() {
        JwtService jwt = new JwtService(SECRET, -1);
        String token = jwt.issue(ALICE);
        assertThrows(JwtException.class, () -> jwt.parse(token));
    }
}
