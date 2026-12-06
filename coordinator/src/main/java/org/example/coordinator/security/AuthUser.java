package org.example.coordinator.security;

import org.example.common.model.Role;

/** The caller behind the JWT, set as a request attribute by JwtAuthFilter. */
public record AuthUser(long id, String username, Role role, long departmentId) {}
