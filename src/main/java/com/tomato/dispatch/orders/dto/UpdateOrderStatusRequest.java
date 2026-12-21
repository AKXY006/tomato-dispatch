package com.tomato.dispatch.orders.dto;

import com.tomato.dispatch.domain.OrderStatus;

import jakarta.validation.constraints.NotNull;

public record UpdateOrderStatusRequest(
        @NotNull(message = "status is required")
        OrderStatus status) {
}
