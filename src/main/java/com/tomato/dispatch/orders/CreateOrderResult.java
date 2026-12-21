package com.tomato.dispatch.orders;

import com.tomato.dispatch.orders.dto.OrderResponse;

public record CreateOrderResult(OrderResponse order, boolean replayed) {
}
