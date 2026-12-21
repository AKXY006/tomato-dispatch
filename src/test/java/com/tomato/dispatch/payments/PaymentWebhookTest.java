package com.tomato.dispatch.payments;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.domain.PaymentStatus;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.PaymentRepository;
import com.tomato.dispatch.repository.WebhookEventRepository;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PaymentWebhookTest {

    private static final String TEST_SECRET = "whsec_aiopen_r2_test";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private WebhookEventRepository webhookEventRepository;

    record Actor(UUID id, String token) {
    }

    @Test
    void validWebhookMarksOrderPaidUnlocksAcceptAndDeduplicatesRetries() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "pay-ok-1");

        // Cannot accept before payment succeeds
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurant.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));

        String eventId = "evt_" + UUID.randomUUID();
        String body = """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":598.00}}
                """.formatted(eventId, orderId).trim();
        String sig = signHeader(TEST_SECRET, Instant.now().getEpochSecond(), body);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.event_id").value(eventId))
                .andExpect(jsonPath("$.order_id").value(orderId));

        assertEquals(PaymentStatus.SUCCEEDED,
                orderRepository.findById(UUID.fromString(orderId)).orElseThrow().getPaymentStatus());
        assertEquals(1, paymentRepository.findByOrderId(UUID.fromString(orderId)).size());

        // Replaying the same event_id returns 200 duplicate with no double Payment row
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("duplicate"))
                .andExpect(jsonPath("$.event_id").value(eventId));

        assertEquals(1, paymentRepository.findByOrderId(UUID.fromString(orderId)).size());

        // Restaurant can now accept the paid order
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurant.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    @Test
    void forgedAndTamperedSignaturesAreRejected() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "pay-forge-1");
        String eventId = "evt_" + UUID.randomUUID();
        String body = """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":598.00}}
                """.formatted(eventId, orderId).trim();
        long now = Instant.now().getEpochSecond();

        // Wrong secret
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signHeader("wrong-secret", now, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        // Body modified after signing (single space added -> raw body HMAC mismatch!)
        String sigForOriginal = signHeader(TEST_SECRET, now, body);
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sigForOriginal)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body + " "))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        // Missing header
        mockMvc.perform(post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        assertEquals(PaymentStatus.PENDING,
                orderRepository.findById(UUID.fromString(orderId)).orElseThrow().getPaymentStatus());
    }

    @Test
    void expiredAndFutureTimestampsAreRejected() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "pay-replay-ts-1");
        String body = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":598.00}}
                """.formatted(UUID.randomUUID(), orderId).trim();

        long staleTs = Instant.now().getEpochSecond() - 301;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signHeader(TEST_SECRET, staleTs, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("WEBHOOK_TIMESTAMP_EXPIRED"));

        long futureTs = Instant.now().getEpochSecond() + 301;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signHeader(TEST_SECRET, futureTs, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("WEBHOOK_TIMESTAMP_EXPIRED"));
    }

    @Test
    void amountMismatchIsRejectedWithoutRecordingEvent() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "pay-mismatch-1");
        String eventId = "evt_" + UUID.randomUUID();
        String body = """
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":1.00}}
                """.formatted(eventId, orderId).trim();

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signHeader(TEST_SECRET, Instant.now().getEpochSecond(), body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_MISMATCH"));

        assertEquals(PaymentStatus.PENDING,
                orderRepository.findById(UUID.fromString(orderId)).orElseThrow().getPaymentStatus());
        assertEquals(false, webhookEventRepository.existsByEventId(eventId));
    }

    @Test
    void paymentFailedKeepsAcceptBlocked() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "pay-fail-1");
        String body = """
                {"id":"evt_%s","type":"payment.failed","data":{"order_id":"%s","amount":598.00}}
                """.formatted(UUID.randomUUID(), orderId).trim();

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", signHeader(TEST_SECRET, Instant.now().getEpochSecond(), body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        assertEquals(PaymentStatus.FAILED,
                orderRepository.findById(UUID.fromString(orderId)).orElseThrow().getPaymentStatus());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurant.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_REQUIRED"));
    }

    private String signHeader(String secret, long timestamp, String rawBody) {
        String hex = PaymentSignatureVerifier.computeSignatureHex(
                secret, timestamp, rawBody.getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + hex;
    }

    private String createOrder(Actor customer, Actor restaurant, String key) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customer.token())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "restaurantId": "%s",
                                  "items": [
                                    {"name": "Margherita Pizza", "quantity": 2, "unitPrice": 249.50},
                                    {"name": "Garlic Bread", "quantity": 1, "unitPrice": 99.00}
                                  ],
                                  "dropoffLat": 12.9716,
                                  "dropoffLng": 77.5946
                                }
                                """.formatted(restaurant.id())))
                .andExpect(status().isCreated())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private Actor register(String role) throws Exception {
        String email = "pay-test-" + UUID.randomUUID() + "@tomato.test";
        MvcResult result = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"Password123!","fullName":"Test %s","phone":"9876543210","role":"%s"}
                                """.formatted(email, role, role)))
                .andExpect(status().isCreated())
                .andReturn();
        String body = result.getResponse().getContentAsString();
        return new Actor(
                UUID.fromString(JsonPath.read(body, "$.user.id")),
                JsonPath.read(body, "$.accessToken"));
    }
}
