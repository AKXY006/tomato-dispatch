package com.tomato.dispatch.tracking;

import java.util.UUID;

public record OrderAssignedEvent(UUID orderId, UUID riderId) {
}
