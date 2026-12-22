package com.tomato.dispatch.support;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.dispatch.DispatchService;
import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.orders.OrderService;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.riders.InMemoryLocationStore;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SupportFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private InMemoryLocationStore locationStore;

    record Actor(UUID id, String token) {
    }

    @BeforeEach
    void reset() {
        locationStore.clear();
    }

    @Test
    void askAnswersWhereIsMyOrderFromRealDataAndToolCalls() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        locationStore.updateLocation(rider.id(), 12.9750, 77.5970, Instant.now());

        String orderId = createOrder(customer, restaurant, "sup-where-1");
        UUID orderUuid = UUID.fromString(orderId);
        assertTrue(orderService.markPaymentSucceeded(orderUuid, new BigDecimal("598.00")));
        assertEquals(200, changeStatus(restaurant.token(), orderId, "ACCEPTED").getResponse().getStatus());
        assertEquals(200, changeStatus(restaurant.token(), orderId, "READY").getResponse().getStatus());
        Offer offer = dispatchService.tryDispatch(orderUuid).orElseThrow();
        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk());
        assertEquals(200, changeStatus(rider.token(), orderId, "PICKED_UP").getResponse().getStatus());

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"where is my order?","order_id":"%s"}
                                """.formatted(orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.order_id").value(orderId))
                .andExpect(jsonPath("$.status").value("PICKED_UP"))
                .andExpect(jsonPath("$.eta_seconds").isNumber())
                .andExpect(jsonPath("$.delay_reason").value("NONE"))
                .andExpect(jsonPath("$.tool_calls", hasSize(3)))
                .andExpect(jsonPath("$.tool_calls[0].tool").value("get_order"))
                .andExpect(jsonPath("$.tool_calls[1].tool").value("get_tracking_events"))
                .andExpect(jsonPath("$.tool_calls[2].tool").value("get_delay_reasons"))
                .andExpect(jsonPath("$.answer", containsString("PICKED_UP")));

        // Without explicit order_id, resolves the customer's latest order
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_id").value(orderId))
                .andExpect(jsonPath("$.status").value("PICKED_UP"));
    }

    @Test
    void askClassifiesRealDelayReasonsForOpsAndCustomer() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        // 1. PAYMENT_PENDING
        String unpaidOrderId = createOrder(customer, restaurant, "sup-delay-pay-1");
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"why is it late?","order_id":"%s"}
                                """.formatted(unpaidOrderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.delay_reason").value("PAYMENT_PENDING"));

        // 2. PAYMENT_FAILED
        assertTrue(orderService.markPaymentFailed(UUID.fromString(unpaidOrderId)));
        mockMvc.perform(get("/api/support/orders/" + unpaidOrderId + "/delay")
                        .header("Authorization", "Bearer " + customer.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_reason").value("PAYMENT_FAILED"));

        // 3. NO_RIDER_AVAILABLE when READY and no rider/offer exists
        String readyOrderId = createOrder(customer, restaurant, "sup-delay-rider-1");
        UUID readyUuid = UUID.fromString(readyOrderId);
        assertTrue(orderService.markPaymentSucceeded(readyUuid, new BigDecimal("598.00")));
        assertEquals(200, changeStatus(restaurant.token(), readyOrderId, "ACCEPTED").getResponse().getStatus());
        assertEquals(200, changeStatus(restaurant.token(), readyOrderId, "READY").getResponse().getStatus());

        mockMvc.perform(get("/api/support/orders/" + readyOrderId + "/delay")
                        .header("Authorization", "Bearer " + restaurant.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_reason").value("NO_RIDER_AVAILABLE"));

        // 4. PREP_DELAY when ACCEPTED for > 15 minutes
        String prepOrderId = createOrder(customer, restaurant, "sup-delay-prep-1");
        UUID prepUuid = UUID.fromString(prepOrderId);
        assertTrue(orderService.markPaymentSucceeded(prepUuid, new BigDecimal("598.00")));
        assertEquals(200, changeStatus(restaurant.token(), prepOrderId, "ACCEPTED").getResponse().getStatus());
        Order prepOrder = orderRepository.findById(prepUuid).orElseThrow();
        prepOrder.setAcceptedAt(Instant.now().minusSeconds(20 * 60));
        orderRepository.saveAndFlush(prepOrder);

        mockMvc.perform(get("/api/support/orders/" + prepOrderId + "/delay")
                        .header("Authorization", "Bearer " + restaurant.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.delay_reason").value("PREP_DELAY"));
    }

    @Test
    void unknownOrderNeverInventsStatusAndOtherCustomerIsForbidden() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor otherCustomer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        UUID unknownId = UUID.randomUUID();
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"where is order %s?"}
                                """.formatted(unknownId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(false))
                .andExpect(jsonPath("$.status").doesNotExist())
                .andExpect(jsonPath("$.delay_reason").value("NOT_FOUND"))
                .andExpect(jsonPath("$.answer", containsString("could not find")));

        String orderId = createOrder(customer, restaurant, "sup-rbac-1");
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + otherCustomer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":"where is my order?","order_id":"%s"}
                                """.formatted(orderId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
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

    private MvcResult changeStatus(String token, String orderId, String targetStatus) throws Exception {
        return mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"%s"}
                                """.formatted(targetStatus)))
                .andReturn();
    }

    private Actor register(String role) throws Exception {
        String email = "sup-test-" + UUID.randomUUID() + "@tomato.test";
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
