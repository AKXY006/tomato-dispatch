package com.tomato.dispatch.tracking;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.TrackingEvent;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.TrackingEventRepository;
import com.tomato.dispatch.riders.LocationStore;
import com.tomato.dispatch.riders.RiderLocation;
import com.tomato.dispatch.security.AuthUser;
import com.tomato.dispatch.tracking.dto.TrackingSnapshot;
import com.tomato.dispatch.tracking.dto.TrackingSnapshot.RiderCoordinates;

/**
 * Manages live SSE tracking subscriptions for orders, pushes status changes and
 * rider location pings with recomputed ETA, and sends periodic heartbeats so
 * proxies keep connections open.
 */
@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

    private final OrderRepository orderRepository;
    private final TrackingEventRepository trackingEventRepository;
    private final LocationStore locationStore;
    private final EtaCalculator etaCalculator;
    private final TransactionTemplate newTxTemplate;
    private final AppProperties properties;
    private final Clock clock;

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> subscribedOrdersByRider = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, UUID> trackedRiderByOrder = new ConcurrentHashMap<>();

    public TrackingService(OrderRepository orderRepository,
            TrackingEventRepository trackingEventRepository,
            LocationStore locationStore,
            EtaCalculator etaCalculator,
            PlatformTransactionManager transactionManager,
            AppProperties properties,
            Clock clock) {
        this.orderRepository = orderRepository;
        this.trackingEventRepository = trackingEventRepository;
        this.locationStore = locationStore;
        this.etaCalculator = etaCalculator;
        this.newTxTemplate = new TransactionTemplate(transactionManager);
        this.newTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.properties = properties;
        this.clock = clock;
    }

    public SseEmitter subscribe(AuthUser actor, UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found with id: " + orderId));
        ensureCanTrack(actor, order);

        long timeoutMs = properties.tracking().sseTimeout().toMillis();
        SseEmitter emitter = new SseEmitter(timeoutMs);

        TrackingSnapshot snapshot = buildSnapshot(order, Instant.now(clock));
        if (isTerminal(order.getStatus())) {
            sendSafely(emitter, "snapshot", snapshot);
            emitter.complete();
            return emitter;
        }

        register(orderId, order.getRiderId(), emitter);
        if (!sendSafely(emitter, "snapshot", snapshot)) {
            unregister(orderId, emitter);
        }
        return emitter;
    }

    /** Persists a status snapshot inside the caller's active transaction. */
    public void persistStatusEvent(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return;
        }
        Instant now = Instant.now(clock);
        TrackingSnapshot snapshot = buildSnapshot(order, now);
        persistTrackingEvent(order, snapshot, now);
    }

    /** Persists an assignment snapshot inside the caller's active transaction. */
    public void persistAssignedEvent(UUID orderId, UUID riderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return;
        }
        Instant now = Instant.now(clock);
        TrackingSnapshot snapshot = buildSnapshot(order, now);
        persistTrackingEvent(order, snapshot, now);
    }

    /**
     * After-commit hook: requires the tracking row to be persisted already in
     * the committing transaction, so this only refreshes/broadcasts SSE.
     */
    public void onOrderStatusChanged(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return;
        }
        TrackingSnapshot snapshot = buildSnapshot(order, Instant.now(clock));

        if (order.getRiderId() != null && hasSubscribers(orderId)) {
            linkOrderToRider(orderId, order.getRiderId());
        }
        broadcast(orderId, "status", snapshot);

        if (isTerminal(order.getStatus())) {
            completeOrderEmitters(orderId);
        }
    }

    /**
     * After-commit hook: requires the tracking row to be persisted already in
     * the committing transaction, so this only broadcasts SSE.
     */
    public void onOrderAssigned(UUID orderId, UUID riderId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            return;
        }
        if (hasSubscribers(orderId)) {
            linkOrderToRider(orderId, riderId);
        }
        Instant now = Instant.now(clock);
        TrackingSnapshot snapshot = buildSnapshot(order, now);
        broadcast(orderId, "assigned", snapshot);
    }

    /**
     * Called on every rider GPS ping. Returns immediately in O(1) when no SSE
     * subscriber is watching any order assigned to this rider (keeps the ping
     * hot path free of PostgreSQL reads/writes).
     */
    public void onRiderLocation(UUID riderId, double lat, double lng, Instant pingTime) {
        Set<UUID> orderIds = subscribedOrdersByRider.get(riderId);
        if (orderIds == null || orderIds.isEmpty()) {
            return;
        }
        for (UUID orderId : List.copyOf(orderIds)) {
            if (!hasSubscribers(orderId)) {
                unlinkOrder(orderId);
                continue;
            }
            Order order = orderRepository.findById(orderId).orElse(null);
            if (order == null || isTerminal(order.getStatus())) {
                completeOrderEmitters(orderId);
                continue;
            }
            Double distanceKm = etaCalculator.distanceKm(lat, lng, order.getDropoffLat(), order.getDropoffLng());
            Long etaSeconds = etaCalculator.estimateSeconds(
                    order.getStatus(), lat, lng, order.getDropoffLat(), order.getDropoffLng());
            TrackingSnapshot snapshot = new TrackingSnapshot(
                    orderId,
                    order.getStatus(),
                    riderId,
                    new RiderCoordinates(lat, lng, pingTime),
                    distanceKm,
                    etaSeconds,
                    pingTime);
            recordTrackingEvent(order, snapshot, pingTime);
            broadcast(orderId, "location", snapshot);
        }
    }

    public TrackingSnapshot currentSnapshot(UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found with id: " + orderId));
        return buildSnapshot(order, Instant.now(clock));
    }

    @Scheduled(fixedDelayString = "${app.tracking.heartbeat-interval:PT15S}")
    public void sendHeartbeats() {
        for (var entry : emittersByOrder.entrySet()) {
            UUID orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat"));
                } catch (IOException | IllegalStateException ex) {
                    unregister(orderId, emitter);
                }
            }
        }
    }

    public int activeSubscriberCount(UUID orderId) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        return list == null ? 0 : list.size();
    }

    private TrackingSnapshot buildSnapshot(Order order, Instant now) {
        RiderCoordinates coords = null;
        Double distanceKm = null;
        Long etaSeconds = null;
        if (order.getRiderId() != null) {
            Optional<RiderLocation> location = locationStore.getLocation(order.getRiderId());
            if (location.isPresent()) {
                RiderLocation loc = location.get();
                coords = new RiderCoordinates(loc.lat(), loc.lng(), loc.lastSeenAt());
                distanceKm = etaCalculator.distanceKm(loc.lat(), loc.lng(), order.getDropoffLat(), order.getDropoffLng());
                etaSeconds = etaCalculator.estimateSeconds(
                        order.getStatus(), loc.lat(), loc.lng(), order.getDropoffLat(), order.getDropoffLng());
            }
        }
        return new TrackingSnapshot(
                order.getId(),
                order.getStatus(),
                order.getRiderId(),
                coords,
                distanceKm,
                etaSeconds,
                now);
    }

    private void persistTrackingEvent(Order order, TrackingSnapshot snapshot, Instant timestamp) {
        Double lat = snapshot.riderLocation() != null ? snapshot.riderLocation().lat() : null;
        Double lng = snapshot.riderLocation() != null ? snapshot.riderLocation().lng() : null;
        trackingEventRepository.saveAndFlush(
                TrackingEvent.of(order.getId(), order.getStatus(), lat, lng, snapshot.etaSeconds(), timestamp));
    }

    private void recordTrackingEvent(Order order, TrackingSnapshot snapshot, Instant timestamp) {
        try {
            Double lat = snapshot.riderLocation() != null ? snapshot.riderLocation().lat() : null;
            Double lng = snapshot.riderLocation() != null ? snapshot.riderLocation().lng() : null;
            // Location pings run outside any transaction, so REQUIRES_NEW commits the timeline row.
            newTxTemplate.executeWithoutResult(status -> trackingEventRepository.saveAndFlush(
                    TrackingEvent.of(order.getId(), order.getStatus(), lat, lng, snapshot.etaSeconds(), timestamp)));
        } catch (RuntimeException ex) {
            log.warn("Failed to persist tracking event for order {}: {}", order.getId(), ex.getMessage());
        }
    }

    private void register(UUID orderId, UUID riderId, SseEmitter emitter) {
        emittersByOrder.computeIfAbsent(orderId, ignored -> new CopyOnWriteArrayList<>()).add(emitter);
        if (riderId != null) {
            linkOrderToRider(orderId, riderId);
        }
        emitter.onCompletion(() -> unregister(orderId, emitter));
        emitter.onTimeout(() -> unregister(orderId, emitter));
        emitter.onError(ex -> unregister(orderId, emitter));
    }

    private void unregister(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByOrder.remove(orderId, list);
                unlinkOrder(orderId);
            }
        }
    }

    private void linkOrderToRider(UUID orderId, UUID riderId) {
        UUID previous = trackedRiderByOrder.put(orderId, riderId);
        if (previous != null && !previous.equals(riderId)) {
            Set<UUID> prevSet = subscribedOrdersByRider.get(previous);
            if (prevSet != null) {
                prevSet.remove(orderId);
            }
        }
        subscribedOrdersByRider.computeIfAbsent(riderId, ignored -> ConcurrentHashMap.newKeySet()).add(orderId);
    }

    private void unlinkOrder(UUID orderId) {
        UUID riderId = trackedRiderByOrder.remove(orderId);
        if (riderId != null) {
            Set<UUID> orders = subscribedOrdersByRider.get(riderId);
            if (orders != null) {
                orders.remove(orderId);
                if (orders.isEmpty()) {
                    subscribedOrdersByRider.remove(riderId, orders);
                }
            }
        }
    }

    private void broadcast(UUID orderId, String eventName, TrackingSnapshot snapshot) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByOrder.get(orderId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            if (!sendSafely(emitter, eventName, snapshot)) {
                unregister(orderId, emitter);
            }
        }
    }

    private void completeOrderEmitters(UUID orderId) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByOrder.remove(orderId);
        unlinkOrder(orderId);
        if (emitters != null) {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.complete();
                } catch (IllegalStateException ignored) {
                    // Already completed.
                }
            }
        }
    }

    private boolean sendSafely(SseEmitter emitter, String eventName, TrackingSnapshot snapshot) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(snapshot));
            return true;
        } catch (IOException | IllegalStateException ex) {
            return false;
        }
    }

    private boolean hasSubscribers(UUID orderId) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        return list != null && !list.isEmpty();
    }

    private boolean isTerminal(OrderStatus status) {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }

    private void ensureCanTrack(AuthUser actor, Order order) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        boolean allowed = switch (actor.role()) {
            case CUSTOMER -> order.getCustomerId().equals(actor.id());
            case RESTAURANT -> order.getRestaurantId().equals(actor.id());
            case RIDER -> order.getRiderId() != null && order.getRiderId().equals(actor.id());
            default -> false;
        };
        if (!allowed) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have permission to track this order.");
        }
    }
}
