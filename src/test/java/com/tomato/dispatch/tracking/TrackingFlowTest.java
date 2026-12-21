package com.tomato.dispatch.tracking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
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
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.domain.TrackingEvent;
import com.tomato.dispatch.orders.OrderService;
import com.tomato.dispatch.repository.TrackingEventRepository;
import com.tomato.dispatch.riders.InMemoryLocationStore;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrackingFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private EtaCalculator etaCalculator;

    @Autowired
    private InMemoryLocationStore locationStore;

    @Autowired
    private TrackingEventRepository trackingEventRepository;

    record Actor(UUID id, String token) {
    }

    @BeforeEach
    void reset() {
        locationStore.clear();
    }

    @Test
    void etaDecreasesAsRiderMovesCloserAndIsNullWhenDelivered() {
        Long farEta = etaCalculator.estimateSeconds(OrderStatus.PICKED_UP, 12.9900, 77.6100, 12.9716, 77.5946);
        Long nearEta = etaCalculator.estimateSeconds(OrderStatus.PICKED_UP, 12.9750, 77.5970, 12.9716, 77.5946);
        Long arrivedEta = etaCalculator.estimateSeconds(OrderStatus.PICKED_UP, 12.9716, 77.5946, 12.9716, 77.5946);
        Long deliveredEta = etaCalculator.estimateSeconds(OrderStatus.DELIVERED, 12.9716, 77.5946, 12.9716, 77.5946);

        assertNotNull(farEta);
        assertNotNull(nearEta);
        assertTrue(farEta > nearEta, "Expected far ETA (" + farEta + ") > near ETA (" + nearEta + ")");
        assertEquals(30L, arrivedEta);
        assertNull(deliveredEta);
    }

    @Test
    void sseStreamsInitialSnapshotThenLocationUpdatesAndStatusCompletion() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");

        // Rider starts ~2.6 km away from dropoff (12.9716, 77.5946)
        locationStore.updateLocation(rider.id(), 12.9900, 77.6100, Instant.now());

        String orderId = createOrder(customer, restaurant, "track-sse-1");
        UUID orderUuid = UUID.fromString(orderId);
        assertTrue(orderService.markPaymentSucceeded(orderUuid, new BigDecimal("598.00")));
        assertEquals(200, changeStatus(restaurant.token(), orderId, "ACCEPTED").getResponse().getStatus());
        assertEquals(200, changeStatus(restaurant.token(), orderId, "READY").getResponse().getStatus());

        Offer offer = dispatchService.tryDispatch(orderUuid).orElseThrow();
        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk());

        // Subscribe to SSE stream
        MvcResult sseStart = mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + customer.token()))
                .andExpect(request().asyncStarted())
                .andReturn();

        // Rider moves closer via ping -> triggers live location event with smaller ETA
        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9750,\"lng\":77.5970}"))
                .andExpect(status().isOk());

        // Rider picks up and delivers -> triggers status events and completes stream
        assertEquals(200, changeStatus(rider.token(), orderId, "PICKED_UP").getResponse().getStatus());
        assertEquals(200, changeStatus(rider.token(), orderId, "DELIVERED").getResponse().getStatus());

        MvcResult completed = mockMvc.perform(asyncDispatch(sseStart))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();

        String stream = completed.getResponse().getContentAsString();
        assertTrue(stream.contains("event:snapshot"), "Expected snapshot event in SSE stream");
        assertTrue(stream.contains("event:location"), "Expected location event in SSE stream");
        assertTrue(stream.contains("event:status"), "Expected status event in SSE stream");
        assertTrue(stream.contains("\"eta_seconds\""), "Expected eta_seconds field in SSE payload");
        assertTrue(stream.contains("\"DELIVERED\""), "Expected DELIVERED event in SSE stream");

        List<TrackingEvent> timeline = trackingEventRepository.findByOrderIdOrderByCreatedAtAsc(orderUuid);
        assertTrue(timeline.size() >= 4, "Expected persisted tracking timeline events");
        assertTrue(timeline.stream().anyMatch(e -> e.getStatus() == OrderStatus.PICKED_UP));
        assertTrue(timeline.stream().anyMatch(e -> e.getStatus() == OrderStatus.DELIVERED));
    }

    @Test
    void trackingEnforcesAccessControl() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor otherCustomer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        String orderId = createOrder(customer, restaurant, "track-rbac-1");

        mockMvc.perform(get("/api/orders/" + orderId + "/track"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + otherCustomer.token()))
                .andExpect(status().isForbidden());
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
        String email = "track-test-" + UUID.randomUUID() + "@tomato.test";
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
