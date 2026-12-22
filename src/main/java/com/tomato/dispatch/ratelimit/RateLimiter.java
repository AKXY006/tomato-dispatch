package com.tomato.dispatch.ratelimit;

import java.time.Duration;

/**
 * Atomic fixed-window counter used by the rate-limit filter. Production uses a
 * Redis Lua script so limits are shared across all application instances; tests
 * use an in-memory implementation.
 */
public interface RateLimiter {

    RateLimitDecision tryAcquire(String key, int limit, Duration window);
}
