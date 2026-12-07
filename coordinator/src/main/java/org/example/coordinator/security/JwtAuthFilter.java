package org.example.coordinator.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Requires "Authorization: Bearer &lt;jwt&gt;" on the user-facing /api endpoints (contracts section 6).
 * Exempt: login, GET /api/leader, the two worker endpoints that authenticate with X-Worker-Token, and
 * GET /api/workers when the request carries that same worker token (the VM healthcheck has no user account).
 * Runs after StandbyFilter, so a standby still answers 503 before any token is checked.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class JwtAuthFilter extends OncePerRequestFilter {

    public static final String ATTR = "authUser";

    private final JwtService jwt;
    private final byte[] workerToken;

    public JwtAuthFilter(JwtService jwt, @Value("${marketplace.worker-token}") String workerToken) {
        this.jwt = jwt;
        this.workerToken = workerToken.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            return true;
        }
        if (path.equals("/api/auth/login") || path.equals("/api/leader")) {
            return true;
        }
        // Worker channels: the token is checked in TaskController against marketplace.worker-token.
        if (path.matches("^/api/tasks/\\d+/input$")) {
            return true;
        }
        return "POST".equals(request.getMethod()) && path.matches("^/api/tasks/\\d+/result$");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if ("GET".equals(request.getMethod()) && "/api/workers".equals(request.getRequestURI())
                && hasWorkerToken(request)) {
            chain.doFilter(request, response);
            return;
        }
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            unauthorized(response, "Missing bearer token");
            return;
        }
        try {
            request.setAttribute(ATTR, jwt.parse(header.substring("Bearer ".length())));
        } catch (RuntimeException e) {
            unauthorized(response, "Invalid or expired token");
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean hasWorkerToken(HttpServletRequest request) {
        String given = request.getHeader("X-Worker-Token");
        return given != null && MessageDigest.isEqual(workerToken, given.getBytes(StandardCharsets.UTF_8));
    }

    private void unauthorized(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader("WWW-Authenticate", "Bearer");
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"UNAUTHORIZED\",\"message\":\"" + message + "\"}");
    }
}
