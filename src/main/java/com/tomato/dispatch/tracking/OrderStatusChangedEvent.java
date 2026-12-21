package com.tomato.dispatch.tracking;

import java.util.UUID;

import com.tomato.dispatch.domain.OrderStatus;

public record OrderStatusChangedEvent(UUID orderId, OrderStatus status, UUID riderId) {
}
