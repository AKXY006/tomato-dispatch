package com.tomato.dispatch.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class InMemoryRateLimiterTest {

    @Test
    void allowsUpToLimitThenRejectsAndResetsInNextWindow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-24T00:00:00Z"));
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(clock);

        RateLimitDecision first = limiter.tryAcquire("orders:user:1", 2, Duration.ofMinutes(1));
        RateLimitDecision second = limiter.tryAcquire("orders:user:1", 2, Duration.ofMinutes(1));
        RateLimitDecision third = limiter.tryAcquire("orders:user:1", 2, Duration.ofMinutes(1));

        assertTrue(first.allowed());
        assertEquals(2, first.limit());
        assertEquals(1, first.remaining());
        assertTrue(second.allowed());
        assertEquals(0, second.remaining());
        assertFalse(third.allowed());
        assertEquals(0, third.remaining());
        assertEquals(60, third.retryAfterSeconds());

        // A different key keeps its own budget.
        assertTrue(limiter.tryAcquire("orders:user:2", 2, Duration.ofMinutes(1)).allowed());

        // Advance into the next fixed window: the same key is allowed again.
        clock.advance(Duration.ofSeconds(60));
        RateLimitDecision nextWindow = limiter.tryAcquire("orders:user:1", 2, Duration.ofMinutes(1));
        assertTrue(nextWindow.allowed());
        assertEquals(1, nextWindow.remaining());
    }

    static final class MutableClock extends Clock {

        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
        }

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
