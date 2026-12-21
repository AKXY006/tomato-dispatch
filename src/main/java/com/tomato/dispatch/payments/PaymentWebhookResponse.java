package com.tomato.dispatch.payments;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

public record PaymentWebhookResponse(
        String status,
        @JsonProperty("event_id") String eventId,
        @JsonProperty("order_id") UUID orderId) {
}
