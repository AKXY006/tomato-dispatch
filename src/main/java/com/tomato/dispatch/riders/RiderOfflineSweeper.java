package com.tomato.dispatch.riders;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.tomato.dispatch.config.AppProperties;

/**
 * Periodically evicts riders who have not pinged within the configured
 * offline threshold (default 60 seconds).
 */
@Component
@ConditionalOnProperty(name = "app.riders.sweep-enabled", havingValue = "true", matchIfMissing = true)
public class RiderOfflineSweeper {

    private static final Logger log = LoggerFactory.getLogger(RiderOfflineSweeper.class);

    private final LocationStore locationStore;
    private final AppProperties properties;
    private final Clock clock;

    public RiderOfflineSweeper(LocationStore locationStore, AppProperties properties, Clock clock) {
        this.locationStore = locationStore;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.riders.sweep-interval:PT10S}")
    public int sweep() {
        Duration threshold = properties.riders().offlineThreshold();
        try {
            int removed = locationStore.sweepOffline(Instant.now(clock), threshold);
            if (removed > 0) {
                log.info("Marked {} silent rider(s) offline (threshold={})", removed, threshold);
            }
            return removed;
        } catch (RuntimeException ex) {
            log.warn("Rider offline sweep failed: {}", ex.getMessage());
            return 0;
        }
    }
}
