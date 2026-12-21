package com.tomato.dispatch.dispatch;

import java.util.UUID;

public record DispatchMessage(String id, UUID orderId) {
}
