package org.example.common.dto;

import org.example.common.model.TaskStatus;

/** Response of POST /api/tasks/{id}/cancel. */
public record TaskStatusResponse(TaskStatus status) {}
