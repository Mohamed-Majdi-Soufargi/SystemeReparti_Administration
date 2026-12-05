package org.example.common.dto;

import org.example.common.model.SchedulerPolicy;

/** PUT /api/policy (ADMIN). Response is PolicyView. */
public record PolicyRequest(SchedulerPolicy policy) {}
