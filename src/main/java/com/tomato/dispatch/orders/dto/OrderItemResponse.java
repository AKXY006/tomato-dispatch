package com.tomato.dispatch.orders.dto;

import java.math.BigDecimal;
import java.util.UUID;

import com.tomato.dispatch.domain.OrderItem;

public record OrderItemResponse(
        UUID id,
        String name,
        int quantity,
        BigDecimal unitPrice,
        BigDecimal lineTotal) {

    public static OrderItemResponse from(OrderItem item) {
        return new OrderItemResponse(
                item.getId(),
                item.getName(),
                item.getQuantity(),
                item.getUnitPrice(),
                item.getLineTotal());
    }
}
