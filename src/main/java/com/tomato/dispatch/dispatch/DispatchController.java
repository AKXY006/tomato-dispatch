package com.tomato.dispatch.dispatch;

import java.time.Clock;
import java.time.Instant;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/dispatch")
@Tag(name = "Dispatch", description = "Dispatch surge observability (admin only)")
@SecurityRequirement(name = "bearerAuth")
public class DispatchController {

    private final DispatchSurgePolicy surgePolicy;
    private final Clock clock;

    public DispatchController(DispatchSurgePolicy surgePolicy, Clock clock) {
        this.surgePolicy = surgePolicy;
        this.clock = clock;
    }

    @GetMapping("/surge")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Inspect current dispatch surge state (admin only)", description = """
            Returns the live demand/supply snapshot used by the dispatch worker:
            ready unassigned orders, online riders, demand/supply ratio, and the
            active search radius. When surge is active the search radius expands
            by `DISPATCH_SURGE_RADIUS_MULTIPLIER` and offers are balanced toward
            the least-loaded available riders.
            """)
    public DispatchSurgePolicy.SurgeState getSurge() {
        return surgePolicy.evaluate(Instant.now(clock));
    }
}
