package com.tomato.dispatch.riders;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.domain.Offer;
import com.tomato.dispatch.domain.OfferStatus;
import com.tomato.dispatch.domain.RiderProfile;
import com.tomato.dispatch.domain.Role;
import com.tomato.dispatch.domain.User;
import com.tomato.dispatch.repository.OfferRepository;
import com.tomato.dispatch.repository.RiderProfileRepository;
import com.tomato.dispatch.repository.UserRepository;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RiderFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private LocationStore locationStore;

    @Autowired
    private InMemoryLocationStore inMemoryLocationStore;

    @Autowired
    private RiderProfileRepository riderProfileRepository;

    @Autowired
    private OfferRepository offerRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    record Actor(UUID id, String token) {
    }

    @BeforeEach
    void resetLocations() {
        inMemoryLocationStore.clear();
    }

    @Test
    void registeringRiderCreatesProfileWithDefaultCapacity() throws Exception {
        Actor rider = register("RIDER");

        RiderProfile profile = riderProfileRepository.findByUserId(rider.id()).orElseThrow();
        assertEquals(3, profile.getCapacity());
        assertEquals(0, profile.getActiveOrders());
    }

    @Test
    void pingStoresLocationAndMarksRiderOnline() throws Exception {
        Actor rider = register("RIDER");

        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riderId").value(rider.id().toString()))
                .andExpect(jsonPath("$.lat").value(12.9716))
                .andExpect(jsonPath("$.lng").value(77.5946))
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.lastSeenAt").isNotEmpty());

        mockMvc.perform(get("/api/riders/" + rider.id())
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(rider.id().toString()))
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.capacity").value(3))
                .andExpect(jsonPath("$.activeOrders").value(0))
                .andExpect(jsonPath("$.lat").value(12.9716))
                .andExpect(jsonPath("$.lng").value(77.5946));
    }

    @Test
    void invalidLocationCoordinatesAreRejected() throws Exception {
        Actor rider = register("RIDER");

        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 95.0, "lng": 77.5946}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void riderEndpointsEnforceAccessControl() throws Exception {
        Actor rider = register("RIDER");
        Actor otherRider = register("RIDER");
        Actor customer = register("CUSTOMER");
        Actor admin = createAndLoginAdmin();

        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .header("Authorization", "Bearer " + otherRider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/riders/" + rider.id() + "/location")
                        .header("Authorization", "Bearer " + admin.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/riders/" + UUID.randomUUID() + "/location")
                        .header("Authorization", "Bearer " + admin.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RIDER_NOT_FOUND"));

        mockMvc.perform(get("/api/riders/" + rider.id() + "/offers")
                        .header("Authorization", "Bearer " + otherRider.token()))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/riders/nearby?lat=12.9716&lng=77.5946")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isForbidden());
    }

    @Test
    void nearbyQueryReturnsNearestOnlineAndAvailableRiders() throws Exception {
        Actor closest = register("RIDER");
        Actor middle = register("RIDER");
        Actor fullCapacity = register("RIDER");
        Actor farAway = register("RIDER");
        Actor admin = createAndLoginAdmin();

        RiderProfile fullProfile = riderProfileRepository.findByUserId(fullCapacity.id()).orElseThrow();
        fullProfile.setActiveOrders(fullProfile.getCapacity());
        riderProfileRepository.save(fullProfile);

        Instant now = Instant.now();
        locationStore.updateLocation(closest.id(), 12.9720, 77.5950, now);      // ~0.06 km
        locationStore.updateLocation(fullCapacity.id(), 12.9717, 77.5947, now); // ~0.01 km, but full
        locationStore.updateLocation(middle.id(), 12.9810, 77.6000, now);       // ~1.20 km
        locationStore.updateLocation(farAway.id(), 13.1000, 77.7000, now);      // ~18.3 km

        mockMvc.perform(get("/api/riders/nearby?lat=12.9716&lng=77.5946&radiusKm=5&limit=10")
                        .header("Authorization", "Bearer " + admin.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(3)))
                .andExpect(jsonPath("$.riders[0].riderId").value(fullCapacity.id().toString()))
                .andExpect(jsonPath("$.riders[0].available").value(false))
                .andExpect(jsonPath("$.riders[1].riderId").value(closest.id().toString()))
                .andExpect(jsonPath("$.riders[1].available").value(true))
                .andExpect(jsonPath("$.riders[2].riderId").value(middle.id().toString()));

        mockMvc.perform(get("/api/riders/nearby?lat=12.9716&lng=77.5946&radiusKm=5&limit=10&onlyAvailable=true")
                        .header("Authorization", "Bearer " + admin.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(2)))
                .andExpect(jsonPath("$.riders[0].riderId").value(closest.id().toString()))
                .andExpect(jsonPath("$.riders[1].riderId").value(middle.id().toString()));
    }

    @Test
    void silentRiderGoesOfflineAfterSixtySecondsAndIsSwept() throws Exception {
        Actor silentRider = register("RIDER");
        Actor activeRider = register("RIDER");
        Actor admin = createAndLoginAdmin();

        Instant t0 = Instant.now().minusSeconds(61);
        Instant fresh = Instant.now().minusSeconds(5);
        locationStore.updateLocation(silentRider.id(), 12.9716, 77.5946, t0);
        locationStore.updateLocation(activeRider.id(), 12.9720, 77.5950, fresh);

        // Exact boundary check at 59s vs 60s
        assertTrue(locationStore.isOnline(silentRider.id(), t0.plusSeconds(59), Duration.ofSeconds(60)));
        assertFalse(locationStore.isOnline(silentRider.id(), t0.plusSeconds(60), Duration.ofSeconds(60)));

        // Even before sweep runs, silent rider is reported offline and excluded from nearby queries
        mockMvc.perform(get("/api/riders/" + silentRider.id())
                        .header("Authorization", "Bearer " + silentRider.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(false));

        mockMvc.perform(get("/api/riders/nearby?lat=12.9716&lng=77.5946&radiusKm=5")
                        .header("Authorization", "Bearer " + admin.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(1)))
                .andExpect(jsonPath("$.riders[0].riderId").value(activeRider.id().toString()));

        int swept = locationStore.sweepOffline(Instant.now(), Duration.ofSeconds(60));
        assertEquals(1, swept);
        assertTrue(locationStore.getLocation(silentRider.id()).isEmpty());
        assertTrue(locationStore.getLocation(activeRider.id()).isPresent());
        assertEquals(1L, locationStore.onlineCount(Instant.now(), Duration.ofSeconds(60)));
    }

    @Test
    void getOffersReturnsExactContractWithOnlyPendingUnexpiredOffers() throws Exception {
        Actor rider = register("RIDER");
        Actor otherRider = register("RIDER");
        Actor admin = createAndLoginAdmin();

        Instant now = Instant.now();
        Offer first = saveOffer(rider.id(), OfferStatus.PENDING, now.minusSeconds(10), now.plusSeconds(20));
        Offer second = saveOffer(rider.id(), OfferStatus.PENDING, now.minusSeconds(5), now.plusSeconds(25));
        saveOffer(rider.id(), OfferStatus.PENDING, now.minusSeconds(40), now.minusSeconds(1)); // overdue
        saveOffer(rider.id(), OfferStatus.EXPIRED, now.minusSeconds(40), now.plusSeconds(20));
        saveOffer(rider.id(), OfferStatus.ACCEPTED, now.minusSeconds(10), now.plusSeconds(20));
        saveOffer(rider.id(), OfferStatus.DECLINED, now.minusSeconds(10), now.plusSeconds(20));
        saveOffer(otherRider.id(), OfferStatus.PENDING, now.minusSeconds(5), now.plusSeconds(25));

        MvcResult result = mockMvc.perform(get("/api/riders/" + rider.id() + "/offers")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(2)))
                .andExpect(jsonPath("$.offers[0].offer_id").value(first.getId().toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(first.getOrderId().toString()))
                .andExpect(jsonPath("$.offers[1].offer_id").value(second.getId().toString()))
                .andExpect(jsonPath("$.offers[1].order_id").value(second.getOrderId().toString()))
                .andReturn();

        java.util.Map<String, Object> offerJson = JsonPath.read(result.getResponse().getContentAsString(), "$.offers[0]");
        assertTrue(offerJson.keySet().containsAll(List.of("offer_id", "order_id")));
        assertEquals(2, offerJson.size());

        mockMvc.perform(get("/api/riders/" + rider.id() + "/offers")
                        .header("Authorization", "Bearer " + admin.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(2)));
    }

    @Test
    void getOffersReturnsEmptyListWhenRiderHasNoOffers() throws Exception {
        Actor rider = register("RIDER");

        mockMvc.perform(get("/api/riders/" + rider.id() + "/offers")
                        .header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers", hasSize(0)));
    }

    private Offer saveOffer(UUID riderId, OfferStatus status, Instant createdAt, Instant expiresAt) {
        Offer offer = new Offer();
        offer.setOrderId(UUID.randomUUID());
        offer.setRiderId(riderId);
        offer.setStatus(status);
        offer.setCreatedAt(createdAt);
        offer.setExpiresAt(expiresAt);
        return offerRepository.save(offer);
    }

    private Actor register(String role) throws Exception {
        String email = "rider-test-" + UUID.randomUUID() + "@tomato.test";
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

    private Actor createAndLoginAdmin() throws Exception {
        String email = "rider-admin-" + UUID.randomUUID() + "@tomato.test";
        String password = "Password123!";
        User admin = new User();
        admin.setEmail(email);
        admin.setPasswordHash(passwordEncoder.encode(password));
        admin.setFullName("Test Admin");
        admin.setRole(Role.ADMIN);
        admin = userRepository.save(admin);

        MvcResult login = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"%s"}
                                """.formatted(email, password)))
                .andExpect(status().isOk())
                .andReturn();
        return new Actor(admin.getId(), JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken"));
    }
}
