package com.tomato.dispatch.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for Redis-backed per-subject fixed-window rate limiting on
 * abuse-prone write endpoints.
 */
@ConfigurationProperties(prefix = "app.rate-limit")
public record RateLimitProperties(
        Boolean enabled,
        String store,
        int loginPerMinute,
        int ordersPerMinute,
        int locationPerSecond,
        int supportPerMinute) {

    public RateLimitProperties {
        if (enabled == null) {
            enabled = Boolean.TRUE;
        }
        if (store == null || store.isBlank()) {
            store = "redis";
        }
        if (loginPerMinute <= 0) {
            loginPerMinute = 20;
        }
        if (ordersPerMinute <= 0) {
            ordersPerMinute = 60;
        }
        if (locationPerSecond <= 0) {
            locationPerSecond = 10;
        }
        if (supportPerMinute <= 0) {
            supportPerMinute = 30;
        }
    }
}
