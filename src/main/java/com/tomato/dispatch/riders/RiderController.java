package com.tomato.dispatch.riders;

import java.util.UUID;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.tomato.dispatch.dispatch.DispatchService;
import com.tomato.dispatch.dispatch.dto.AcceptOfferResponse;
import com.tomato.dispatch.riders.dto.LocationPingRequest;
import com.tomato.dispatch.riders.dto.NearbyRidersResponse;
import com.tomato.dispatch.riders.dto.RiderLocationResponse;
import com.tomato.dispatch.riders.dto.RiderOffersResponse;
import com.tomato.dispatch.riders.dto.RiderStatusResponse;
import com.tomato.dispatch.security.AuthUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider location ingestion, online status, nearby lookup, and offers")
@SecurityRequirement(name = "bearerAuth")
public class RiderController {

    private final RiderService riderService;
    private final DispatchService dispatchService;

    public RiderController(RiderService riderService, DispatchService dispatchService) {
        this.riderService = riderService;
        this.dispatchService = dispatchService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest a rider location ping", description = """
            Writes the rider's coordinates into Redis GEO (`riders:geo`), records `last_seen`,
            and marks the rider online in `riders:online`. Riders silent for 60 seconds go offline.

            Allowed for the rider themselves or an admin.
            """)
    public RiderLocationResponse updateLocation(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID id,
            @Valid @RequestBody LocationPingRequest request) {
        return riderService.updateLocation(actor, id, request);
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List pending, non-expired dispatch offers for a rider", description = """
            Returns `{"offers": [{"offer_id": "...", "order_id": "..."}]}`.

            Allowed for the rider themselves or an admin.
            """)
    public RiderOffersResponse getOffers(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID id) {
        return riderService.getOffers(actor, id);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Atomically accept a dispatch offer", description = """
            Claims the offer if it is still `PENDING` and unexpired, checks rider capacity,
            assigns the order, and creates the unique active assignment row.

            - Late accept after the 30s timeout returns `409 OFFER_EXPIRED`.
            - Order already assigned to another rider returns `409 ORDER_ALREADY_ASSIGNED`.
            - Rider already at capacity returns `409 RIDER_AT_CAPACITY`.

            Allowed for the rider addressed by the offer or an admin.
            """)
    public AcceptOfferResponse acceptOffer(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID id,
            @PathVariable UUID offerId) {
        return dispatchService.acceptOffer(actor, id, offerId);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get a rider's capacity, online status, and last known location",
            description = "Allowed for the rider themselves or an admin.")
    public RiderStatusResponse getStatus(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID id) {
        return riderService.getStatus(actor, id);
    }

    @GetMapping("/nearby")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Find nearest online riders within a radius (admin only)", description = """
            Uses Redis `GEOSEARCH` (ascending distance) and filters out riders silent for
            longer than the offline threshold.
            """)
    public NearbyRidersResponse findNearby(
            @RequestParam double lat,
            @RequestParam double lng,
            @RequestParam(defaultValue = "5.0") double radiusKm,
            @RequestParam(defaultValue = "10") int limit,
            @RequestParam(defaultValue = "false") boolean onlyAvailable) {
        return new NearbyRidersResponse(riderService.findNearby(lat, lng, radiusKm, limit, onlyAvailable));
    }
}
