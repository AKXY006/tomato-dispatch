package com.tomato.dispatch.eval.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record EvalActorsRequest(
        @Min(value = 0, message = "riders must be >= 0")
        @Max(value = 500, message = "riders must be <= 500")
        int riders,

        @Min(value = 0, message = "restaurants must be >= 0")
        @Max(value = 500, message = "restaurants must be <= 500")
        int restaurants,

        @Min(value = 0, message = "customers must be >= 0")
        @Max(value = 500, message = "customers must be <= 500")
        int customers,

        @Valid NearLocation near,

        @JsonProperty("rider_capacity")
        @Min(value = 1, message = "rider_capacity must be >= 1")
        @Max(value = 20, message = "rider_capacity must be <= 20")
        Integer riderCapacity) {

    public record NearLocation(
            @NotNull(message = "near.lat is required")
            @DecimalMin(value = "-90.0", message = "near.lat must be between -90 and 90")
            @DecimalMax(value = "90.0", message = "near.lat must be between -90 and 90")
            Double lat,

            @NotNull(message = "near.lng is required")
            @DecimalMin(value = "-180.0", message = "near.lng must be between -180 and 180")
            @DecimalMax(value = "180.0", message = "near.lng must be between -180 and 180")
            Double lng) {
    }
}
