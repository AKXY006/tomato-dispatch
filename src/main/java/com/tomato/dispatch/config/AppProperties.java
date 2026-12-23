package com.tomato.dispatch.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Eval eval,
        Admin admin,
        Cors cors,
        Demo demo,
        Orders orders,
        Riders riders,
        Dispatch dispatch,
        Batching batching,
        Tracking tracking,
        Payments payments) {

    public AppProperties {
        if (dispatch == null) {
            dispatch = new Dispatch(null, 0, 0, 0, null, null, null, 0, 0, null, null, null);
        }
        if (batching == null) {
            batching = new Batching(null, null, null);
        }
        if (tracking == null) {
            tracking = new Tracking(0, 0, null, null);
        }
        if (payments == null) {
            payments = new Payments(null, null);
        }
    }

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

    public record Dispatch(
            Duration offerTtl,
            double radiusKm,
            double defaultLat,
            double defaultLng,
            String queueType,
            Boolean workerEnabled,
            Duration expirySweepInterval,
            int maxCandidates,
            int workerThreads,
            Double surgeRadiusMultiplier,
            Double surgeDemandSupplyRatio,
            Integer surgeMinPendingOrders) {

        public Dispatch {
            if (offerTtl == null) {
                offerTtl = Duration.ofSeconds(30);
            }
            if (radiusKm <= 0.0) {
                radiusKm = 5.0;
            }
            if (defaultLat == 0.0 && defaultLng == 0.0) {
                defaultLat = 12.9716;
                defaultLng = 77.5946;
            }
            if (queueType == null || queueType.isBlank()) {
                queueType = "redis";
            }
            if (workerEnabled == null) {
                workerEnabled = Boolean.TRUE;
            }
            if (expirySweepInterval == null) {
                expirySweepInterval = Duration.ofSeconds(2);
            }
            if (maxCandidates <= 0) {
                maxCandidates = 20;
            }
            if (workerThreads <= 0) {
                workerThreads = 4;
            }
            if (surgeRadiusMultiplier == null || surgeRadiusMultiplier <= 1.0) {
                surgeRadiusMultiplier = 2.0;
            }
            if (surgeDemandSupplyRatio == null || surgeDemandSupplyRatio <= 0.0) {
                surgeDemandSupplyRatio = 0.5;
            }
            if (surgeMinPendingOrders == null || surgeMinPendingOrders < 1) {
                surgeMinPendingOrders = 3;
            }
        }
    }

    public record Batching(Boolean enabled, Integer maxOrders, Double maxDropoffKm) {

        public Batching {
            if (enabled == null) {
                enabled = Boolean.TRUE;
            }
            if (maxOrders == null || maxOrders < 1) {
                maxOrders = 2;
            }
            if (maxDropoffKm == null || maxDropoffKm <= 0.0) {
                maxDropoffKm = 3.0;
            }
        }
    }

    public record Tracking(
            double averageSpeedKmh,
            long handoverBufferSeconds,
            Duration sseTimeout,
            Duration heartbeatInterval) {

        public Tracking {
            if (averageSpeedKmh <= 0.0) {
                averageSpeedKmh = 25.0;
            }
            if (handoverBufferSeconds < 0L) {
                handoverBufferSeconds = 120L;
            }
            if (sseTimeout == null) {
                sseTimeout = Duration.ofMinutes(30);
            }
            if (heartbeatInterval == null) {
                heartbeatInterval = Duration.ofSeconds(15);
            }
        }
    }

    public record Payments(String webhookSecret, Duration replayWindow) {

        public Payments {
            if (replayWindow == null) {
                replayWindow = Duration.ofSeconds(300);
            }
        }
    }
}
