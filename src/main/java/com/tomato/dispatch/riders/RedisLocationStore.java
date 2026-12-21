package com.tomato.dispatch.riders;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

/**
 * Redis-backed location store:
 * <ul>
 *   <li>{@code riders:geo} — GEO set ({@code GEOADD lng lat riderId})</li>
 *   <li>{@code rider:last_seen} — Hash of {@code riderId -> lastSeenEpochMs}</li>
 *   <li>{@code riders:online} — ZSET scored by {@code lastSeenEpochMs} so the
 *       offline sweep only touches expired members ({@code ZRANGEBYSCORE})</li>
 * </ul>
 * Offline eviction uses a small Lua script so a ping arriving concurrently
 * with a sweep can never be deleted.
 */
@Component
@ConditionalOnProperty(name = "app.riders.location-store", havingValue = "redis", matchIfMissing = true)
public class RedisLocationStore implements LocationStore {

    public static final String GEO_KEY = "riders:geo";
    public static final String LAST_SEEN_KEY = "rider:last_seen";
    public static final String ONLINE_KEY = "riders:online";

    private static final DefaultRedisScript<Long> REMOVE_IF_STALE_SCRIPT = new DefaultRedisScript<>("""
            local score = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if score and tonumber(score) <= tonumber(ARGV[2]) then
                redis.call('ZREM', KEYS[1], ARGV[1])
                redis.call('ZREM', KEYS[2], ARGV[1])
                redis.call('HDEL', KEYS[3], ARGV[1])
                return 1
            end
            return 0
            """, Long.class);

    private static final List<String> SWEEP_KEYS = List.of(ONLINE_KEY, GEO_KEY, LAST_SEEN_KEY);

    private final StringRedisTemplate redisTemplate;

    public RedisLocationStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void updateLocation(UUID riderId, double lat, double lng, Instant timestamp) {
        String member = riderId.toString();
        long epochMs = timestamp.toEpochMilli();
        // Redis GEO expects (longitude, latitude).
        redisTemplate.opsForGeo().add(GEO_KEY, new Point(lng, lat), member);
        redisTemplate.opsForHash().put(LAST_SEEN_KEY, member, Long.toString(epochMs));
        redisTemplate.opsForZSet().add(ONLINE_KEY, member, epochMs);
    }

    @Override
    public Optional<RiderLocation> getLocation(UUID riderId) {
        String member = riderId.toString();
        Object rawLastSeen = redisTemplate.opsForHash().get(LAST_SEEN_KEY, member);
        if (rawLastSeen == null) {
            return Optional.empty();
        }
        List<Point> positions = redisTemplate.opsForGeo().position(GEO_KEY, member);
        if (positions == null || positions.isEmpty() || positions.getFirst() == null) {
            return Optional.empty();
        }
        Point point = positions.getFirst();
        Instant lastSeen = parseEpochMs(rawLastSeen.toString());
        if (lastSeen == null) {
            return Optional.empty();
        }
        return Optional.of(new RiderLocation(riderId, point.getY(), point.getX(), lastSeen));
    }

    @Override
    public boolean isOnline(UUID riderId, Instant now, Duration offlineThreshold) {
        Double score = redisTemplate.opsForZSet().score(ONLINE_KEY, riderId.toString());
        if (score == null) {
            return false;
        }
        long cutoffMs = cutoffEpochMs(now, offlineThreshold);
        return score.longValue() > cutoffMs;
    }

    @Override
    public List<NearbyRider> findNearest(double lat, double lng, double radiusKm, int limit,
            Instant now, Duration offlineThreshold) {
        if (limit <= 0 || radiusKm <= 0) {
            return List.of();
        }
        int fetchLimit = Math.min(Math.max(limit * 3, limit + 10), 500);
        GeoSearchCommandArgs args = GeoSearchCommandArgs.newGeoSearchArgs()
                .includeDistance()
                .includeCoordinates()
                .sortAscending()
                .limit(fetchLimit);

        GeoResults<GeoLocation<String>> results = redisTemplate.opsForGeo().search(
                GEO_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                args);
        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<GeoLocation<String>>> entries = results.getContent();
        List<Object> memberKeys = new ArrayList<>(entries.size());
        for (GeoResult<GeoLocation<String>> entry : entries) {
            memberKeys.add(entry.getContent().getName());
        }
        List<Object> rawLastSeenList = redisTemplate.opsForHash().multiGet(LAST_SEEN_KEY, memberKeys);

        long cutoffMs = cutoffEpochMs(now, offlineThreshold);
        List<NearbyRider> nearby = new ArrayList<>(Math.min(limit, entries.size()));
        for (int i = 0; i < entries.size() && nearby.size() < limit; i++) {
            GeoResult<GeoLocation<String>> entry = entries.get(i);
            Object rawLastSeen = rawLastSeenList != null && i < rawLastSeenList.size()
                    ? rawLastSeenList.get(i)
                    : null;
            if (rawLastSeen == null) {
                continue;
            }
            Instant lastSeen = parseEpochMs(rawLastSeen.toString());
            if (lastSeen == null || lastSeen.toEpochMilli() <= cutoffMs) {
                // Skip stale riders even if the background sweep hasn't run yet.
                continue;
            }
            GeoLocation<String> location = entry.getContent();
            Point point = location.getPoint();
            if (point == null) {
                continue;
            }
            double distanceKm = entry.getDistance() == null
                    ? GeoDistance.haversineKm(lat, lng, point.getY(), point.getX())
                    : entry.getDistance().in(Metrics.KILOMETERS).getValue();
            nearby.add(new NearbyRider(
                    UUID.fromString(location.getName()),
                    point.getY(),
                    point.getX(),
                    distanceKm,
                    lastSeen));
        }
        return nearby;
    }

    @Override
    public int sweepOffline(Instant now, Duration offlineThreshold) {
        long cutoffMs = cutoffEpochMs(now, offlineThreshold);
        Set<String> staleMembers = redisTemplate.opsForZSet()
                .rangeByScore(ONLINE_KEY, Double.NEGATIVE_INFINITY, cutoffMs);
        if (staleMembers == null || staleMembers.isEmpty()) {
            return 0;
        }
        String cutoffArg = Long.toString(cutoffMs);
        int removed = 0;
        for (String member : staleMembers) {
            Long deleted = redisTemplate.execute(REMOVE_IF_STALE_SCRIPT, SWEEP_KEYS, member, cutoffArg);
            if (deleted != null && deleted > 0) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public void markOffline(UUID riderId) {
        String member = riderId.toString();
        redisTemplate.opsForZSet().remove(ONLINE_KEY, member);
        redisTemplate.opsForGeo().remove(GEO_KEY, member);
        redisTemplate.opsForHash().delete(LAST_SEEN_KEY, member);
    }

    @Override
    public long onlineCount(Instant now, Duration offlineThreshold) {
        long cutoffMs = cutoffEpochMs(now, offlineThreshold);
        Long count = redisTemplate.opsForZSet().count(ONLINE_KEY, cutoffMs + 1.0, Double.POSITIVE_INFINITY);
        return count == null ? 0L : count;
    }

    private long cutoffEpochMs(Instant now, Duration offlineThreshold) {
        return now.minus(offlineThreshold).toEpochMilli();
    }

    private Instant parseEpochMs(String value) {
        try {
            return Instant.ofEpochMilli(Long.parseLong(value));
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
