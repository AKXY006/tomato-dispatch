package com.tomato.dispatch.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(Jwt jwt, Eval eval, Admin admin, Cors cors, Demo demo, Orders orders, Riders riders) {

    public record Jwt(String secret, Duration ttl) {
    }

    public record Eval(boolean enabled) {
    }

    public record Admin(String email, String password) {
    }

    public record Cors(String allowedOrigins) {
    }

    public record Demo(boolean enabled, String password) {
    }

    public record Orders(boolean requirePaymentBeforeAccept) {
    }

    public record Riders(
            Duration offlineThreshold,
            int capacity,
            Duration sweepInterval,
            String locationStore,
            Boolean sweepEnabled) {

        public Riders {
            if (offlineThreshold == null) {
                offlineThreshold = Duration.ofSeconds(60);
            }
            if (capacity <= 0) {
                capacity = 3;
            }
            if (sweepInterval == null) {
                sweepInterval = Duration.ofSeconds(10);
            }
            if (locationStore == null || locationStore.isBlank()) {
                locationStore = "redis";
            }
            if (sweepEnabled == null) {
                sweepEnabled = Boolean.TRUE;
            }
        }
    }
}
