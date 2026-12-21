package com.tomato.dispatch.auth.dto;

import java.time.Instant;
import java.util.UUID;

import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;

public record UserResponse(
        UUID id,
        String email,
        String fullName,
        String phone,
        Role role,
        Instant createdAt) {

    public static UserResponse from(User user) {
        return new UserResponse(
                user.getId(),
                user.getEmail(),
                user.getFullName(),
                user.getPhone(),
                user.getRole(),
                user.getCreatedAt());
    }
}
