package com.tomato.dispatch.orders.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.domain.PaymentStatus;

public record OrderResponse(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        UUID riderId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        BigDecimal total,
        List<OrderItemResponse> items,
        String deliveryAddress,
        Double dropoffLat,
        Double dropoffLng,
        String notes,
        Instant createdAt,
        Instant updatedAt,
        Instant acceptedAt,
        Instant readyAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        Instant cancelledAt) {

    public static OrderResponse from(Order order) {
        List<OrderItemResponse> itemResponses = order.getItems().stream()
                .sorted(Comparator.comparingInt(item -> item.getPosition()))
                .map(OrderItemResponse::from)
                .toList();
        return new OrderResponse(
                order.getId(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getTotal(),
                itemResponses,
                order.getDeliveryAddress(),
                order.getDropoffLat(),
                order.getDropoffLng(),
                order.getNotes(),
                order.getCreatedAt(),
                order.getUpdatedAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                order.getCancelledAt());
    }
}
