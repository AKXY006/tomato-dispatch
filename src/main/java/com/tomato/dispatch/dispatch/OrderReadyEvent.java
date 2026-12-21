package com.tomato.dispatch.dispatch;

import java.util.UUID;

/**
 * Published inside {@code OrderService} when an order transitions to
 * {@code READY}. Consumed strictly {@code AFTER_COMMIT} so dispatch never runs
 * inside the HTTP request or observes uncommitted rows.
 */
public record OrderReadyEvent(UUID orderId) {
}
