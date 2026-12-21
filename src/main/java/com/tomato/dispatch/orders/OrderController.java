package com.tomato.dispatch.orders;

import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.tomato.dispatch.orders.dto.CreateOrderRequest;
import com.tomato.dispatch.orders.dto.OrderResponse;
import com.tomato.dispatch.orders.dto.UpdateOrderStatusRequest;
import com.tomato.dispatch.security.AuthUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order creation, lookup, and state transitions")
@SecurityRequirement(name = "bearerAuth")
public class OrderController {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final String IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed";

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Create an order (idempotent via the Idempotency-Key header)", description = """
            Requires a CUSTOMER token and an `Idempotency-Key` header.

            - First request with a key creates the order (`201`, `Idempotent-Replayed: false`).
            - Repeating the same key with the same payload returns the same order
              (`201`, `Idempotent-Replayed: true`) and never creates a duplicate.
            - Reusing the key with a different payload returns `409 IDEMPOTENCY_KEY_REUSED`.

            `total` is calculated by the server as the sum of `quantity * unitPrice`.
            New orders start as `PLACED` with `paymentStatus = PENDING`.
            """)
    public ResponseEntity<OrderResponse> create(
            @AuthenticationPrincipal AuthUser actor,
            @Parameter(description = "Client-generated unique key for this order attempt", required = true)
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        try {
            CreateOrderResult result = orderService.create(actor, idempotencyKey, request);
            return created(result);
        } catch (DataIntegrityViolationException ex) {
            // Two concurrent requests used the same key: the unique constraint
            // picked a winner, so return the winner's order as a replay.
            CreateOrderResult result = orderService.resolveReplay(actor, idempotencyKey, request);
            return created(result);
        }
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get an order by ID",
            description = "Visible to the order's customer, its restaurant, the assigned rider, and admins.")
    public OrderResponse get(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID id) {
        return orderService.get(actor, id);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Move an order to a new status", description = """
            Legal transitions:

            `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`

            `CANCELLED` is allowed only from `PLACED` or `ACCEPTED` (by the owning customer,
            the owning restaurant, or an admin).

            - `ACCEPTED` and `READY`: owning restaurant or admin.
            - `ACCEPTED` additionally requires `paymentStatus = SUCCEEDED` (see the payment webhook).
            - `PICKED_UP` and `DELIVERED`: rider (the assigned rider once dispatch assigns one) or admin.
            - Repeating the current status is a no-op and returns `200`.

            Illegal transitions return `409 INVALID_TRANSITION`.
            """)
    public OrderResponse updateStatus(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID id,
            @Valid @RequestBody UpdateOrderStatusRequest request) {
        return orderService.updateStatus(actor, id, request.status());
    }

    private ResponseEntity<OrderResponse> created(CreateOrderResult result) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(IDEMPOTENT_REPLAYED_HEADER, Boolean.toString(result.replayed()))
                .body(result.order());
    }
}
