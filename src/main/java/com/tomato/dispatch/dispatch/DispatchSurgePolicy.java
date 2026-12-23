package com.tomato.dispatch.dispatch;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.tomato.dispatch.config.AppProperties;
import com.tomato.dispatch.domain.OrderStatus;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.riders.LocationStore;

/**
 * Evaluates whether the marketplace is currently in dispatch surge.
 * <p>
 * Demand is the number of {@code READY}, unassigned orders waiting for a rider.
 * Supply is the number of online riders. Surge activates when both the absolute
 * backlog and the demand/supply ratio exceed their configured thresholds. In
 * surge mode dispatch expands its search radius and spreads offers across the
 * least-loaded available riders before falling back to distance-only order.
 */
@Component
public class DispatchSurgePolicy {

    private static final Logger log = LoggerFactory.getLogger(DispatchSurgePolicy.class);

    private final OrderRepository orderRepository;
    private final LocationStore locationStore;
    private final AppProperties properties;
    private final AtomicBoolean surgeActive = new AtomicBoolean(false);

    public DispatchSurgePolicy(OrderRepository orderRepository,
            LocationStore locationStore,
            AppProperties properties) {
        this.orderRepository = orderRepository;
        this.locationStore = locationStore;
        this.properties = properties;
    }

    public SurgeState evaluate(Instant now) {
        AppProperties.Dispatch dispatch = properties.dispatch();
        long readyUnassigned = orderRepository.countReadyUnassigned(OrderStatus.READY);
        long onlineRiders = locationStore.onlineCount(now, properties.riders().offlineThreshold());
        double ratio = readyUnassigned / (double) Math.max(1L, onlineRiders);
        boolean surge = readyUnassigned >= dispatch.surgeMinPendingOrders()
                && ratio >= dispatch.surgeDemandSupplyRatio();
        double effectiveRadiusKm = surge
                ? dispatch.radiusKm() * dispatch.surgeRadiusMultiplier()
                : dispatch.radiusKm();

        if (surgeActive.getAndSet(surge) != surge) {
            if (surge) {
                log.info("Dispatch surge ENABLED: readyUnassigned={} onlineRiders={} ratio={} searchRadiusKm={}",
                        readyUnassigned, onlineRiders, round(ratio), round(effectiveRadiusKm));
            } else {
                log.info("Dispatch surge DISABLED: readyUnassigned={} onlineRiders={} ratio={} searchRadiusKm={}",
                        readyUnassigned, onlineRiders, round(ratio), round(effectiveRadiusKm));
            }
        }

        return new SurgeState(
                surge,
                readyUnassigned,
                onlineRiders,
                round(ratio),
                round(dispatch.radiusKm()),
                round(effectiveRadiusKm));
    }

    private double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    public record SurgeState(
            boolean surge,
            long readyUnassignedOrders,
            long onlineRiders,
            double demandSupplyRatio,
            double baseRadiusKm,
            double effectiveRadiusKm) {
    }
}
