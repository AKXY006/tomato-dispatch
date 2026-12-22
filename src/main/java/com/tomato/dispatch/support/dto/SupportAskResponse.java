package com.tomato.dispatch.support.dto;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.support.DelayReason;

public record SupportAskResponse(
        String answer,
        @JsonProperty("order_id") UUID orderId,
        boolean found,
        OrderStatus status,
        @JsonProperty("delay_reason") DelayReason delayReason,
        @JsonProperty("eta_seconds") Long etaSeconds,
        @JsonProperty("tool_calls") List<ToolCallRecord> toolCalls,
        String mode) {
}
