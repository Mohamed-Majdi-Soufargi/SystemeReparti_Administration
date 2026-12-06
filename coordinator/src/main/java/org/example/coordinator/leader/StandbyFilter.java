package org.example.coordinator.leader;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The standby answers every /api request with 503 and X-Coordinator-Role: STANDBY (contracts section 6),
 * except GET /api/leader. Clients (nginx, workers) then try the other coordinator.
 * Ordered before JwtAuthFilter: a standby rejects before any token is checked.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class StandbyFilter extends OncePerRequestFilter {

    private final LeaderService leader;

    public StandbyFilter(LeaderService leader) {
        this.leader = leader;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/api/") || path.equals("/api/leader");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (leader.isLeader()) {
            response.setHeader("X-Coordinator-Role", "LEADER");
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(503);
        response.setHeader("X-Coordinator-Role", "STANDBY");
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"STANDBY\",\"message\":\"This coordinator is a standby, use the leader\"}");
    }
}
