package com.tomato.dispatch.ratelimit;

/**
 * Result of a single rate-limit check.
 *
 * @param allowed           whether the request may proceed
 * @param limit             configured request budget for the window
 * @param remaining         requests left in the current window (never negative)
 * @param retryAfterSeconds seconds until the current window resets (0 when allowed)
 * @param resetEpochSeconds epoch second at which the current window resets
 */
public record RateLimitDecision(
        boolean allowed,
        int limit,
        long remaining,
        long retryAfterSeconds,
        long resetEpochSeconds) {

    public static RateLimitDecision allow(int limit, long remaining, long resetEpochSeconds) {
        return new RateLimitDecision(true, limit, Math.max(0, remaining), 0, resetEpochSeconds);
    }

    public static RateLimitDecision reject(int limit, long retryAfterSeconds, long resetEpochSeconds) {
        return new RateLimitDecision(false, limit, 0, Math.max(1, retryAfterSeconds), resetEpochSeconds);
    }
}
