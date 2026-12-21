package com.tomato.dispatch.orders.dto;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record CreateOrderRequest(
        @NotNull(message = "restaurantId is required")
        UUID restaurantId,

        @NotEmpty(message = "at least one item is required")
        @Size(max = 50, message = "must contain at most 50 items")
        List<@Valid OrderItemRequest> items,

        @Size(max = 500, message = "must be at most 500 characters")
        String deliveryAddress,

        Double dropoffLat,

        Double dropoffLng,

        @Size(max = 500, message = "must be at most 500 characters")
        String notes) {
}
