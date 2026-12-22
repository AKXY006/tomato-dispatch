package com.tomato.dispatch.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.TrackingEvent;
import com.tomato.dispatch.security.AuthUser;
import com.tomato.dispatch.support.dto.DelayClassificationResponse;
import com.tomato.dispatch.support.dto.SupportAskRequest;
import com.tomato.dispatch.support.dto.SupportAskResponse;
import com.tomato.dispatch.support.dto.ToolCallRecord;

/**
 * Grounded support assistant that answers customer and ops questions strictly
 * from {@link SupportTools} outputs. Never invents an order status or ETA.
 */
@Service
public class SupportService {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final SupportTools tools;

    public SupportService(SupportTools tools) {
        this.tools = tools;
    }

    @Transactional(readOnly = true)
    public SupportAskResponse ask(AuthUser actor, SupportAskRequest request) {
        List<ToolCallRecord> toolCalls = new ArrayList<>();
        UUID requestedOrderId = request.orderId() != null ? request.orderId() : extractUuid(request.question());

        Optional<Order> orderOpt;
        if (requestedOrderId != null) {
            orderOpt = tools.getOrder(requestedOrderId);
            toolCalls.add(new ToolCallRecord(
                    "get_order",
                    tools.orderArgs(requestedOrderId),
                    orderOpt.map(o -> "status=" + o.getStatus() + ", payment=" + o.getPaymentStatus())
                            .orElse("order not found")));
        } else if (actor.role() == Role.CUSTOMER) {
            orderOpt = tools.getLatestOrderForCustomer(actor.id());
            toolCalls.add(new ToolCallRecord(
                    "get_latest_order_for_customer",
                    Map.of("customer_id", actor.id().toString()),
                    orderOpt.map(o -> "order_id=" + o.getId() + ", status=" + o.getStatus())
                            .orElse("no orders found for customer")));
        } else {
            return new SupportAskResponse(
                    "Please provide an order_id so I can look up real order status and tracking data.",
                    null, false, null, DelayReason.NOT_FOUND, null, toolCalls, "deterministic");
        }

        if (orderOpt.isEmpty()) {
            return new SupportAskResponse(
                    "I could not find that order in our system, so I cannot report a status for it.",
                    requestedOrderId, false, null, DelayReason.NOT_FOUND, null, toolCalls, "deterministic");
        }

        Order order = orderOpt.get();
        ensureCanAccess(actor, order);

        List<TrackingEvent> events = tools.getTrackingEvents(order.getId());
        toolCalls.add(new ToolCallRecord(
                "get_tracking_events",
                tools.orderArgs(order.getId()),
                events.size() + " event(s) recorded"));

        DelayClassificationResponse delay = tools.getDelayReasons(order);
        toolCalls.add(new ToolCallRecord(
                "get_delay_reasons",
                tools.orderArgs(order.getId()),
                "reason=" + delay.delayReason() + ", eta_seconds=" + delay.etaSeconds()));

        String answer = composeGroundedAnswer(request.question(), order, delay, events);
        return new SupportAskResponse(
                answer,
                order.getId(),
                true,
                order.getStatus(),
                delay.delayReason(),
                delay.etaSeconds(),
                toolCalls,
                "deterministic");
    }

    @Transactional(readOnly = true)
    public DelayClassificationResponse classifyDelay(AuthUser actor, UUID orderId) {
        Order order = tools.getOrder(orderId)
                .orElseThrow(() -> ApiException.notFound("ORDER_NOT_FOUND", "Order not found with id: " + orderId));
        ensureCanAccess(actor, order);
        return tools.getDelayReasons(order);
    }

    private String composeGroundedAnswer(String question, Order order,
            DelayClassificationResponse delay, List<TrackingEvent> events) {
        String lower = question.toLowerCase(Locale.ROOT);
        boolean askingDelay = lower.contains("late") || lower.contains("delay")
                || lower.contains("why") || lower.contains("slow") || lower.contains("stuck");

        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(order.getId())
                .append(" is currently ").append(order.getStatus())
                .append(" (payment: ").append(order.getPaymentStatus()).append(").");

        if (delay.etaSeconds() != null) {
            long etaMinutes = Math.max(1L, Math.round(delay.etaSeconds() / 60.0));
            sb.append(" Estimated arrival: ~").append(etaMinutes)
                    .append(" min (").append(delay.etaSeconds()).append("s).");
        }

        if (askingDelay || delay.delayReason() != DelayReason.NONE) {
            sb.append(" Delay classification: ").append(delay.delayReason())
                    .append(" — ").append(delay.explanation());
        } else if (order.getRiderId() != null) {
            sb.append(" A rider is assigned and ").append(events.size())
                    .append(" tracking update(s) have been recorded.");
        } else {
            sb.append(" ").append(delay.explanation());
        }
        return sb.toString();
    }

    private UUID extractUuid(String text) {
        if (text == null) {
            return null;
        }
        Matcher matcher = UUID_PATTERN.matcher(text);
        return matcher.find() ? UUID.fromString(matcher.group()) : null;
    }

    private void ensureCanAccess(AuthUser actor, Order order) {
        if (actor.role() == Role.ADMIN) {
            return;
        }
        boolean allowed = switch (actor.role()) {
            case CUSTOMER -> order.getCustomerId().equals(actor.id());
            case RESTAURANT -> order.getRestaurantId().equals(actor.id());
            case RIDER -> order.getRiderId() != null && order.getRiderId().equals(actor.id());
            default -> false;
        };
        if (!allowed) {
            throw ApiException.forbidden("FORBIDDEN", "You do not have access to this order.");
        }
    }
}
