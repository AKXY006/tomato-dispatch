package com.tomato.dispatch.riders;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * High-frequency rider location store backed by Redis GEO in production and an
 * in-memory store in Redis-less unit/integration tests.
 */
public interface LocationStore {

    void updateLocation(UUID riderId, double lat, double lng, Instant timestamp);

    Optional<RiderLocation> getLocation(UUID riderId);

    boolean isOnline(UUID riderId, Instant now, Duration offlineThreshold);

    List<NearbyRider> findNearest(double lat, double lng, double radiusKm, int limit,
            Instant now, Duration offlineThreshold);

    /**
     * Evicts riders silent for at least {@code offlineThreshold} relative to
     * {@code now}. Returns the number of riders actually marked offline.
     */
    int sweepOffline(Instant now, Duration offlineThreshold);

    void markOffline(UUID riderId);

    long onlineCount(Instant now, Duration offlineThreshold);
}
