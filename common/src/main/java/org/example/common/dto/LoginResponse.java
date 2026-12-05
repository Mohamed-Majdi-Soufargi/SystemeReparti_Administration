package org.example.common.dto;

import org.example.common.model.Role;

public record LoginResponse(String token, Role role, Long departmentId) {}
