package com.tomato.dispatch.eval;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
@TestPropertySource(properties = "app.eval.enabled=true")
class EvalActorsEnabledTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void evalActorsCreatesActorsWithExactContractAndUsableTokens() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "riders": 3,
                                  "restaurants": 2,
                                  "customers": 2,
                                  "near": {"lat": 12.9716, "lng": 77.5946},
                                  "rider_capacity": 2
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders", hasSize(3)))
                .andExpect(jsonPath("$.riders[0].id").isNotEmpty())
                .andExpect(jsonPath("$.riders[0].token").isNotEmpty())
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants", hasSize(2)))
                .andExpect(jsonPath("$.restaurants[0].id").isNotEmpty())
                .andExpect(jsonPath("$.restaurants[0].token").isNotEmpty())
                .andExpect(jsonPath("$.customers", hasSize(2)))
                .andExpect(jsonPath("$.customers[0].id").isNotEmpty())
                .andExpect(jsonPath("$.customers[0].token").isNotEmpty())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        String riderId = JsonPath.read(body, "$.riders[0].id");
        String riderToken = JsonPath.read(body, "$.riders[0].token");
        String restaurantId = JsonPath.read(body, "$.restaurants[0].id");
        String customerToken = JsonPath.read(body, "$.customers[0].token");

        // Rider is already online near the requested coordinates with capacity=2
        mockMvc.perform(get("/api/riders/" + riderId)
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(true))
                .andExpect(jsonPath("$.capacity").value(2));

        // Returned customer and restaurant tokens work directly with Orders API
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "eval-smoke-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "restaurantId": "%s",
                                  "items": [{"name": "Idli", "quantity": 2, "unitPrice": 50.00}],
                                  "dropoffLat": 12.9716,
                                  "dropoffLng": 77.5946
                                }
                                """.formatted(restaurantId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(100.00));
    }
}
