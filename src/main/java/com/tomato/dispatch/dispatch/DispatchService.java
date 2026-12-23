package com.tomato.dispatch.dispatch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.dispatch.dto.AcceptOfferResponse;
import com.tomato.dispatch.domain.Assignment;
import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.repository.AssignmentRepository;
import com.tomato.dispatch.repository.OfferRepository;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.riders.GeoDistance;
import com.tomato.dispatch.riders.LocationStore;
import com.tomato.dispatch.riders.NearbyRider;
import com.tomato.dispatch.security.AuthUser;
import com.tomato.dispatch.tracking.OrderAssignedEvent;

/**
 * Core dispatch engine:
 * <ul>
 *   <li>{@link #tryDispatch(UUID)} — invoked exclusively by the async worker to
 *       pick the nearest online rider with spare capacity and create a 30s
 *       {@code PENDING} offer (guarded by {@code uk_offers_pending_order}).</li>
 *   <li>{@link #acceptOffer(AuthUser, UUID, UUID)} — serializes with the Redis
 *       Lua order lock, atomically claims the offer if unexpired, checks order
 *       status, reserves rider capacity conditionally, assigns the order, and
 *       persists the unique active {@link Assignment}.</li>
 *   <li>{@link #expireAndRequeueOverdueOffers()} — marks timed-out offers
 *       {@code EXPIRED} and re-enqueues unassigned {@code READY} orders so the
 *       next nearest rider receives an offer.</li>
 * </ul>
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);
    private static final Duration LOCK_TTL = Duration.ofSeconds(5);
    private static final Duration RETRY_INTERVAL = Duration.ofSeconds(3);
    private static final Duration FIRST_ATTEMPT_GRACE = Duration.ofSeconds(2);

    private final OrderRepository orderRepository;
    private final OfferRepository offerRepository;
    private final AssignmentRepository assignmentRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final LocationStore locationStore;
    private final DispatchSurgePolicy surgePolicy;
    private final DispatchQueue dispatchQueue;
    private final DispatchGuard dispatchGuard;
    private final TransactionTemplate transactionTemplate;
    private final ApplicationEventPublisher eventPublisher;
    private final AppProperties properties;
    private final Clock clock;
    private final ConcurrentHashMap<UUID, Instant> retryEnqueuedAt = new ConcurrentHashMap<>();

    public DispatchService(OrderRepository orderRepository,
            OfferRepository offerRepository,
            AssignmentRepository assignmentRepository,
            RiderProfileRepository riderProfileRepository,
            LocationStore locationStore,
            DispatchSurgePolicy surgePolicy,
            DispatchQueue dispatchQueue,
            DispatchGuard dispatchGuard,
            TransactionTemplate transactionTemplate,
            ApplicationEventPublisher eventPublisher,
            AppProperties properties,
            Clock clock) {
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
        this.assignmentRepository = assignmentRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.locationStore = locationStore;
        this.surgePolicy = surgePolicy;
        this.dispatchQueue = dispatchQueue;
        this.dispatchGuard = dispatchGuard;
        this.transactionTemplate = transactionTemplate;
        this.eventPublisher = eventPublisher;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Attempts to create one {@code PENDING} offer for a {@code READY},
     * unassigned order. Idempotent under duplicate queue delivery and safe
     * under concurrent workers.
     *
     * @return the newly created offer, or empty if the order is already
     *         assigned, already has a pending offer, is no longer READY, or no
     *         eligible rider is currently available.
     */
    public Optional<Offer> tryDispatch(UUID orderId) {
        String token = UUID.randomUUID().toString();
        boolean locked = dispatchGuard.tryLockOrder(orderId, token, LOCK_TTL);
        if (!locked) {
            // Another worker is already dispatching or accepting this order.
            return Optional.empty();
        }
        try {
            return createOfferTx(orderId, Instant.now(clock));
        } catch (DataIntegrityViolationException ex) {
            // uk_offers_pending_order backstop fired under parallel dispatch.
            log.debug("Skipped duplicate pending offer for order {}", orderId);
            return Optional.empty();
        } finally {
            dispatchGuard.unlockOrder(orderId, token);
        }
    }

    private Optional<Offer> createOfferTx(UUID orderId, Instant now) {
        return transactionTemplate.execute(status -> {
            Order order = orderRepository.findById(orderId).orElse(null);
            if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
                return Optional.empty();
            }
            if (assignmentRepository.existsByOrderIdAndActiveTrue(orderId)
                    || offerRepository.existsByOrderIdAndStatus(orderId, OfferStatus.PENDING)) {
                return Optional.empty();
            }

            AppProperties.Dispatch cfg = properties.dispatch();
            double anchorLat = order.getDropoffLat() != null ? order.getDropoffLat() : cfg.defaultLat();
            double anchorLng = order.getDropoffLng() != null ? order.getDropoffLng() : cfg.defaultLng();
            DispatchSurgePolicy.SurgeState surge = surgePolicy.evaluate(now);
            double searchRadiusKm = surge.effectiveRadiusKm();

            Set<UUID> alreadyOffered = new HashSet<>(offerRepository.findOfferedRiderIdsByOrderId(orderId));
            // Start with the nearest batch for speed; expand if those riders are full or already offered.
            UUID chosenRiderId = null;
            int[] candidateLimits = cfg.maxCandidates() >= 200
                    ? new int[] { cfg.maxCandidates() }
                    : new int[] { cfg.maxCandidates(), 200 };
            for (int candidateLimit : candidateLimits) {
                List<NearbyRider> nearby = locationStore.findNearest(
                        anchorLat, anchorLng, searchRadiusKm, candidateLimit,
                        now, properties.riders().offlineThreshold());
                if (nearby.isEmpty()) {
                    return Optional.empty();
                }

                List<UUID> candidateIds = nearby.stream().map(NearbyRider::riderId).toList();
                Map<UUID, RiderProfile> profiles = new HashMap<>();
                for (RiderProfile profile : riderProfileRepository.findByUserIdIn(candidateIds)) {
                    profiles.put(profile.getUserId(), profile);
                }
                Map<UUID, Long> pendingCounts = new HashMap<>();
                for (Object[] row : offerRepository.countActivePendingByRiderIds(
                        candidateIds, OfferStatus.PENDING, now)) {
                    pendingCounts.put((UUID) row[0], ((Number) row[1]).longValue());
                }

                chosenRiderId = null;
                AppProperties.Batching batching = properties.batching();
                if (Boolean.TRUE.equals(batching.enabled()) && batching.maxOrders() >= 2) {
                    Map<UUID, List<Order>> activeOrdersByRider = activeOrdersByRider(profiles, candidateIds);
                    chosenRiderId = selectBatchPartner(order, nearby, alreadyOffered, profiles,
                            pendingCounts, activeOrdersByRider, surge.surge());
                }
                if (chosenRiderId == null) {
                    chosenRiderId = selectCandidate(nearby, alreadyOffered, profiles, pendingCounts, surge.surge());
                }
                if (chosenRiderId != null || nearby.size() < candidateLimit) {
                    break;
                }
            }
            if (chosenRiderId == null) {
                return Optional.empty();
            }

            Offer offer = new Offer();
            offer.setOrderId(orderId);
            offer.setRiderId(chosenRiderId);
            offer.setStatus(OfferStatus.PENDING);
            offer.setCreatedAt(now);
            offer.setExpiresAt(now.plus(cfg.offerTtl()));
            return Optional.of(offerRepository.saveAndFlush(offer));
        });
    }

    /**
     * Loads active (READY/PICKED_UP) assigned orders only for candidate riders
     * that the profile reports as already carrying at least one order.
     */
    private Map<UUID, List<Order>> activeOrdersByRider(Map<UUID, RiderProfile> profiles, List<UUID> candidateIds) {
        List<UUID> loadedIds = candidateIds.stream()
                .filter(id -> {
                    RiderProfile profile = profiles.get(id);
                    return profile != null && profile.getActiveOrders() > 0;
                })
                .toList();
        if (loadedIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<Order>> byRider = new HashMap<>();
        for (Order active : orderRepository.findActiveAssignedByRiderIds(
                loadedIds, List.of(OrderStatus.READY, OrderStatus.PICKED_UP))) {
            byRider.computeIfAbsent(active.getRiderId(), key -> new ArrayList<>()).add(active);
        }
        return byRider;
    }

    /**
     * Bonus batching: prefers an eligible rider who is already carrying an
     * accepted order from the same restaurant with a nearby dropoff, so the two
     * orders travel as one batch. The rider must still have capacity, must not
     * already have been offered this order, and its committed load
     * ({@code activeOrders + pendingOffers}) must stay below
     * {@code app.batching.max-orders} (default 2). During surge, compatible
     * riders are ranked by committed load first and distance second.
     */
    private UUID selectBatchPartner(Order incoming,
            List<NearbyRider> nearby,
            Set<UUID> alreadyOffered,
            Map<UUID, RiderProfile> profiles,
            Map<UUID, Long> pendingCounts,
            Map<UUID, List<Order>> activeOrdersByRider,
            boolean surge) {
        if (activeOrdersByRider.isEmpty()) {
            return null;
        }
        AppProperties.Batching batching = properties.batching();
        int maxBatchOrders = batching.maxOrders();
        double maxDropoffKm = batching.maxDropoffKm();
        int defaultCapacity = properties.riders().capacity();
        UUID bestRider = null;
        double bestLoad = Double.MAX_VALUE;
        double bestDistance = Double.MAX_VALUE;

        for (NearbyRider candidate : nearby) {
            UUID riderId = candidate.riderId();
            if (alreadyOffered.contains(riderId)) {
                continue;
            }
            List<Order> activeOrders = activeOrdersByRider.get(riderId);
            if (activeOrders == null || activeOrders.isEmpty()) {
                continue;
            }
            RiderProfile profile = profiles.get(riderId);
            int capacity = profile != null ? profile.getCapacity() : defaultCapacity;
            int active = profile != null ? profile.getActiveOrders() : 0;
            if (active <= 0 || active >= capacity) {
                continue;
            }
            long pending = pendingCounts.getOrDefault(riderId, 0L);
            long committed = active + pending;
            if (committed >= capacity || committed >= maxBatchOrders) {
                continue;
            }
            boolean compatible = activeOrders.stream()
                    .anyMatch(existing -> isBatchCompatible(incoming, existing, maxDropoffKm));
            if (!compatible) {
                continue;
            }
            if (!surge) {
                return riderId;
            }
            double load = committed / (double) capacity;
            if (load < bestLoad - 1e-9
                    || (Math.abs(load - bestLoad) <= 1e-9 && candidate.distanceKm() < bestDistance)) {
                bestRider = riderId;
                bestLoad = load;
                bestDistance = candidate.distanceKm();
            }
        }
        return bestRider;
    }

    private boolean isBatchCompatible(Order incoming, Order existing, double maxDropoffKm) {
        if (!Objects.equals(existing.getRestaurantId(), incoming.getRestaurantId())) {
            return false;
        }
        if (existing.getDropoffLat() == null || existing.getDropoffLng() == null
                || incoming.getDropoffLat() == null || incoming.getDropoffLng() == null) {
            return false;
        }
        double distanceKm = GeoDistance.haversineKm(
                existing.getDropoffLat(), existing.getDropoffLng(),
                incoming.getDropoffLat(), incoming.getDropoffLng());
        return distanceKm <= maxDropoffKm;
    }

    /**
     * Picks a rider who:
     * 1. Has open capacity and fewer {@code activeOrders + pendingOffers} than capacity,
     *    preferring riders who haven't already been offered this order.
     * 2. Falls back to any nearest rider with open {@code activeOrders < capacity}
     *    who hasn't been offered this order yet.
     * <p>
     * Normally the nearest eligible rider wins. During surge, eligible riders are
     * ranked by committed load ratio ({@code (activeOrders + pendingOffers) / capacity})
     * first and distance second, spreading burst offers across more riders instead
     * of reserving the closest riders' whole capacity.
     */
    private UUID selectCandidate(List<NearbyRider> nearby,
            Set<UUID> alreadyOffered,
            Map<UUID, RiderProfile> profiles,
            Map<UUID, Long> pendingCounts,
            boolean surge) {
        int defaultCapacity = properties.riders().capacity();
        UUID fallbackUnbooked = null;
        UUID surgeBestRider = null;
        double surgeBestLoad = Double.MAX_VALUE;
        double surgeBestDistance = Double.MAX_VALUE;

        for (NearbyRider candidate : nearby) {
            UUID riderId = candidate.riderId();
            if (alreadyOffered.contains(riderId)) {
                continue;
            }
            RiderProfile profile = profiles.get(riderId);
            int capacity = profile != null ? profile.getCapacity() : defaultCapacity;
            int activeOrders = profile != null ? profile.getActiveOrders() : 0;
            if (activeOrders >= capacity) {
                continue;
            }
            long pending = pendingCounts.getOrDefault(riderId, 0L);
            if (activeOrders + pending < capacity) {
                if (!surge) {
                    return riderId;
                }
                double load = (activeOrders + pending) / (double) capacity;
                if (load < surgeBestLoad - 1e-9
                        || (Math.abs(load - surgeBestLoad) <= 1e-9
                                && candidate.distanceKm() < surgeBestDistance)) {
                    surgeBestRider = riderId;
                    surgeBestLoad = load;
                    surgeBestDistance = candidate.distanceKm();
                }
            } else if (fallbackUnbooked == null) {
                fallbackUnbooked = riderId;
            }
        }
        return surgeBestRider != null ? surgeBestRider : fallbackUnbooked;
    }

    /**
     * Atomically accepts a dispatch offer on behalf of a rider.
     */
    public AcceptOfferResponse acceptOffer(AuthUser actor, UUID riderId, UUID offerId) {
        if (actor.role() != Role.ADMIN && !(actor.role() == Role.RIDER && actor.id().equals(riderId))) {
            throw ApiException.forbidden("FORBIDDEN", "You can only accept offers addressed to you.");
        }
        Instant now = Instant.now(clock);

        Offer snapshot = offerRepository.findById(offerId)
                .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND", "Offer not found with id: " + offerId));
        if (!snapshot.getRiderId().equals(riderId)) {
            throw ApiException.forbidden("FORBIDDEN", "This offer belongs to another rider.");
        }

        String token = UUID.randomUUID().toString();
        boolean locked = dispatchGuard.tryLockOrder(snapshot.getOrderId(), token, LOCK_TTL);
        try {
            return acceptOfferTx(riderId, offerId, now);
        } catch (ApiException ex) {
            if ("RIDER_AT_CAPACITY".equals(ex.getCode())) {
                // Release the pending offer immediately so the order can be re-dispatched
                // instead of sitting blocked until the 30s TTL expires.
                transactionTemplate.executeWithoutResult(status -> offerRepository.cancelPendingOffer(
                        offerId, riderId, OfferStatus.PENDING, OfferStatus.CANCELLED, now));
            }
            throw ex;
        } catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("ORDER_ALREADY_ASSIGNED",
                    "This order has already been assigned to another rider.");
        } finally {
            if (locked) {
                dispatchGuard.unlockOrder(snapshot.getOrderId(), token);
            }
        }
    }

    private AcceptOfferResponse acceptOfferTx(UUID riderId, UUID offerId, Instant now) {
        return transactionTemplate.execute(status -> {
            Offer offer = offerRepository.findById(offerId)
                    .orElseThrow(() -> ApiException.notFound("OFFER_NOT_FOUND",
                            "Offer not found with id: " + offerId));
            if (!offer.getRiderId().equals(riderId)) {
                throw ApiException.forbidden("FORBIDDEN", "This offer belongs to another rider.");
            }
            if (offer.getStatus() == OfferStatus.EXPIRED
                    || (offer.getStatus() == OfferStatus.PENDING && !offer.getExpiresAt().isAfter(now))) {
                throw ApiException.conflict("OFFER_EXPIRED",
                        "This offer expired before it was accepted.");
            }
            if (offer.getStatus() == OfferStatus.ACCEPTED) {
                throw ApiException.conflict("OFFER_ALREADY_ACCEPTED",
                        "This offer has already been accepted.");
            }
            if (offer.getStatus() != OfferStatus.PENDING) {
                throw ApiException.conflict("OFFER_NOT_AVAILABLE",
                        "This offer is no longer available.");
            }

            // 1. Atomic conditional claim: must still be PENDING and unexpired.
            int claimed = offerRepository.claimOffer(
                    offerId, riderId, OfferStatus.PENDING, OfferStatus.ACCEPTED, now);
            if (claimed == 0) {
                Offer refreshed = offerRepository.findById(offerId).orElse(null);
                if (refreshed != null && (refreshed.getStatus() == OfferStatus.EXPIRED
                        || !refreshed.getExpiresAt().isAfter(now))) {
                    throw ApiException.conflict("OFFER_EXPIRED",
                            "This offer expired before it was accepted.");
                }
                throw ApiException.conflict("OFFER_NOT_AVAILABLE",
                        "This offer is no longer available.");
            }

            UUID orderId = offer.getOrderId();

            // 2. Lock the order row and verify it is still READY and unassigned.
            Order order = orderRepository.findByIdForUpdate(orderId)
                    .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND",
                            "Order not found with id: " + orderId));
            if (order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
                throw ApiException.conflict("ORDER_ALREADY_ASSIGNED",
                        "This order is no longer waiting for a rider.");
            }

            // 3. Atomic rider capacity check (rolls back offer claim if full).
            int reserved = riderProfileRepository.reserveCapacity(riderId, now);
            if (reserved == 0) {
                throw ApiException.conflict("RIDER_AT_CAPACITY",
                        "Rider has reached maximum active order capacity.");
            }

            // 4. Atomic conditional order assignment.
            int assigned = orderRepository.assignRider(orderId, riderId, OrderStatus.READY, now);
            if (assigned == 0) {
                throw ApiException.conflict("ORDER_ALREADY_ASSIGNED",
                        "This order has already been assigned to another rider.");
            }

            // 5. DB unique backstop: at most one active Assignment per order.
            Assignment assignment = new Assignment();
            assignment.setOrderId(orderId);
            assignment.setRiderId(riderId);
            assignment.setOfferId(offerId);
            assignment.setActive(true);
            assignment.setAcceptedAt(now);
            assignmentRepository.saveAndFlush(assignment);

            // 6. Cancel any competing pending offers (defensive cleanup).
            offerRepository.cancelOtherPendingOffers(
                    orderId, offerId, OfferStatus.PENDING, OfferStatus.CANCELLED, now);

            eventPublisher.publishEvent(new OrderAssignedEvent(orderId, riderId));

            return new AcceptOfferResponse(offerId, orderId, riderId, OfferStatus.ACCEPTED.name(), now);
        });
    }

    /**
     * Expires all overdue {@code PENDING} offers and re-enqueues any affected
     * order that is still {@code READY} and unassigned so the worker offers it
     * to the next rider.
     */
    public int expireAndRequeueOverdueOffers() {
        return expireAndRequeueOverdueOffers(Instant.now(clock));
    }

    public int expireAndRequeueOverdueOffers(Instant now) {
        List<Offer> overdue = offerRepository.findByStatusAndExpiresAtLessThanEqual(OfferStatus.PENDING, now);
        if (overdue.isEmpty()) {
            return 0;
        }
        int expiredCount = 0;
        for (Offer offer : overdue) {
            Integer changed = transactionTemplate.execute(status -> {
                int updated = offerRepository.expireOffer(
                        offer.getId(), OfferStatus.PENDING, OfferStatus.EXPIRED, now);
                if (updated > 0) {
                    return 1;
                }
                return 0;
            });
            if (changed != null && changed > 0) {
                expiredCount++;
                Order order = orderRepository.findById(offer.getOrderId()).orElse(null);
                if (order != null && order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
                    retryEnqueuedAt.put(order.getId(), now);
                    dispatchQueue.enqueue(order.getId());
                }
            }
        }
        return expiredCount;
    }

    /**
     * Retries dispatch for READY orders that have no rider and no pending offer.
     * This covers the case where the initial dispatch attempt found no eligible
     * rider (all riders offline/full), so no offer exists for the expiry sweeper
     * to requeue later. Re-enqueueing is throttled per order.
     */
    public int requeueWaitingReadyOrders() {
        return requeueWaitingReadyOrders(Instant.now(clock));
    }

    public int requeueWaitingReadyOrders(Instant now) {
        List<UUID> waiting = orderRepository.findReadyOrderIdsAwaitingDispatch(
                OrderStatus.READY, OfferStatus.PENDING, now.minus(FIRST_ATTEMPT_GRACE));
        if (waiting.isEmpty()) {
            pruneRetryState(now);
            return 0;
        }
        int requeued = 0;
        for (UUID orderId : waiting) {
            Instant last = retryEnqueuedAt.get(orderId);
            if (last != null && last.plus(RETRY_INTERVAL).isAfter(now)) {
                continue;
            }
            retryEnqueuedAt.put(orderId, now);
            dispatchQueue.enqueue(orderId);
            requeued++;
        }
        pruneRetryState(now);
        return requeued;
    }

    private void pruneRetryState(Instant now) {
        if (retryEnqueuedAt.size() > 2000) {
            retryEnqueuedAt.entrySet().removeIf(
                    entry -> entry.getValue().plus(Duration.ofMinutes(1)).isBefore(now));
        }
    }
}
