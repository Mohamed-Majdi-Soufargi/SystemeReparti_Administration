package org.example.common.dto;

import org.example.common.model.TaskStatus;

public record TaskCreatedResponse(long id, TaskStatus status) {}
