package org.example.common.dto;

import org.example.common.model.CoordinatorRole;

/** GET /api/leader */
public record LeaderView(CoordinatorRole role, long term, String holder) {}
