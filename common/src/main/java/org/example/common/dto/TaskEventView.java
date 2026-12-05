package org.example.common.dto;

import java.time.Instant;

/** GET /api/tasks/{id}/events. Also carries scheduler decisions (eventType = DECISION). */
public record TaskEventView(
        long id,
        int attempt,
        long term,
        String eventType,
        String message,
        Instant createdAt) {}
