package com.tomato.dispatch.orders;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.dispatch.OrderReadyEvent;
import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.OrderItem;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.domain.OrderStatusEvent;
import com.tomato.dispatch.domain.PaymentStatus;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.orders.dto.CreateOrderRequest;
import com.tomato.dispatch.orders.dto.OrderItemRequest;
import com.tomato.dispatch.orders.dto.OrderResponse;
import com.tomato.dispatch.repository.AssignmentRepository;
import com.tomato.dispatch.repository.OfferRepository;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.OrderStatusEventRepository;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;
import com.tomato.dispatch.security.AuthUser;
import com.tomato.dispatch.tracking.OrderStatusChangedEvent;

@Service
public class OrderService {

    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;

    private final OrderRepository orderRepository;
    private final OrderStatusEventRepository statusEventRepository;
    private final UserRepository userRepository;
    private final AssignmentRepository assignmentRepository;
    private final OfferRepository offerRepository;
    private final RiderProfileRepository riderProfileRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final AppProperties properties;

    public OrderService(OrderRepository orderRepository,
            OrderStatusEventRepository statusEventRepository,
            UserRepository userRepository,
            AssignmentRepository assignmentRepository,
            OfferRepository offerRepository,
            RiderProfileRepository riderProfileRepository,
            ApplicationEventPublisher eventPublisher,
            AppProperties properties) {
        this.orderRepository = orderRepository;
        this.statusEventRepository = statusEventRepository;
        this.userRepository = userRepository;
        this.assignmentRepository = assignmentRepository;
        this.offerRepository = offerRepository;
        this.riderProfileRepository = riderProfileRepository;
        this.eventPublisher = eventPublisher;
        this.properties = properties;
    }

    /**
     * Creates an order. The (customerId, Idempotency-Key) pair is unique:
     * replaying the same key with the same payload returns the original order,
     * while reusing the key with a different payload is rejected.
     */
    @Transactional
    public CreateOrderResult create(AuthUser actor, String idempotencyKey, CreateOrderRequest request) {
        if (actor.role() != Role.CUSTOMER) {
            throw ApiException.forbidden("FORBIDDEN", "Only customers can create orders.");
        }
        String key = normalizeIdempotencyKey(idempotencyKey);
        validateCoordinates(request.dropoffLat(), request.dropoffLng());
        String requestHash = hashRequest(request);

        Optional<Order> existing = orderRepository.findByCustomerIdAndIdempotencyKey(actor.id(), key);
        if (existing.isPresent()) {
            return replayOrConflict(existing.get(), requestHash);
        }

        User restaurant = userRepository.findById(request.restaurantId())
                .filter(user -> user.isActive() && user.getRole() == Role.RESTAURANT)
                .orElseThrow(() -> ApiException.badRequest("INVALID_RESTAURANT",
                        "restaurantId must reference an active restaurant account."));

        Order order = new Order();
        order.setCustomerId(actor.id());
        order.setRestaurantId(restaurant.getId());
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setIdempotencyKey(key);
        order.setRequestHash(requestHash);
        order.setDeliveryAddress(trimToNull(request.deliveryAddress()));
        order.setDropoffLat(request.dropoffLat());
        order.setDropoffLng(request.dropoffLng());
        order.setNotes(trimToNull(request.notes()));

        BigDecimal total = BigDecimal.ZERO;
        int position = 0;
        for (OrderItemRequest itemRequest : request.items()) {
            BigDecimal unitPrice = itemRequest.unitPrice().setScale(2, RoundingMode.HALF_UP);
            BigDecimal lineTotal = unitPrice.multiply(BigDecimal.valueOf(itemRequest.quantity()))
                    .setScale(2, RoundingMode.HALF_UP);

            OrderItem item = new OrderItem();
            item.setOrder(order);
            item.setName(itemRequest.name().trim());
            item.setQuantity(itemRequest.quantity());
            item.setUnitPrice(unitPrice);
            item.setLineTotal(lineTotal);
            item.setPosition(position++);
            order.getItems().add(item);

            total = total.add(lineTotal);
        }
        order.setTotal(total.setScale(2, RoundingMode.HALF_UP));

        orderRepository.saveAndFlush(order);
        statusEventRepository.save(OrderStatusEvent.of(order.getId(), null, OrderStatus.PLACED, actor.id()));
        eventPublisher.publishEvent(new OrderStatusChangedEvent(order.getId(), OrderStatus.PLACED, null));
        return new CreateOrderResult(OrderResponse.from(order), false);
    }

    /**
     * Called after a unique-constraint race on order creation: resolves the
     * winner's order and returns it as an idempotent replay.
     */
    @Transactional(readOnly = true)
    public CreateOrderResult resolveReplay(AuthUser actor, String idempotencyKey, CreateOrderRequest request) {
        String key = normalizeIdempotencyKey(idempotencyKey);
        String requestHash = hashRequest(request);
        Order existing = orderRepository.findByCustomerIdAndIdempotencyKey(actor.id(), key)
                .orElseThrow(() -> ApiException.conflict("CONFLICT",
                        "Order could not be created because of a concurrent request. Retry with the same Idempotency-Key."));
        return replayOrConflict(existing, requestHash);
    }

    @Transactional(readOnly = true)
    public OrderResponse get(AuthUser actor, UUID orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> orderNotFound(orderId));
        ensureCanView(actor, order);
        return OrderResponse.from(order);
    }

    /**
     * Applies a state-machine transition with row-level locking so concurrent
     * status updates on the same order are serialized.
     */
    @Transactional
    public OrderResponse updateStatus(AuthUser actor, UUID orderId, OrderStatus target) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> orderNotFound(orderId));
        OrderStatus current = order.getStatus();

        if (current == target) {
            ensureCanView(actor, order);
            return OrderResponse.from(order);
        }
        if (!isLegalTransition(current, target)) {
            throw ApiException.conflict("INVALID_TRANSITION",
                    "Cannot change order status from " + current + " to " + target + ".");
        }
        ensureCanTransition(actor, order, target);

        if (target == OrderStatus.ACCEPTED
                && properties.orders().requirePaymentBeforeAccept()
                && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            throw ApiException.conflict("PAYMENT_REQUIRED",
                    "Order can only be accepted after payment succeeds.");
        }

        Instant now = Instant.now();
        UUID assignedRiderId = order.getRiderId();
        order.setStatus(target);
        switch (target) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> order.setReadyAt(now);
            case PICKED_UP -> {
                order.setPickedUpAt(now);
                if (order.getRiderId() == null && actor.role() == Role.RIDER) {
                    order.setRiderId(actor.id());
                }
            }
            case DELIVERED -> order.setDeliveredAt(now);
            case CANCELLED -> order.setCancelledAt(now);
            default -> {
                // PLACED is only set at creation.
            }
        }
        Order savedOrder = orderRepository.saveAndFlush(order);
        statusEventRepository.save(OrderStatusEvent.of(savedOrder.getId(), current, target, actor.id()));
        eventPublisher.publishEvent(
                new OrderStatusChangedEvent(savedOrder.getId(), target, savedOrder.getRiderId()));
        OrderResponse response = OrderResponse.from(savedOrder);

        if (target == OrderStatus.READY) {
            // Enqueued AFTER_COMMIT by DispatchEventListener — never dispatched inside HTTP.
            eventPublisher.publishEvent(new OrderReadyEvent(savedOrder.getId()));
        } else if (target == OrderStatus.PICKED_UP) {
            offerRepository.cancelPendingOffersForOrder(
                    savedOrder.getId(), OfferStatus.PENDING, OfferStatus.CANCELLED, now);
        } else if (target == OrderStatus.DELIVERED || target == OrderStatus.CANCELLED) {
            offerRepository.cancelPendingOffersForOrder(
                    savedOrder.getId(), OfferStatus.PENDING, OfferStatus.CANCELLED, now);
            int released = assignmentRepository.deactivateByOrderId(savedOrder.getId(), now);
            if (released > 0 && assignedRiderId != null) {
                riderProfileRepository.releaseCapacity(assignedRiderId, now);
            }
        }
        return response;
    }

    /**
     * Marks the order as paid. Called by the payment webhook handler (Day 5)
     * after the signature has been verified and the event de-duplicated.
     */
    @Transactional
    public boolean markPaymentSucceeded(UUID orderId, BigDecimal amount) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getStatus() == OrderStatus.CANCELLED) {
            return false;
        }
        if (order.getPaymentStatus() == PaymentStatus.SUCCEEDED) {
            return true;
        }
        if (amount == null || order.getTotal().compareTo(amount) != 0) {
            throw ApiException.badRequest("AMOUNT_MISMATCH",
                    "Payment amount does not match the order total.");
        }
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        orderRepository.save(order);
        return true;
    }

    @Transactional
    public boolean markPaymentFailed(UUID orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null || order.getPaymentStatus() == PaymentStatus.SUCCEEDED
                || order.getStatus() == OrderStatus.CANCELLED) {
            return false;
        }
        order.setPaymentStatus(PaymentStatus.FAILED);
        orderRepository.save(order);
        return true;
    }

    private CreateOrderResult replayOrConflict(Order existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used with a different request payload.");
        }
        return new CreateOrderResult(OrderResponse.from(existing), true);
    }

    private boolean isLegalTransition(OrderStatus from, OrderStatus to) {
        return switch (from) {
            case PLACED -> to == OrderStatus.ACCEPTED || to == OrderStatus.CANCELLED;
            case ACCEPTED -> to == OrderStatus.READY || to == OrderStatus.CANCELLED;
            case READY -> to == OrderStatus.PICKED_UP;
            case PICKED_UP -> to == OrderStatus.DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }

    private void ensureCanView(AuthUser actor, Order order) {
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
            throw ApiException.forbidden("FORBIDDEN", "You do not have access to this order.");
        }
    }

    private void ensureCanTransition(AuthUser actor, Order order, OrderStatus target) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        switch (target) {
            case ACCEPTED, READY -> {
                if (actor.role() != Role.RESTAURANT || !order.getRestaurantId().equals(actor.id())) {
                    throw ApiException.forbidden("FORBIDDEN",
                            "Only the restaurant that owns this order can " + target.name().toLowerCase() + " it.");
                }
            }
            case PICKED_UP, DELIVERED -> {
                if (actor.role() != Role.RIDER) {
                    throw ApiException.forbidden("FORBIDDEN", "Only a rider can mark an order as " + target + ".");
                }
                if (order.getRiderId() != null && !order.getRiderId().equals(actor.id())) {
                    throw ApiException.forbidden("FORBIDDEN", "This order is assigned to another rider.");
                }
            }
            case CANCELLED -> {
                boolean ownerCustomer = actor.role() == Role.CUSTOMER
                        && order.getCustomerId().equals(actor.id());
                boolean ownerRestaurant = actor.role() == Role.RESTAURANT
                        && order.getRestaurantId().equals(actor.id());
                if (!ownerCustomer && !ownerRestaurant) {
                    throw ApiException.forbidden("FORBIDDEN",
                            "Only the customer, the restaurant, or an admin can cancel this order.");
                }
            }
            default -> throw ApiException.forbidden("FORBIDDEN", "You cannot perform this transition.");
        }
    }

    private ApiException orderNotFound(UUID orderId) {
        return ApiException.notFound("ORDER_NOT_FOUND", "Order not found with id: " + orderId);
    }

    private String normalizeIdempotencyKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key header must not be blank.");
        }
        String key = rawKey.trim();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters.");
        }
        return key;
    }

    private void validateCoordinates(Double lat, Double lng) {
        if ((lat == null) != (lng == null)) {
            throw ApiException.badRequest("INVALID_COORDINATES",
                    "dropoffLat and dropoffLng must be provided together.");
        }
        if (lat != null && (lat < -90.0 || lat > 90.0)) {
            throw ApiException.badRequest("INVALID_COORDINATES", "dropoffLat must be between -90 and 90.");
        }
        if (lng != null && (lng < -180.0 || lng > 180.0)) {
            throw ApiException.badRequest("INVALID_COORDINATES", "dropoffLng must be between -180 and 180.");
        }
    }

    private String hashRequest(CreateOrderRequest request) {
        StringBuilder canonical = new StringBuilder();
        canonical.append(request.restaurantId()).append('|');
        for (OrderItemRequest item : request.items()) {
            canonical.append(item.name().trim()).append(':')
                    .append(item.quantity()).append(':')
                    .append(item.unitPrice().stripTrailingZeros().toPlainString()).append(';');
        }
        canonical.append('|').append(nullToEmpty(trimToNull(request.deliveryAddress())))
                .append('|').append(request.dropoffLat())
                .append('|').append(request.dropoffLng())
                .append('|').append(nullToEmpty(trimToNull(request.notes())));

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
