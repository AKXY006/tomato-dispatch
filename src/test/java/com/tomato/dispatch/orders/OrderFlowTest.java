package com.tomato.dispatch.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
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
import com.tomato.dispatch.repository.OrderRepository;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrderFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderRepository orderRepository;

    record Actor(UUID id, String token) {
    }

    @Test
    void createOrderReturnsPlacedOrderWithServerCalculatedTotal() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        MvcResult result = postOrder(customer.token(), "key-create-1", orderBody(restaurant.id()));

        assertEquals(201, result.getResponse().getStatus());
        assertEquals("false", result.getResponse().getHeader("Idempotent-Replayed"));
        String body = result.getResponse().getContentAsString();
        assertEquals("PLACED", JsonPath.read(body, "$.status"));
        assertEquals("PENDING", JsonPath.read(body, "$.paymentStatus"));
        assertEquals(customer.id().toString(), JsonPath.read(body, "$.customerId"));
        assertEquals(restaurant.id().toString(), JsonPath.read(body, "$.restaurantId"));
        assertEquals(0, new BigDecimal("598.00").compareTo(readTotal(body)));
        assertEquals(2, ((java.util.List<?>) JsonPath.read(body, "$.items")).size());
    }

    @Test
    void sameKeyReplaysOrderWithoutCreatingDuplicate() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        long before = orderRepository.count();

        MvcResult first = postOrder(customer.token(), "key-replay-1", orderBody(restaurant.id()));
        MvcResult second = postOrder(customer.token(), "key-replay-1", orderBody(restaurant.id()));

        assertEquals(201, first.getResponse().getStatus());
        assertEquals(201, second.getResponse().getStatus());
        assertEquals("false", first.getResponse().getHeader("Idempotent-Replayed"));
        assertEquals("true", second.getResponse().getHeader("Idempotent-Replayed"));
        String firstId = JsonPath.read(first.getResponse().getContentAsString(), "$.id");
        String secondId = JsonPath.read(second.getResponse().getContentAsString(), "$.id");
        assertEquals(firstId, secondId);
        assertEquals(before + 1, orderRepository.count());
    }

    @Test
    void sameKeyWithDifferentPayloadIsRejected() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        assertEquals(201, postOrder(customer.token(), "key-reuse-1", orderBody(restaurant.id())).getResponse().getStatus());

        MvcResult second = postOrder(customer.token(), "key-reuse-1", orderBody(restaurant.id(), 3));
        assertEquals(409, second.getResponse().getStatus());
        assertEquals("IDEMPOTENCY_KEY_REUSED",
                JsonPath.read(second.getResponse().getContentAsString(), "$.code"));
    }

    @Test
    void missingIdempotencyKeyIsRejected() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restaurant.id())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_HEADER"));
    }

    @Test
    void invalidPayloadsAreRejected() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        MvcResult emptyItems = postOrder(customer.token(), "key-invalid-1", """
                {"restaurantId":"%s","items":[]}
                """.formatted(restaurant.id()));
        assertEquals(400, emptyItems.getResponse().getStatus());
        assertEquals("VALIDATION_FAILED",
                JsonPath.read(emptyItems.getResponse().getContentAsString(), "$.code"));

        MvcResult badRestaurant = postOrder(customer.token(), "key-invalid-2", orderBody(UUID.randomUUID()));
        assertEquals(400, badRestaurant.getResponse().getStatus());
        assertEquals("INVALID_RESTAURANT",
                JsonPath.read(badRestaurant.getResponse().getContentAsString(), "$.code"));

        MvcResult badCoordinates = postOrder(customer.token(), "key-invalid-3", """
                {"restaurantId":"%s","items":[{"name":"Pizza","quantity":1,"unitPrice":100.00}],"dropoffLat":12.97}
                """.formatted(restaurant.id()));
        assertEquals(400, badCoordinates.getResponse().getStatus());
        assertEquals("INVALID_COORDINATES",
                JsonPath.read(badCoordinates.getResponse().getContentAsString(), "$.code"));
    }

    @Test
    void getOrderEnforcesAccessControl() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor otherCustomer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor otherRestaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        String orderId = createOrder(customer, restaurant, "key-access-1");

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + customer.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").isNumber());

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + restaurant.token()))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + otherCustomer.token()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + otherRestaurant.token()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/orders/" + orderId))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(get("/api/orders/" + UUID.randomUUID())
                        .header("Authorization", "Bearer " + customer.token()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
    }

    @Test
    void illegalTransitionsAreRejected() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        String orderId = createOrder(customer, restaurant, "key-illegal-1");

        MvcResult readyTooEarly = changeStatus(restaurant.token(), orderId, "READY");
        assertEquals(409, readyTooEarly.getResponse().getStatus());
        assertEquals("INVALID_TRANSITION",
                JsonPath.read(readyTooEarly.getResponse().getContentAsString(), "$.code"));

        MvcResult pickedUpTooEarly = changeStatus(rider.token(), orderId, "PICKED_UP");
        assertEquals(409, pickedUpTooEarly.getResponse().getStatus());
        assertEquals("INVALID_TRANSITION",
                JsonPath.read(pickedUpTooEarly.getResponse().getContentAsString(), "$.code"));

        MvcResult deliveredTooEarly = changeStatus(rider.token(), orderId, "DELIVERED");
        assertEquals(409, deliveredTooEarly.getResponse().getStatus());
        assertEquals("INVALID_TRANSITION",
                JsonPath.read(deliveredTooEarly.getResponse().getContentAsString(), "$.code"));
    }

    @Test
    void acceptRequiresPaymentSuccess() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "key-payment-gate-1");

        MvcResult beforePayment = changeStatus(restaurant.token(), orderId, "ACCEPTED");
        assertEquals(409, beforePayment.getResponse().getStatus());
        assertEquals("PAYMENT_REQUIRED",
                JsonPath.read(beforePayment.getResponse().getContentAsString(), "$.code"));

        assertTrue(orderService.markPaymentSucceeded(UUID.fromString(orderId), new BigDecimal("598.00")));

        MvcResult afterPayment = changeStatus(restaurant.token(), orderId, "ACCEPTED");
        assertEquals(200, afterPayment.getResponse().getStatus());
        assertEquals("ACCEPTED",
                JsonPath.read(afterPayment.getResponse().getContentAsString(), "$.status"));
        assertNotNull(JsonPath.read(afterPayment.getResponse().getContentAsString(), "$.acceptedAt"));
    }

    @Test
    void paymentAmountMismatchIsRejected() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "key-amount-1");

        try {
            orderService.markPaymentSucceeded(UUID.fromString(orderId), new BigDecimal("1.00"));
            throw new AssertionError("Expected AMOUNT_MISMATCH");
        } catch (com.tomato.dispatch.common.ApiException ex) {
            assertEquals("AMOUNT_MISMATCH", ex.getCode());
        }
    }

    @Test
    void fullLifecycleSucceeds() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        String orderId = createOrder(customer, restaurant, "key-lifecycle-1");

        assertTrue(orderService.markPaymentSucceeded(UUID.fromString(orderId), new BigDecimal("598.00")));

        MvcResult accepted = changeStatus(restaurant.token(), orderId, "ACCEPTED");
        assertEquals(200, accepted.getResponse().getStatus());
        assertEquals("ACCEPTED", JsonPath.read(accepted.getResponse().getContentAsString(), "$.status"));

        MvcResult ready = changeStatus(restaurant.token(), orderId, "READY");
        assertEquals(200, ready.getResponse().getStatus());
        assertEquals("READY", JsonPath.read(ready.getResponse().getContentAsString(), "$.status"));

        MvcResult pickedUp = changeStatus(rider.token(), orderId, "PICKED_UP");
        assertEquals(200, pickedUp.getResponse().getStatus());
        String pickedUpBody = pickedUp.getResponse().getContentAsString();
        assertEquals("PICKED_UP", JsonPath.read(pickedUpBody, "$.status"));
        assertEquals(rider.id().toString(), JsonPath.read(pickedUpBody, "$.riderId"));

        MvcResult delivered = changeStatus(rider.token(), orderId, "DELIVERED");
        assertEquals(200, delivered.getResponse().getStatus());
        String deliveredBody = delivered.getResponse().getContentAsString();
        assertEquals("DELIVERED", JsonPath.read(deliveredBody, "$.status"));
        assertNotNull(JsonPath.read(deliveredBody, "$.deliveredAt"));

        MvcResult cancelDelivered = changeStatus(customer.token(), orderId, "CANCELLED");
        assertEquals(409, cancelDelivered.getResponse().getStatus());
        assertEquals("INVALID_TRANSITION",
                JsonPath.read(cancelDelivered.getResponse().getContentAsString(), "$.code"));

        MvcResult repeated = changeStatus(rider.token(), orderId, "DELIVERED");
        assertEquals(200, repeated.getResponse().getStatus());
        assertEquals("DELIVERED", JsonPath.read(repeated.getResponse().getContentAsString(), "$.status"));
    }

    @Test
    void cancellationRulesAreEnforced() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");

        String placedOrder = createOrder(customer, restaurant, "key-cancel-1");
        MvcResult cancelled = changeStatus(customer.token(), placedOrder, "CANCELLED");
        assertEquals(200, cancelled.getResponse().getStatus());
        assertEquals("CANCELLED", JsonPath.read(cancelled.getResponse().getContentAsString(), "$.status"));
        assertNotNull(JsonPath.read(cancelled.getResponse().getContentAsString(), "$.cancelledAt"));

        MvcResult acceptCancelled = changeStatus(restaurant.token(), placedOrder, "ACCEPTED");
        assertEquals(409, acceptCancelled.getResponse().getStatus());
        assertEquals("INVALID_TRANSITION",
                JsonPath.read(acceptCancelled.getResponse().getContentAsString(), "$.code"));

        String readyOrder = createOrder(customer, restaurant, "key-cancel-2");
        assertTrue(orderService.markPaymentSucceeded(UUID.fromString(readyOrder), new BigDecimal("598.00")));
        assertEquals(200, changeStatus(restaurant.token(), readyOrder, "ACCEPTED").getResponse().getStatus());
        assertEquals(200, changeStatus(restaurant.token(), readyOrder, "READY").getResponse().getStatus());

        MvcResult cancelReady = changeStatus(customer.token(), readyOrder, "CANCELLED");
        assertEquals(409, cancelReady.getResponse().getStatus());
        assertEquals("INVALID_TRANSITION",
                JsonPath.read(cancelReady.getResponse().getContentAsString(), "$.code"));

        String acceptedOrder = createOrder(customer, restaurant, "key-cancel-3");
        assertTrue(orderService.markPaymentSucceeded(UUID.fromString(acceptedOrder), new BigDecimal("598.00")));
        assertEquals(200, changeStatus(restaurant.token(), acceptedOrder, "ACCEPTED").getResponse().getStatus());
        assertEquals(200, changeStatus(restaurant.token(), acceptedOrder, "CANCELLED").getResponse().getStatus());

        String riderCancelOrder = createOrder(customer, restaurant, "key-cancel-4");
        MvcResult riderCancel = changeStatus(rider.token(), riderCancelOrder, "CANCELLED");
        assertEquals(403, riderCancel.getResponse().getStatus());
        assertEquals("FORBIDDEN", JsonPath.read(riderCancel.getResponse().getContentAsString(), "$.code"));
    }

    @Test
    void transitionRolesAreEnforced() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor otherRestaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        Actor otherRider = register("RIDER");
        String orderId = createOrder(customer, restaurant, "key-roles-1");
        assertTrue(orderService.markPaymentSucceeded(UUID.fromString(orderId), new BigDecimal("598.00")));

        assertEquals(403, changeStatus(customer.token(), orderId, "ACCEPTED").getResponse().getStatus());
        assertEquals(403, changeStatus(rider.token(), orderId, "ACCEPTED").getResponse().getStatus());
        assertEquals(403, changeStatus(otherRestaurant.token(), orderId, "ACCEPTED").getResponse().getStatus());

        assertEquals(200, changeStatus(restaurant.token(), orderId, "ACCEPTED").getResponse().getStatus());
        assertEquals(200, changeStatus(restaurant.token(), orderId, "READY").getResponse().getStatus());

        assertEquals(403, changeStatus(restaurant.token(), orderId, "PICKED_UP").getResponse().getStatus());
        assertEquals(403, changeStatus(customer.token(), orderId, "PICKED_UP").getResponse().getStatus());
        assertEquals(200, changeStatus(rider.token(), orderId, "PICKED_UP").getResponse().getStatus());
        assertEquals(403, changeStatus(otherRider.token(), orderId, "DELIVERED").getResponse().getStatus());
        assertEquals(200, changeStatus(rider.token(), orderId, "DELIVERED").getResponse().getStatus());
    }

    private Actor register(String role) throws Exception {
        String email = "order-test-" + UUID.randomUUID() + "@tomato.test";
        MvcResult result = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"Password123!","fullName":"Test %s","phone":"9876543210","role":"%s"}
                                """.formatted(email, role, role)))
                .andExpect(status().isCreated())
                .andReturn();
        String body = result.getResponse().getContentAsString();
        String token = JsonPath.read(body, "$.accessToken");
        UUID id = UUID.fromString(JsonPath.read(body, "$.user.id"));
        return new Actor(id, token);
    }

    private String createOrder(Actor customer, Actor restaurant, String idempotencyKey) throws Exception {
        MvcResult result = postOrder(customer.token(), idempotencyKey, orderBody(restaurant.id()));
        assertEquals(201, result.getResponse().getStatus());
        return JsonPath.read(result.getResponse().getContentAsString(), "$.id");
    }

    private MvcResult postOrder(String token, String idempotencyKey, String body) throws Exception {
        return mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private MvcResult changeStatus(String token, String orderId, String targetStatus) throws Exception {
        return mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"%s"}
                                """.formatted(targetStatus)))
                .andReturn();
    }

    private String orderBody(UUID restaurantId) {
        return orderBody(restaurantId, 2);
    }

    private String orderBody(UUID restaurantId, int pizzaQuantity) {
        return """
                {
                  "restaurantId": "%s",
                  "items": [
                    {"name": "Margherita Pizza", "quantity": %d, "unitPrice": 249.50},
                    {"name": "Garlic Bread", "quantity": 1, "unitPrice": 99.00}
                  ],
                  "deliveryAddress": "221B Baker Street",
                  "dropoffLat": 12.9716,
                  "dropoffLng": 77.5946,
                  "notes": "Ring the bell"
                }
                """.formatted(restaurantId, pizzaQuantity);
    }

    private BigDecimal readTotal(String body) {
        Object raw = JsonPath.read(body, "$.total");
        return new BigDecimal(raw.toString());
    }
}
