package com.tomato.dispatch.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.domain.PaymentStatus;
import com.tomato.dispatch.domain.TrackingEvent;
import com.tomato.dispatch.repository.OfferRepository;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.TrackingEventRepository;
import com.tomato.dispatch.riders.LocationStore;
import com.tomato.dispatch.riders.RiderLocation;
import com.tomato.dispatch.support.dto.DelayClassificationResponse;
import com.tomato.dispatch.tracking.EtaCalculator;

/**
 * Read-only tools backing AI support answers. Every status, timestamp, ETA,
 * and delay classification comes strictly from live PostgreSQL and Redis state.
 */
@Component
public class SupportTools {

    private static final long PREP_DELAY_MINUTES = 15L;
    private static final long RIDER_WAIT_MINUTES = 3L;
    private static final long PICKUP_DELAY_MINUTES = 10L;
    private static final long DELIVERY_DELAY_MINUTES = 25L;

    private final OrderRepository orderRepository;
    private final OfferRepository offerRepository;
    private final TrackingEventRepository trackingEventRepository;
    private final LocationStore locationStore;
    private final EtaCalculator etaCalculator;
    private final Clock clock;

    public SupportTools(OrderRepository orderRepository,
            OfferRepository offerRepository,
            TrackingEventRepository trackingEventRepository,
            LocationStore locationStore,
            EtaCalculator etaCalculator,
            Clock clock) {
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
        this.trackingEventRepository = trackingEventRepository;
        this.locationStore = locationStore;
        this.etaCalculator = etaCalculator;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Optional<Order> getOrder(UUID orderId) {
        return orderRepository.findById(orderId);
    }

    @Transactional(readOnly = true)
    public Optional<Order> getLatestOrderForCustomer(UUID customerId) {
        return orderRepository.findTopByCustomerIdOrderByCreatedAtDesc(customerId);
    }

    @Transactional(readOnly = true)
    public List<TrackingEvent> getTrackingEvents(UUID orderId) {
        return trackingEventRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
    }

    @Transactional(readOnly = true)
    public DelayClassificationResponse getDelayReasons(Order order) {
        Instant now = Instant.now(clock);
        long minutesElapsed = Math.max(0L, Duration.between(order.getCreatedAt(), now).toMinutes());
        Long etaSeconds = computeEta(order);

        if (order.getStatus() == OrderStatus.CANCELLED) {
            return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.CANCELLED,
                    "Order was cancelled.", minutesElapsed, null);
        }
        if (order.getStatus() == OrderStatus.DELIVERED) {
            return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.NONE,
                    "Order has already been delivered.", minutesElapsed, null);
        }
        if (order.getStatus() == OrderStatus.PLACED) {
            if (order.getPaymentStatus() == PaymentStatus.FAILED) {
                return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.PAYMENT_FAILED,
                        "Payment failed, so the restaurant has not accepted this order yet.",
                        minutesElapsed, null);
            }
            if (order.getPaymentStatus() == PaymentStatus.PENDING) {
                return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.PAYMENT_PENDING,
                        "Order is waiting for payment confirmation before the restaurant can accept it.",
                        minutesElapsed, null);
            }
            return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.PREP_DELAY,
                    "Payment succeeded and the order is waiting for the restaurant to accept.",
                    minutesElapsed, null);
        }
        if (order.getStatus() == OrderStatus.ACCEPTED) {
            Instant since = order.getAcceptedAt() != null ? order.getAcceptedAt() : order.getCreatedAt();
            long prepMinutes = Math.max(0L, Duration.between(since, now).toMinutes());
            if (prepMinutes >= PREP_DELAY_MINUTES) {
                return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.PREP_DELAY,
                        "Restaurant has been preparing the order for " + prepMinutes + " minutes.",
                        minutesElapsed, etaSeconds);
            }
            return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.NONE,
                    "Restaurant accepted the order and is preparing it normally (" + prepMinutes + " min elapsed).",
                    minutesElapsed, etaSeconds);
        }
        if (order.getStatus() == OrderStatus.READY) {
            Instant since = order.getReadyAt() != null ? order.getReadyAt() : order.getCreatedAt();
            long waitMinutes = Math.max(0L, Duration.between(since, now).toMinutes());
            boolean hasPendingOffer = offerRepository.existsByOrderIdAndStatus(order.getId(), OfferStatus.PENDING);
            if (order.getRiderId() == null) {
                if (waitMinutes >= RIDER_WAIT_MINUTES || !hasPendingOffer) {
                    return new DelayClassificationResponse(order.getId(), order.getStatus(),
                            DelayReason.NO_RIDER_AVAILABLE,
                            "Food is ready, but no rider has accepted yet (waiting " + waitMinutes + " min).",
                            minutesElapsed, etaSeconds);
                }
                return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.NONE,
                        "Food is ready and a dispatch offer is currently pending with a nearby rider.",
                        minutesElapsed, etaSeconds);
            }
            if (waitMinutes >= PICKUP_DELAY_MINUTES) {
                return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.RIDER_DELAY,
                        "A rider is assigned, but pickup is delayed (" + waitMinutes + " min since ready).",
                        minutesElapsed, etaSeconds);
            }
            return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.NONE,
                    "Food is ready and the assigned rider is on the way to pick it up.",
                    minutesElapsed, etaSeconds);
        }
        if (order.getStatus() == OrderStatus.PICKED_UP) {
            Instant since = order.getPickedUpAt() != null ? order.getPickedUpAt() : order.getCreatedAt();
            long transitMinutes = Math.max(0L, Duration.between(since, now).toMinutes());
            if (transitMinutes >= DELIVERY_DELAY_MINUTES) {
                return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.RIDER_DELAY,
                        "Order has been in transit for " + transitMinutes + " minutes.",
                        minutesElapsed, etaSeconds);
            }
            return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.NONE,
                    "Rider picked up the order and is on the way (" + transitMinutes + " min in transit).",
                    minutesElapsed, etaSeconds);
        }
        return new DelayClassificationResponse(order.getId(), order.getStatus(), DelayReason.NONE,
                "Order is progressing normally.", minutesElapsed, etaSeconds);
    }

    public Long computeEta(Order order) {
        if (order.getRiderId() == null) {
            return null;
        }
        Optional<RiderLocation> location = locationStore.getLocation(order.getRiderId());
        if (location.isEmpty()) {
            return null;
        }
        RiderLocation loc = location.get();
        return etaCalculator.estimateSeconds(
                order.getStatus(), loc.lat(), loc.lng(), order.getDropoffLat(), order.getDropoffLng());
    }

    public Map<String, Object> orderArgs(UUID orderId) {
        return Map.of("order_id", orderId.toString());
    }
}
