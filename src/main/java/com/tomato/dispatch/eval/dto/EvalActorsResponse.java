package com.tomato.dispatch.eval.dto;

import java.util.List;
import java.util.UUID;

/**
 * Exact contract payload returned by {@code POST /api/eval/actors}:
 * {@code {"riders": [{"id", "token", "capacity"}], "restaurants": [{"id", "token"}], "customers": [{"id", "token"}]}}.
 */
public record EvalActorsResponse(
        List<EvalRider> riders,
        List<EvalActor> restaurants,
        List<EvalActor> customers) {

    public record EvalRider(UUID id, String token, int capacity) {
    }

    public record EvalActor(UUID id, String token) {
    }
}
