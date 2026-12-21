package com.tomato.dispatch.tracking;

import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.tomato.dispatch.security.AuthUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Tracking", description = "Real-time order tracking over Server-Sent Events (SSE)")
@SecurityRequirement(name = "bearerAuth")
public class TrackingController {

    private final TrackingService trackingService;

    public TrackingController(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to live order tracking (SSE)", description = """
            Streams `text/event-stream` events:

            - `snapshot`: sent immediately on connect with current status, rider coordinates, and `eta_seconds`.
            - `assigned`: sent when a rider accepts the order.
            - `status`: sent on every order status transition.
            - `location`: sent on every rider GPS ping with updated `distance_km` and `eta_seconds`.
            - `: heartbeat` comment every 15s to keep connections open through proxies.

            Allowed for the order's customer, its restaurant, the assigned rider, or an admin.
            """)
    public SseEmitter track(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID id) {
        return trackingService.subscribe(actor, id);
    }
}
