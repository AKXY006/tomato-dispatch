package com.tomato.dispatch.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.domain.Assignment;
import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.Order;
import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.orders.OrderService;
import com.tomato.dispatch.repository.AssignmentRepository;
import com.tomato.dispatch.repository.OfferRepository;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;
import com.tomato.dispatch.riders.InMemoryLocationStore;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DispatchFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderService orderService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private InMemoryDispatchQueue dispatchQueue;

    @Autowired
    private InMemoryLocationStore locationStore;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OfferRepository offerRepository;

    @Autowired
    private AssignmentRepository assignmentRepository;

    @Autowired
    private RiderProfileRepository riderProfileRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DispatchSurgePolicy surgePolicy;

    record Actor(UUID id, String token) {
    }

    @BeforeEach
    void resetState() {
        locationStore.clear();
        dispatchQueue.clear();
    }

    @Test
    void readyOrderEnqueuesAfterCommitAndWorkerOffersNearestAvailableRider() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor offlineRider = register("RIDER");
        Actor fullRider = register("RIDER");
        Actor nearestRider = register("RIDER");
        Actor fartherRider = register("RIDER");

        Instant now = Instant.now();
        // Offline (silent for 61s) — closest physically, must be skipped
        locationStore.updateLocation(offlineRider.id(), 12.9716, 77.5946, now.minusSeconds(61));
        // Full capacity — very close, must be skipped
        RiderProfile fullProfile = riderProfileRepository.findByUserId(fullRider.id()).orElseThrow();
        fullProfile.setActiveOrders(fullProfile.getCapacity());
        riderProfileRepository.save(fullProfile);
        locationStore.updateLocation(fullRider.id(), 12.9717, 77.5947, now);
        // Nearest eligible rider
        locationStore.updateLocation(nearestRider.id(), 12.9720, 77.5950, now);
        // Farther eligible rider
        locationStore.updateLocation(fartherRider.id(), 12.9800, 77.6000, now);

        UUID orderId = createPaidReadyOrder(customer, restaurant, "disp-ready-1");

        // HTTP request NEVER creates offers synchronously — only enqueues a job
        assertTrue(offerRepository.findOfferedRiderIdsByOrderId(orderId).isEmpty());
        assertEquals(1, dispatchQueue.size());

        DispatchMessage message = dispatchQueue.poll(1).getFirst();
        assertEquals(orderId, message.orderId());
        Offer offer = dispatchService.tryDispatch(message.orderId()).orElseThrow();
        assertEquals(nearestRider.id(), offer.getRiderId());
        assertEquals(OfferStatus.PENDING, offer.getStatus());

        mockMvc.perform(get("/api/riders/" + nearestRider.id() + "/offers")
                        .header("Authorization", "Bearer " + nearestRider.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers[0].offer_id").value(offer.getId().toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId.toString()));
    }

    @Test
    void acceptOfferAssignsAtomicallyAndDeliveredReleasesCapacity() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        Actor otherRider = register("RIDER");
        locationStore.updateLocation(rider.id(), 12.9716, 77.5946, Instant.now());

        UUID orderId = createPaidReadyOrder(customer, restaurant, "disp-accept-1");
        Offer offer = dispatchService.tryDispatch(orderId).orElseThrow();

        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offerId").value(offer.getId().toString()))
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.riderId").value(rider.id().toString()))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.acceptedAt").isNotEmpty());

        Order assignedOrder = orderRepository.findById(orderId).orElseThrow();
        assertEquals(rider.id(), assignedOrder.getRiderId());
        Assignment assignment = assignmentRepository.findByOrderIdAndActiveTrue(orderId).orElseThrow();
        assertEquals(rider.id(), assignment.getRiderId());
        assertEquals(1, riderProfileRepository.findByUserId(rider.id()).orElseThrow().getActiveOrders());

        // Assigned rider cannot accept twice
        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_ALREADY_ACCEPTED"));

        // Another rider cannot pick up an assigned order
        assertEquals(403, changeStatus(otherRider.token(), orderId.toString(), "PICKED_UP").getResponse().getStatus());

        // Assigned rider picks up and delivers — capacity is released
        assertEquals(200, changeStatus(rider.token(), orderId.toString(), "PICKED_UP").getResponse().getStatus());
        assertEquals(200, changeStatus(rider.token(), orderId.toString(), "DELIVERED").getResponse().getStatus());

        assertTrue(assignmentRepository.findByOrderIdAndActiveTrue(orderId).isEmpty());
        assertEquals(0, riderProfileRepository.findByUserId(rider.id()).orElseThrow().getActiveOrders());
    }

    @Test
    void lateAcceptAfterTimeoutReturnsOfferExpiredAndRequeuesNextRider() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor firstRider = register("RIDER");
        Actor secondRider = register("RIDER");

        Instant now = Instant.now();
        locationStore.updateLocation(firstRider.id(), 12.9717, 77.5947, now);
        locationStore.updateLocation(secondRider.id(), 12.9750, 77.5970, now);

        UUID orderId = createPaidReadyOrder(customer, restaurant, "disp-expire-1");
        dispatchQueue.clear();

        Offer firstOffer = dispatchService.tryDispatch(orderId).orElseThrow();
        assertEquals(firstRider.id(), firstOffer.getRiderId());

        // Simulate offer TTL having elapsed (30s passed)
        firstOffer.setExpiresAt(Instant.now().minusSeconds(1));
        offerRepository.saveAndFlush(firstOffer);

        mockMvc.perform(post("/api/riders/" + firstRider.id() + "/offers/" + firstOffer.getId() + "/accept")
                        .header("Authorization", "Bearer " + firstRider.token()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_EXPIRED"));

        assertTrue(orderRepository.findById(orderId).orElseThrow().getRiderId() == null);
        assertEquals(0, riderProfileRepository.findByUserId(firstRider.id()).orElseThrow().getActiveOrders());

        // Sweep expires the timed-out offer and re-queues the order
        int expired = dispatchService.expireAndRequeueOverdueOffers(Instant.now());
        assertEquals(1, expired);
        assertEquals(OfferStatus.EXPIRED, offerRepository.findById(firstOffer.getId()).orElseThrow().getStatus());
        assertEquals(1, dispatchQueue.size());

        // Next dispatch skips firstRider and offers to secondRider
        Offer secondOffer = dispatchService.tryDispatch(orderId).orElseThrow();
        assertEquals(secondRider.id(), secondOffer.getRiderId());
        assertNotEquals(firstOffer.getId(), secondOffer.getId());
    }

    @Test
    void acceptEnforcesAccessControlAndNotFound() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        Actor otherRider = register("RIDER");
        locationStore.updateLocation(rider.id(), 12.9716, 77.5946, Instant.now());

        UUID orderId = createPaidReadyOrder(customer, restaurant, "disp-rbac-1");
        Offer offer = dispatchService.tryDispatch(orderId).orElseThrow();

        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + offer.getId() + "/accept"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", "Bearer " + otherRider.token()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/riders/" + otherRider.id() + "/offers/" + offer.getId() + "/accept")
                        .header("Authorization", "Bearer " + otherRider.token()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + UUID.randomUUID() + "/accept")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("OFFER_NOT_FOUND"));
    }

    @Test
    void waitingReadyOrderIsRequeuedAndOfferedOnceRiderCapacityFreesUp() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");
        Actor rider = register("RIDER");
        RiderProfile profile = riderProfileRepository.findByUserId(rider.id()).orElseThrow();
        profile.setCapacity(1);
        riderProfileRepository.saveAndFlush(profile);
        locationStore.updateLocation(rider.id(), 12.9716, 77.5946, Instant.now());

        UUID firstOrderId = createPaidReadyOrder(customer, restaurant, "disp-retry-1");
        Offer firstOffer = dispatchService.tryDispatch(firstOrderId).orElseThrow();
        assertEquals(200, mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + firstOffer.getId() + "/accept")
                        .header("Authorization", "Bearer " + rider.token()))
                .andReturn().getResponse().getStatus());

        UUID waitingOrderId = createPaidReadyOrder(customer, restaurant, "disp-retry-2");
        dispatchQueue.clear();
        // Rider is at capacity, so the initial attempt creates no offer.
        assertTrue(dispatchService.tryDispatch(waitingOrderId).isEmpty());
        assertTrue(offerRepository.findOfferedRiderIdsByOrderId(waitingOrderId).isEmpty());

        // Rider delivers the first order and capacity is freed.
        assertEquals(200, changeStatus(rider.token(), firstOrderId.toString(), "PICKED_UP").getResponse().getStatus());
        assertEquals(200, changeStatus(rider.token(), firstOrderId.toString(), "DELIVERED").getResponse().getStatus());
        assertEquals(0, riderProfileRepository.findByUserId(rider.id()).orElseThrow().getActiveOrders());

        // The sweeper's retry re-enqueues the waiting READY order and dispatch offers it.
        int requeued = dispatchService.requeueWaitingReadyOrders(Instant.now().plusSeconds(5));
        assertEquals(1, requeued);
        assertEquals(1, dispatchQueue.size());
        UUID queuedOrderId = dispatchQueue.poll(1).getFirst().orderId();
        assertEquals(waitingOrderId, queuedOrderId);

        Offer secondOffer = dispatchService.tryDispatch(waitingOrderId).orElseThrow();
        assertEquals(rider.id(), secondOffer.getRiderId());
    }

    @Test
    void cancelledOrderDoesNotEnqueueDispatch() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        String orderId = createOrder(customer, restaurant, "disp-cancel-1");
        assertEquals(200, changeStatus(customer.token(), orderId, "CANCELLED").getResponse().getStatus());
        assertEquals(0, dispatchQueue.size());
        assertNotNull(orderRepository.findById(UUID.fromString(orderId)).orElseThrow().getCancelledAt());
    }

    @Test
    void surgeExpandsSearchRadiusAndIsExposedThroughAdminEndpoint() throws Exception {
        try {
            resetDispatchBacklog();
            locationStore.clear();

            Actor customer = register("CUSTOMER");
            Actor restaurant = register("RESTAURANT");
            Actor remoteRider = register("RIDER");
            Instant now = Instant.now();
            // ~7 km north of the dropoff: outside the normal 5 km radius, inside the 10 km surge radius.
            locationStore.updateLocation(remoteRider.id(), 12.9716 + 0.063, 77.5946, now);

            UUID orderId = createPaidReadyOrder(customer, restaurant, "disp-surge-radius-1");
            assertFalse(surgePolicy.evaluate(now).surge());
            assertTrue(dispatchService.tryDispatch(orderId).isEmpty());

            createPaidReadyOrder(customer, restaurant, "disp-surge-radius-2");
            createPaidReadyOrder(customer, restaurant, "disp-surge-radius-3");

            DispatchSurgePolicy.SurgeState state = surgePolicy.evaluate(now);
            assertTrue(state.surge());
            assertEquals(3, state.readyUnassignedOrders());
            assertEquals(1, state.onlineRiders());
            assertEquals(5.0, state.baseRadiusKm(), 0.001);
            assertEquals(10.0, state.effectiveRadiusKm(), 0.001);

            Offer offer = dispatchService.tryDispatch(orderId).orElseThrow();
            assertEquals(remoteRider.id(), offer.getRiderId());

            String adminToken = createAndLoginAdmin();
            mockMvc.perform(get("/api/dispatch/surge")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.surge").value(true))
                    .andExpect(jsonPath("$.readyUnassignedOrders").value(3))
                    .andExpect(jsonPath("$.onlineRiders").value(1))
                    .andExpect(jsonPath("$.demandSupplyRatio").value(3.0))
                    .andExpect(jsonPath("$.baseRadiusKm").value(5.0))
                    .andExpect(jsonPath("$.effectiveRadiusKm").value(10.0));
            mockMvc.perform(get("/api/dispatch/surge")
                            .header("Authorization", "Bearer " + customer.token()))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/dispatch/surge"))
                    .andExpect(status().isUnauthorized());
        } finally {
            resetDispatchBacklog();
        }
    }

    @Test
    void surgeBalancesOffersAcrossAvailableRidersInsteadOfFillingClosestRiderFirst() throws Exception {
        try {
            resetDispatchBacklog();
            locationStore.clear();

            Actor customer = register("CUSTOMER");
            Actor restaurant = register("RESTAURANT");
            Actor nearerRider = register("RIDER");
            Actor fartherRider = register("RIDER");
            Instant now = Instant.now();
            locationStore.updateLocation(nearerRider.id(), 12.9720, 77.5950, now);
            locationStore.updateLocation(fartherRider.id(), 12.9728, 77.5958, now);

            UUID firstOrder = createPaidReadyOrder(customer, restaurant, "disp-surge-balance-1");
            UUID secondOrder = createPaidReadyOrder(customer, restaurant, "disp-surge-balance-2");
            UUID thirdOrder = createPaidReadyOrder(customer, restaurant, "disp-surge-balance-3");

            DispatchSurgePolicy.SurgeState state = surgePolicy.evaluate(now);
            assertTrue(state.surge());
            assertEquals(3, state.readyUnassignedOrders());
            assertEquals(2, state.onlineRiders());

            Offer firstOffer = dispatchService.tryDispatch(firstOrder).orElseThrow();
            assertEquals(nearerRider.id(), firstOffer.getRiderId());

            // The closer rider already has one pending offer, so surge mode picks the
            // least-loaded rider instead of reserving the closer rider's full capacity.
            Offer secondOffer = dispatchService.tryDispatch(secondOrder).orElseThrow();
            assertEquals(fartherRider.id(), secondOffer.getRiderId());

            // Both riders now carry one pending offer; distance breaks the tie.
            Offer thirdOffer = dispatchService.tryDispatch(thirdOrder).orElseThrow();
            assertEquals(nearerRider.id(), thirdOffer.getRiderId());
        } finally {
            resetDispatchBacklog();
        }
    }

    @Test
    void batchingPairsSecondOrderFromSameRestaurantWithLoadedRider() throws Exception {
        try {
            resetDispatchBacklog();
            locationStore.clear();

            Actor customer = register("CUSTOMER");
            Actor restaurant = register("RESTAURANT");
            Actor batchRider = register("RIDER");
            Actor otherRider = register("RIDER");
            Instant now = Instant.now();
            locationStore.updateLocation(batchRider.id(), 12.9716, 77.5946, now);
            locationStore.updateLocation(otherRider.id(), 12.9780, 77.6000, now);

            UUID firstOrder = createPaidReadyOrder(customer, restaurant, "disp-batch-1");
            Offer firstOffer = dispatchService.tryDispatch(firstOrder).orElseThrow();
            assertEquals(batchRider.id(), firstOffer.getRiderId());
            acceptOffer(batchRider, firstOffer.getId(), firstOrder);

            // The loaded rider is now farther from the second dropoff than the
            // other rider, but batching still prefers it for the same restaurant.
            locationStore.updateLocation(batchRider.id(), 12.9900, 77.6100, now);
            locationStore.updateLocation(otherRider.id(), 12.9717, 77.5947, now);

            UUID secondOrder = createPaidReadyOrder(customer, restaurant, "disp-batch-2");
            Offer secondOffer = dispatchService.tryDispatch(secondOrder).orElseThrow();
            assertEquals(batchRider.id(), secondOffer.getRiderId());
            acceptOffer(batchRider, secondOffer.getId(), secondOrder);

            assertEquals(2, riderProfileRepository.findByUserId(batchRider.id()).orElseThrow().getActiveOrders());
            assertEquals(2, assignmentRepository.findByRiderIdAndActiveTrue(batchRider.id()).size());
            assertEquals(0, riderProfileRepository.findByUserId(otherRider.id()).orElseThrow().getActiveOrders());
        } finally {
            resetDispatchBacklog();
        }
    }

    @Test
    void batchingSkipsDifferentRestaurantAndFarDropoff() throws Exception {
        try {
            resetDispatchBacklog();
            locationStore.clear();

            Actor customer = register("CUSTOMER");
            Actor restaurantA = register("RESTAURANT");
            Actor restaurantB = register("RESTAURANT");
            Actor batchRider = register("RIDER");
            Actor otherRider = register("RIDER");
            Instant now = Instant.now();
            locationStore.updateLocation(batchRider.id(), 12.9716, 77.5946, now);
            locationStore.updateLocation(otherRider.id(), 12.9780, 77.6000, now);

            UUID firstOrder = createPaidReadyOrder(customer, restaurantA, "disp-batch-compat-1");
            Offer firstOffer = dispatchService.tryDispatch(firstOrder).orElseThrow();
            assertEquals(batchRider.id(), firstOffer.getRiderId());
            acceptOffer(batchRider, firstOffer.getId(), firstOrder);

            // Different restaurant: the other rider is closer, so regular
            // selection picks it and the loaded rider is not batch-paired.
            locationStore.updateLocation(batchRider.id(), 12.9900, 77.6100, now);
            locationStore.updateLocation(otherRider.id(), 12.9717, 77.5947, now);

            UUID otherRestaurantOrder = createPaidReadyOrder(customer, restaurantB, "disp-batch-compat-2");
            Offer otherOffer = dispatchService.tryDispatch(otherRestaurantOrder).orElseThrow();
            assertEquals(otherRider.id(), otherOffer.getRiderId());

            // Same restaurant but dropoffs are >3 km apart: not batch compatible.
            locationStore.updateLocation(batchRider.id(), 12.9990, 77.6260, now);
            locationStore.updateLocation(otherRider.id(), 12.9981, 77.6251, now);
            UUID farDropoffOrder = createPaidReadyOrder(customer, restaurantA, "disp-batch-compat-3",
                    12.9980, 77.6250);
            Offer farOffer = dispatchService.tryDispatch(farDropoffOrder).orElseThrow();
            assertEquals(otherRider.id(), farOffer.getRiderId());
        } finally {
            resetDispatchBacklog();
        }
    }

    @Test
    void batchingStopsAfterTwoOrdersPerRider() throws Exception {
        try {
            resetDispatchBacklog();
            locationStore.clear();

            Actor customer = register("CUSTOMER");
            Actor restaurant = register("RESTAURANT");
            Actor batchRider = register("RIDER");
            Actor otherRider = register("RIDER");
            Instant now = Instant.now();
            locationStore.updateLocation(batchRider.id(), 12.9716, 77.5946, now);
            locationStore.updateLocation(otherRider.id(), 12.9780, 77.6000, now);

            UUID firstOrder = createPaidReadyOrder(customer, restaurant, "disp-batch-limit-1");
            Offer firstOffer = dispatchService.tryDispatch(firstOrder).orElseThrow();
            assertEquals(batchRider.id(), firstOffer.getRiderId());
            acceptOffer(batchRider, firstOffer.getId(), firstOrder);

            // Second order is paired with the loaded rider even though the other
            // rider is now closer to the dropoff.
            locationStore.updateLocation(batchRider.id(), 12.9800, 77.6000, now);
            locationStore.updateLocation(otherRider.id(), 12.9717, 77.5947, now);
            UUID secondOrder = createPaidReadyOrder(customer, restaurant, "disp-batch-limit-2");
            Offer secondOffer = dispatchService.tryDispatch(secondOrder).orElseThrow();
            assertEquals(batchRider.id(), secondOffer.getRiderId());
            acceptOffer(batchRider, secondOffer.getId(), secondOrder);

            // Batch is full at two orders: the third order goes to the closer rider.
            UUID thirdOrder = createPaidReadyOrder(customer, restaurant, "disp-batch-limit-3");
            Offer thirdOffer = dispatchService.tryDispatch(thirdOrder).orElseThrow();
            assertEquals(otherRider.id(), thirdOffer.getRiderId());
            assertEquals(2, riderProfileRepository.findByUserId(batchRider.id()).orElseThrow().getActiveOrders());
        } finally {
            resetDispatchBacklog();
        }
    }

    private void acceptOffer(Actor rider, UUID offerId, UUID orderId) throws Exception {
        mockMvc.perform(post("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offerId").value(offerId.toString()))
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    private void resetDispatchBacklog() {
        jdbcTemplate.update("update offers set status = ?, pending_order_id = null where status = ?",
                OfferStatus.CANCELLED.name(), OfferStatus.PENDING.name());
        jdbcTemplate.update("update orders set status = ? where status = ? and rider_id is null",
                "CANCELLED", "READY");
    }

    private String createAndLoginAdmin() throws Exception {
        String email = "dispatch-admin-" + UUID.randomUUID() + "@tomato.test";
        String password = "Password123!";
        User admin = new User();
        admin.setEmail(email);
        admin.setPasswordHash(passwordEncoder.encode(password));
        admin.setFullName("Dispatch Test Admin");
        admin.setRole(Role.ADMIN);
        userRepository.saveAndFlush(admin);

        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");
    }

    private UUID createPaidReadyOrder(Actor customer, Actor restaurant, String key) throws Exception {
        return createPaidReadyOrder(customer, restaurant, key, 12.9716, 77.5946);
    }

    private UUID createPaidReadyOrder(Actor customer, Actor restaurant, String key,
            double dropoffLat, double dropoffLng) throws Exception {
        String id = createOrder(customer, restaurant, key, dropoffLat, dropoffLng);
        UUID orderId = UUID.fromString(id);
        assertTrue(orderService.markPaymentSucceeded(orderId, new BigDecimal("598.00")));
        assertEquals(200, changeStatus(restaurant.token(), id, "ACCEPTED").getResponse().getStatus());
        assertEquals(200, changeStatus(restaurant.token(), id, "READY").getResponse().getStatus());
        return orderId;
    }

    private String createOrder(Actor customer, Actor restaurant, String key) throws Exception {
        return createOrder(customer, restaurant, key, 12.9716, 77.5946);
    }

    private String createOrder(Actor customer, Actor restaurant, String key,
            double dropoffLat, double dropoffLng) throws Exception {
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
                                  "dropoffLat": %s,
                                  "dropoffLng": %s
                                }
                                """.formatted(restaurant.id(), dropoffLat, dropoffLng)))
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
        String email = "disp-test-" + UUID.randomUUID() + "@tomato.test";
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
