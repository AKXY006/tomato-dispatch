package com.tomato.dispatch.riders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;

class RedisLocationStoreTest {

    private StringRedisTemplate redisTemplate;
    private GeoOperations<String, String> geoOps;
    private HashOperations<String, Object, Object> hashOps;
    private ZSetOperations<String, String> zSetOps;
    private RedisLocationStore store;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        geoOps = mock(GeoOperations.class);
        hashOps = mock(HashOperations.class);
        zSetOps = mock(ZSetOperations.class);
        when(redisTemplate.opsForGeo()).thenReturn(geoOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        store = new RedisLocationStore(redisTemplate);
    }

    @Test
    void updateLocationWritesGeoWithLngLatPlusLastSeenAndOnlineZset() {
        UUID riderId = UUID.randomUUID();
        Instant ts = Instant.ofEpochMilli(1_700_000_000_000L);

        store.updateLocation(riderId, 12.9716, 77.5946, ts);

        // Redis GEO expects (longitude, latitude)
        verify(geoOps).add(RedisLocationStore.GEO_KEY, new Point(77.5946, 12.9716), riderId.toString());
        verify(hashOps).put(RedisLocationStore.LAST_SEEN_KEY, riderId.toString(), "1700000000000");
        verify(zSetOps).add(RedisLocationStore.ONLINE_KEY, riderId.toString(), 1_700_000_000_000.0);
    }

    @Test
    void findNearestFiltersOutStaleRidersEvenBeforeSweep() {
        UUID freshId = UUID.randomUUID();
        UUID staleId = UUID.randomUUID();
        Instant now = Instant.ofEpochMilli(1_700_000_100_000L);
        Instant freshSeen = now.minusSeconds(10);
        Instant staleSeen = now.minusSeconds(60);

        GeoResult<GeoLocation<String>> freshResult = new GeoResult<>(
                new GeoLocation<>(freshId.toString(), new Point(77.5950, 12.9720)),
                new Distance(0.1, Metrics.KILOMETERS));
        GeoResult<GeoLocation<String>> staleResult = new GeoResult<>(
                new GeoLocation<>(staleId.toString(), new Point(77.5947, 12.9717)),
                new Distance(0.05, Metrics.KILOMETERS));

        when(geoOps.search(eq(RedisLocationStore.GEO_KEY), any(GeoReference.class), any(Distance.class), any(GeoSearchCommandArgs.class)))
                .thenReturn(new GeoResults<>(List.of(staleResult, freshResult)));
        when(hashOps.multiGet(RedisLocationStore.LAST_SEEN_KEY, List.of(staleId.toString(), freshId.toString())))
                .thenReturn(List.of(Long.toString(staleSeen.toEpochMilli()), Long.toString(freshSeen.toEpochMilli())));

        List<NearbyRider> nearby = store.findNearest(12.9716, 77.5946, 5.0, 5, now, Duration.ofSeconds(60));

        assertEquals(1, nearby.size());
        assertEquals(freshId, nearby.getFirst().riderId());
        assertEquals(12.9720, nearby.getFirst().lat());
        assertEquals(77.5950, nearby.getFirst().lng());
    }

    @Test
    @SuppressWarnings("unchecked")
    void sweepOfflineRunsAtomicLuaRemovalAndCountsOnlyActuallyRemovedRiders() {
        UUID expiredId = UUID.randomUUID();
        UUID refreshedMidSweepId = UUID.randomUUID();
        Instant now = Instant.ofEpochMilli(1_700_000_100_000L);
        long cutoffMs = now.minusSeconds(60).toEpochMilli();

        when(zSetOps.rangeByScore(RedisLocationStore.ONLINE_KEY, Double.NEGATIVE_INFINITY, cutoffMs))
                .thenReturn(Set.of(expiredId.toString(), refreshedMidSweepId.toString()));
        when(redisTemplate.execute(any(RedisScript.class), any(List.class),
                eq(expiredId.toString()), eq(Long.toString(cutoffMs))))
                .thenReturn(1L);
        when(redisTemplate.execute(any(RedisScript.class), any(List.class),
                eq(refreshedMidSweepId.toString()), eq(Long.toString(cutoffMs))))
                .thenReturn(0L);

        int removed = store.sweepOffline(now, Duration.ofSeconds(60));

        assertEquals(1, removed);
    }
}
