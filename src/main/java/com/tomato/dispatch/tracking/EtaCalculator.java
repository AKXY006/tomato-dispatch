package com.tomato.dispatch.tracking;

import org.springframework.stereotype.Component;

import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.riders.GeoDistance;

/**
 * Estimates remaining delivery time from haversine distance divided by a
 * configurable urban average speed plus a small handover buffer.
 */
@Component
public class EtaCalculator {

    private static final double MIN_SPEED_KMH = 5.0;
    private static final long MIN_ETA_SECONDS = 30L;

    private final AppProperties properties;

    public EtaCalculator(AppProperties properties) {
        this.properties = properties;
    }

    public Long estimateSeconds(OrderStatus status,
            Double riderLat, Double riderLng,
            Double dropoffLat, Double dropoffLng) {
        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return null;
        }
        if (riderLat == null || riderLng == null || dropoffLat == null || dropoffLng == null) {
            return null;
        }
        double distanceKm = GeoDistance.haversineKm(riderLat, riderLng, dropoffLat, dropoffLng);
        double speedKmh = Math.max(MIN_SPEED_KMH, properties.tracking().averageSpeedKmh());
        long handoverBuffer = Math.max(0L, properties.tracking().handoverBufferSeconds());
        long travelSeconds = Math.round((distanceKm / speedKmh) * 3600.0);
        if (distanceKm <= 0.05) {
            return MIN_ETA_SECONDS;
        }
        return Math.max(MIN_ETA_SECONDS, travelSeconds + handoverBuffer);
    }

    public Double distanceKm(Double riderLat, Double riderLng, Double dropoffLat, Double dropoffLng) {
        if (riderLat == null || riderLng == null || dropoffLat == null || dropoffLng == null) {
            return null;
        }
        double km = GeoDistance.haversineKm(riderLat, riderLng, dropoffLat, dropoffLng);
        return Math.round(km * 1000.0) / 1000.0;
    }
}
