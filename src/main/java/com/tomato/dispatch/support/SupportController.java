package com.tomato.dispatch.support;

import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.tomato.dispatch.security.AuthUser;
import com.tomato.dispatch.support.dto.DelayClassificationResponse;
import com.tomato.dispatch.support.dto.SupportAskRequest;
import com.tomato.dispatch.support.dto.SupportAskResponse;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/support")
@Tag(name = "AI Support", description = "Grounded order Q&A via tool calls and ops delay classification")
@SecurityRequirement(name = "bearerAuth")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(summary = "Ask grounded questions about an order", description = """
            Answers questions such as "where is my order?" and "why is it late?" strictly
            from real database and Redis state using tool calls (`get_order`,
            `get_tracking_events`, `get_delay_reasons`). Never invents an order status.
            """)
    public SupportAskResponse ask(
            @AuthenticationPrincipal AuthUser actor,
            @Valid @RequestBody SupportAskRequest request) {
        return supportService.ask(actor, request);
    }

    @GetMapping("/orders/{orderId}/delay")
    @Operation(summary = "Classify delay reason for an order (ops/support)")
    public DelayClassificationResponse classifyDelay(
            @AuthenticationPrincipal AuthUser actor,
            @PathVariable UUID orderId) {
        return supportService.classifyDelay(actor, orderId);
    }
}
