package com.tomato.dispatch.ratelimit;

import static org.hamcrest.Matchers.empty;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.rate-limit.enabled=true",
        "app.rate-limit.store=memory",
        "app.rate-limit.login-per-minute=2",
        "app.rate-limit.orders-per-minute=2",
        "app.rate-limit.location-per-second=2",
        "app.rate-limit.support-per-minute=2"
})
class RateLimitFlowTest {

    @Autowired
    private MockMvc mockMvc;

    record Actor(UUID id, String token) {
    }

    @Test
    void loginIsRateLimitedPerClientIpWith429EnvelopeAndRetryAfter() throws Exception {
        String clientIp = "198.51.100.10";
        String body = """
                {"email":"rate-limit-missing@tomato.test","password":"Password123!"}
                """;

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/auth/login")
                            .header("X-Forwarded-For", clientIp)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/auth/login")
                        .header("X-Forwarded-For", clientIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.path").value("/api/auth/login"))
                .andExpect(jsonPath("$.errors", empty()));

        // A different client IP still has its own login budget.
        mockMvc.perform(post("/api/auth/login")
                        .header("X-Forwarded-For", "198.51.100.11")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void orderCreationIsRateLimitedPerCustomerWithoutAffectingOtherCustomers() throws Exception {
        Actor customer = register("CUSTOMER");
        Actor otherCustomer = register("CUSTOMER");
        Actor restaurant = register("RESTAURANT");

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customer.token())
                        .header("Idempotency-Key", "rl-order-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restaurant.id())))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customer.token())
                        .header("Idempotency-Key", "rl-order-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restaurant.id())))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customer.token())
                        .header("Idempotency-Key", "rl-order-3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restaurant.id())))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.path").value("/api/orders"))
                .andExpect(jsonPath("$.errors", empty()));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + otherCustomer.token())
                        .header("Idempotency-Key", "rl-order-other-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody(restaurant.id())))
                .andExpect(status().isCreated());
    }

    @Test
    void supportAskIsRateLimitedPerUser() throws Exception {
        Actor customer = register("CUSTOMER");
        String body = """
                {"question":"where is my order?"}
                """;

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", "Bearer " + customer.token())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.path").value("/api/support/ask"));
    }

    private Actor register(String role) throws Exception {
        String email = "ratelimit-test-" + UUID.randomUUID() + "@tomato.test";
        MvcResult result = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"Password123!","fullName":"Rate Limit %s","phone":"9876543210","role":"%s"}
                                """.formatted(email, role, role)))
                .andExpect(status().isCreated())
                .andReturn();
        String responseBody = result.getResponse().getContentAsString();
        String token = JsonPath.read(responseBody, "$.accessToken");
        UUID id = UUID.fromString(JsonPath.read(responseBody, "$.user.id"));
        return new Actor(id, token);
    }

    private String orderBody(UUID restaurantId) {
        return """
                {
                  "restaurantId": "%s",
                  "items": [{"name":"Masala Dosa","quantity":2,"unitPrice":150.00}],
                  "dropoffLat": 12.9716,
                  "dropoffLng": 77.5946
                }
                """.formatted(restaurantId);
    }
}
