package com.tomato.dispatch.payments;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.domain.Payment;
import com.tomato.dispatch.domain.PaymentStatus;
import com.tomato.dispatch.domain.WebhookEvent;
import com.tomato.dispatch.orders.OrderService;
import com.tomato.dispatch.repository.PaymentRepository;
import com.tomato.dispatch.repository.WebhookEventRepository;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Verifies signed payment provider webhooks, de-duplicates event IDs
 * idempotently, and updates order payment state.
 */
@Service
public class PaymentWebhookService {

    private final PaymentSignatureVerifier signatureVerifier;
    private final WebhookEventRepository webhookEventRepository;
    private final PaymentRepository paymentRepository;
    private final OrderService orderService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public PaymentWebhookService(PaymentSignatureVerifier signatureVerifier,
            WebhookEventRepository webhookEventRepository,
            PaymentRepository paymentRepository,
            OrderService orderService,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.signatureVerifier = signatureVerifier;
        this.webhookEventRepository = webhookEventRepository;
        this.paymentRepository = paymentRepository;
        this.orderService = orderService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    public PaymentWebhookResponse handleWebhook(String signatureHeader, byte[] rawBody) {
        Instant now = Instant.now(clock);
        byte[] safeBody = rawBody == null ? new byte[0] : rawBody;
        signatureVerifier.verify(signatureHeader, safeBody, now);

        ParsedEvent event = parsePayload(safeBody);

        if (webhookEventRepository.existsByEventId(event.eventId())) {
            return new PaymentWebhookResponse("duplicate", event.eventId(), event.orderId());
        }

        try {
            return transactionTemplate.execute(status -> applyEvent(event, now));
        } catch (DataIntegrityViolationException ex) {
            // Two concurrent deliveries carried the same event_id.
            return new PaymentWebhookResponse("duplicate", event.eventId(), event.orderId());
        }
    }

    private PaymentWebhookResponse applyEvent(ParsedEvent event, Instant now) {
        webhookEventRepository.saveAndFlush(WebhookEvent.of(event.eventId(), event.type(), event.orderId(), now));

        if ("payment.succeeded".equals(event.type())) {
            if (event.orderId() == null || event.amount() == null) {
                throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD",
                        "payment.succeeded requires data.order_id and data.amount.");
            }
            boolean applied = orderService.markPaymentSucceeded(event.orderId(), event.amount());
            if (!applied) {
                return new PaymentWebhookResponse("ignored", event.eventId(), event.orderId());
            }
            Payment payment = new Payment();
            payment.setOrderId(event.orderId());
            payment.setAmount(event.amount().setScale(2, RoundingMode.HALF_UP));
            payment.setStatus(PaymentStatus.SUCCEEDED);
            payment.setProviderEventId(event.eventId());
            paymentRepository.save(payment);
            return new PaymentWebhookResponse("processed", event.eventId(), event.orderId());
        }

        if ("payment.failed".equals(event.type())) {
            if (event.orderId() == null) {
                throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD",
                        "payment.failed requires data.order_id.");
            }
            boolean applied = orderService.markPaymentFailed(event.orderId());
            if (!applied) {
                return new PaymentWebhookResponse("ignored", event.eventId(), event.orderId());
            }
            Payment payment = new Payment();
            payment.setOrderId(event.orderId());
            payment.setAmount(event.amount() != null
                    ? event.amount().setScale(2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));
            payment.setStatus(PaymentStatus.FAILED);
            payment.setProviderEventId(event.eventId());
            paymentRepository.save(payment);
            return new PaymentWebhookResponse("processed", event.eventId(), event.orderId());
        }

        return new PaymentWebhookResponse("ignored", event.eventId(), event.orderId());
    }

    private ParsedEvent parsePayload(byte[] rawBody) {
        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (JacksonException ex) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD", "Webhook body must be valid JSON.");
        }
        String eventId = textOrNull(root, "id");
        String type = textOrNull(root, "type");
        if (eventId == null || type == null) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD",
                    "Webhook body must contain non-empty 'id' and 'type'.");
        }
        JsonNode data = root.get("data");
        UUID orderId = null;
        BigDecimal amount = null;
        if (data != null && data.isObject()) {
            String rawOrderId = textOrNull(data, "order_id");
            if (rawOrderId != null) {
                try {
                    orderId = UUID.fromString(rawOrderId);
                } catch (IllegalArgumentException ex) {
                    throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD",
                            "data.order_id must be a valid UUID.");
                }
            }
            JsonNode amountNode = data.get("amount");
            if (amountNode != null && !amountNode.isNull()) {
                try {
                    amount = amountNode.isNumber()
                            ? amountNode.decimalValue()
                            : new BigDecimal(amountNode.asString().trim());
                } catch (NumberFormatException ex) {
                    throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD",
                            "data.amount must be a valid decimal number.");
                }
            }
        }
        return new ParsedEvent(eventId, type, orderId, amount);
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asString();
        return text == null || text.isBlank() ? null : text.trim();
    }

    private record ParsedEvent(String eventId, String type, UUID orderId, BigDecimal amount) {
    }
}
