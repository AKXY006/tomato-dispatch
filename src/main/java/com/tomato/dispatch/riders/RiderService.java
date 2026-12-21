package com.tomato.dispatch.riders;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.repository.OfferRepository;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;
import com.tomato.dispatch.riders.dto.LocationPingRequest;
import com.tomato.dispatch.riders.dto.NearbyRiderResponse;
import com.tomato.dispatch.riders.dto.RiderLocationResponse;
import com.tomato.dispatch.riders.dto.RiderOfferItem;
import com.tomato.dispatch.riders.dto.RiderOffersResponse;
import com.tomato.dispatch.riders.dto.RiderStatusResponse;
import com.tomato.dispatch.security.AuthUser;
import com.tomato.dispatch.tracking.TrackingService;

@Service
public class RiderService {

    private static final double MAX_RADIUS_KM = 50.0;
    private static final int MAX_NEARBY_LIMIT = 100;

    private final LocationStore locationStore;
    private final RiderProfileRepository riderProfileRepository;
    private final OfferRepository offerRepository;
    private final UserRepository userRepository;
    private final TrackingService trackingService;
    private final AppProperties properties;
    private final Clock clock;

    public RiderService(LocationStore locationStore,
            RiderProfileRepository riderProfileRepository,
            OfferRepository offerRepository,
            UserRepository userRepository,
            TrackingService trackingService,
            AppProperties properties,
            Clock clock) {
        this.locationStore = locationStore;
        this.riderProfileRepository = riderProfileRepository;
        this.offerRepository = offerRepository;
        this.userRepository = userRepository;
        this.trackingService = trackingService;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Ingests a rider's GPS ping straight into the {@link LocationStore} (Redis
     * GEO + last-seen + online ZSET). Intentionally performs no PostgreSQL
     * writes on the hot ping path.
     */
    public RiderLocationResponse updateLocation(AuthUser actor, UUID riderId, LocationPingRequest request) {
        ensureCanAccessRider(actor, riderId);
        if (actor.role() == Role.ADMIN) {
            ensureRiderExists(riderId);
        }
        validateCoordinates(request.lat(), request.lng());

        Instant now = Instant.now(clock);
        locationStore.updateLocation(riderId, request.lat(), request.lng(), now);
        trackingService.onRiderLocation(riderId, request.lat(), request.lng(), now);
        return new RiderLocationResponse(riderId, request.lat(), request.lng(), true, now);
    }

    /**
     * Returns currently pending, non-expired dispatch offers for the rider in
     * the exact format expected by automated tests.
     */
    @Transactional(readOnly = true)
    public RiderOffersResponse getOffers(AuthUser actor, UUID riderId) {
        ensureCanAccessRider(actor, riderId);
        if (actor.role() == Role.ADMIN) {
            ensureRiderExists(riderId);
        }
        Instant now = Instant.now(clock);
        List<Offer> pendingOffers = offerRepository
                .findByRiderIdAndStatusAndExpiresAtAfterOrderByCreatedAtAsc(riderId, OfferStatus.PENDING, now);
        List<RiderOfferItem> items = pendingOffers.stream()
                .map(offer -> new RiderOfferItem(offer.getId(), offer.getOrderId()))
                .toList();
        return new RiderOffersResponse(items);
    }

    /**
     * Returns rider capacity, active order count, online state, and latest
     * known location.
     */
    @Transactional(readOnly = true)
    public RiderStatusResponse getStatus(AuthUser actor, UUID riderId) {
        ensureCanAccessRider(actor, riderId);
        ensureRiderExists(riderId);

        RiderProfile profile = riderProfileRepository.findByUserId(riderId).orElse(null);
        int capacity = profile != null ? profile.getCapacity() : properties.riders().capacity();
        int activeOrders = profile != null ? profile.getActiveOrders() : 0;

        Instant now = Instant.now(clock);
        Duration threshold = properties.riders().offlineThreshold();
        boolean online = locationStore.isOnline(riderId, now, threshold);
        Optional<RiderLocation> location = locationStore.getLocation(riderId);

        return new RiderStatusResponse(
                riderId,
                capacity,
                activeOrders,
                online,
                location.map(RiderLocation::lat).orElse(null),
                location.map(RiderLocation::lng).orElse(null),
                location.map(RiderLocation::lastSeenAt).orElse(null));
    }

    /**
     * Queries nearest online riders inside {@code radiusKm}, enriched with
     * capacity from {@code rider_profiles}. Reused by the Day 4 dispatch worker.
     */
    @Transactional(readOnly = true)
    public List<NearbyRiderResponse> findNearby(double lat, double lng, double radiusKm, int limit,
            boolean onlyAvailable) {
        validateCoordinates(lat, lng);
        if (!Double.isFinite(radiusKm) || radiusKm <= 0.0 || radiusKm > MAX_RADIUS_KM) {
            throw ApiException.badRequest("INVALID_RADIUS",
                    "radiusKm must be greater than 0 and at most " + (int) MAX_RADIUS_KM + ".");
        }
        if (limit < 1 || limit > MAX_NEARBY_LIMIT) {
            throw ApiException.badRequest("INVALID_LIMIT",
                    "limit must be between 1 and " + MAX_NEARBY_LIMIT + ".");
        }

        Instant now = Instant.now(clock);
        Duration threshold = properties.riders().offlineThreshold();
        int fetchLimit = onlyAvailable ? Math.min(limit * 3, 200) : limit;
        List<NearbyRider> candidates = locationStore.findNearest(lat, lng, radiusKm, fetchLimit, now, threshold);
        if (candidates.isEmpty()) {
            return List.of();
        }

        List<UUID> riderIds = candidates.stream().map(NearbyRider::riderId).toList();
        Map<UUID, RiderProfile> profiles = riderProfileRepository.findByUserIdIn(riderIds).stream()
                .collect(Collectors.toMap(RiderProfile::getUserId, Function.identity()));

        int defaultCapacity = properties.riders().capacity();
        return candidates.stream()
                .map(candidate -> {
                    RiderProfile profile = profiles.get(candidate.riderId());
                    int capacity = profile != null ? profile.getCapacity() : defaultCapacity;
                    int activeOrders = profile != null ? profile.getActiveOrders() : 0;
                    boolean available = activeOrders < capacity;
                    return new NearbyRiderResponse(
                            candidate.riderId(),
                            candidate.lat(),
                            candidate.lng(),
                            candidate.distanceKm(),
                            candidate.lastSeenAt(),
                            capacity,
                            activeOrders,
                            available);
                })
                .filter(rider -> !onlyAvailable || rider.available())
                .limit(limit)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<NearbyRiderResponse> findNearestAvailable(double lat, double lng, double radiusKm, int limit) {
        return findNearby(lat, lng, radiusKm, limit, true);
    }

    @Transactional
    public RiderProfile ensureProfile(UUID riderId, int capacity) {
        return riderProfileRepository.findByUserId(riderId).orElseGet(() -> {
            RiderProfile profile = new RiderProfile();
            profile.setUserId(riderId);
            profile.setCapacity(capacity);
            profile.setActiveOrders(0);
            return riderProfileRepository.save(profile);
        });
    }

    private void ensureCanAccessRider(AuthUser actor, UUID riderId) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        if (actor.role() == Role.RIDER && actor.id().equals(riderId)) {
            return;
        }
        throw ApiException.forbidden("FORBIDDEN", "You can only access your own rider resource.");
    }

    private User ensureRiderExists(UUID riderId) {
        return userRepository.findById(riderId)
                .filter(user -> user.getRole() == Role.RIDER)
                .orElseThrow(() -> ApiException.notFound("RIDER_NOT_FOUND", "Rider not found with id: " + riderId));
    }

    private void validateCoordinates(Double lat, Double lng) {
        if (lat == null || lng == null || !Double.isFinite(lat) || !Double.isFinite(lng)) {
            throw ApiException.badRequest("INVALID_COORDINATES", "lat and lng must be finite numbers.");
        }
        if (lat < -90.0 || lat > 90.0) {
            throw ApiException.badRequest("INVALID_COORDINATES", "lat must be between -90 and 90.");
        }
        if (lng < -180.0 || lng > 180.0) {
            throw ApiException.badRequest("INVALID_COORDINATES", "lng must be between -180 and 180.");
        }
    }
}
