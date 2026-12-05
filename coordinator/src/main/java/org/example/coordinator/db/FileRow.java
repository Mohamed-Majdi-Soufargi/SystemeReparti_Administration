package org.example.coordinator.db;

import org.example.common.model.FileKind;

public record FileRow(long id, long taskId, FileKind kind, String path, long size) {}
