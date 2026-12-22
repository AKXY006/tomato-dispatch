package com.tomato.dispatch.support.dto;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.support.DelayReason;

public record DelayClassificationResponse(
        @JsonProperty("order_id") UUID orderId,
        OrderStatus status,
        @JsonProperty("delay_reason") DelayReason delayReason,
        String explanation,
        @JsonProperty("minutes_elapsed") long minutesElapsed,
        @JsonProperty("eta_seconds") Long etaSeconds) {
}
