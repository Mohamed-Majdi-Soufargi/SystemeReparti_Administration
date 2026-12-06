package org.example.coordinator.db;

import org.example.common.model.Role;

public record UserRow(long id, String username, String passwordHash, Role role, long departmentId) {}
