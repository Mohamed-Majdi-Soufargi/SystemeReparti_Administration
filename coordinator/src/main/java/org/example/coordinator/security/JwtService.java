package org.example.coordinator.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import javax.crypto.SecretKey;
import org.example.common.model.Role;
import org.example.coordinator.db.UserRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Issues and verifies the HS256 user tokens (contracts section 6). */
@Service
public class JwtService {

    private final SecretKey key;
    private final long ttlSec;

    public JwtService(@Value("${security.jwt.secret}") String secret,
                      @Value("${security.jwt.ttl.sec:28800}") long ttlSec) {
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.ttlSec = ttlSec;
    }

    public String issue(UserRow user) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(user.username())
                .claim("uid", user.id())
                .claim("role", user.role().name())
                .claim("dept", user.departmentId())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSec)))
                .signWith(key)
                .compact();
    }

    /** @throws JwtException when the signature, expiry, or claims are invalid. */
    public AuthUser parse(String token) {
        Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
        return new AuthUser(((Number) claims.get("uid")).longValue(), claims.getSubject(),
                Role.valueOf(claims.get("role", String.class)),
                ((Number) claims.get("dept")).longValue());
    }
}
