package com.tomato.dispatch.riders;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Thread-safe in-memory implementation of {@link LocationStore} used when
 * {@code app.riders.location-store=memory} (e.g. MockMvc tests without Redis).
 */
@Component
@ConditionalOnProperty(name = "app.riders.location-store", havingValue = "memory")
public class InMemoryLocationStore implements LocationStore {

    private final ConcurrentHashMap<UUID, RiderLocation> locations = new ConcurrentHashMap<>();

    @Override
    public void updateLocation(UUID riderId, double lat, double lng, Instant timestamp) {
        locations.put(riderId, new RiderLocation(riderId, lat, lng, timestamp));
    }

    @Override
    public Optional<RiderLocation> getLocation(UUID riderId) {
        return Optional.ofNullable(locations.get(riderId));
    }

    @Override
    public boolean isOnline(UUID riderId, Instant now, Duration offlineThreshold) {
        RiderLocation location = locations.get(riderId);
        if (location == null) {
            return false;
        }
        return location.lastSeenAt().toEpochMilli() > cutoffEpochMs(now, offlineThreshold);
    }

    @Override
    public List<NearbyRider> findNearest(double lat, double lng, double radiusKm, int limit,
            Instant now, Duration offlineThreshold) {
        if (limit <= 0 || radiusKm <= 0) {
            return List.of();
        }
        long cutoffMs = cutoffEpochMs(now, offlineThreshold);
        return locations.values().stream()
                .filter(loc -> loc.lastSeenAt().toEpochMilli() > cutoffMs)
                .map(loc -> new NearbyRider(
                        loc.riderId(),
                        loc.lat(),
                        loc.lng(),
                        GeoDistance.haversineKm(lat, lng, loc.lat(), loc.lng()),
                        loc.lastSeenAt()))
                .filter(rider -> rider.distanceKm() <= radiusKm)
                .sorted(Comparator.comparingDouble(NearbyRider::distanceKm)
                        .thenComparing(rider -> rider.riderId().toString()))
                .limit(limit)
                .toList();
    }

    @Override
    public int sweepOffline(Instant now, Duration offlineThreshold) {
        long cutoffMs = cutoffEpochMs(now, offlineThreshold);
        AtomicInteger removed = new AtomicInteger();
        for (UUID riderId : List.copyOf(locations.keySet())) {
            locations.computeIfPresent(riderId, (id, current) -> {
                if (current.lastSeenAt().toEpochMilli() <= cutoffMs) {
                    removed.incrementAndGet();
                    return null;
                }
                return current;
            });
        }
        return removed.get();
    }

    @Override
    public void markOffline(UUID riderId) {
        locations.remove(riderId);
    }

    @Override
    public long onlineCount(Instant now, Duration offlineThreshold) {
        long cutoffMs = cutoffEpochMs(now, offlineThreshold);
        return locations.values().stream()
                .filter(loc -> loc.lastSeenAt().toEpochMilli() > cutoffMs)
                .count();
    }

    public void clear() {
        locations.clear();
    }

    private long cutoffEpochMs(Instant now, Duration offlineThreshold) {
        return now.minus(offlineThreshold).toEpochMilli();
    }
}
