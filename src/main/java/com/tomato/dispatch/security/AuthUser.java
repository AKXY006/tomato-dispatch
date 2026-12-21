package com.tomato.dispatch.security;

import java.util.UUID;

import com.tomato.dispatch.domain.Role;

/**
 * Lightweight authenticated principal taken from the JWT and the user row.
 */
public record AuthUser(UUID id, String email, Role role) {
}
