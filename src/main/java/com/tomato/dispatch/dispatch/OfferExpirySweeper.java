package com.tomato.dispatch.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically expires overdue dispatch offers and re-enqueues unassigned
 * {@code READY} orders so the next nearest rider gets offered.
 */
@Component
@ConditionalOnProperty(name = "app.dispatch.worker-enabled", havingValue = "true", matchIfMissing = true)
public class OfferExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(OfferExpirySweeper.class);

    private final DispatchService dispatchService;

    public OfferExpirySweeper(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @Scheduled(fixedDelayString = "${app.dispatch.expiry-sweep-interval:PT2S}")
    public int sweep() {
        try {
            int expired = dispatchService.expireAndRequeueOverdueOffers();
            int retried = dispatchService.requeueWaitingReadyOrders();
            if (expired > 0 || retried > 0) {
                log.info("Expired {} overdue offer(s) and re-queued {} waiting order(s)", expired, retried);
            }
            return expired + retried;
        } catch (RuntimeException ex) {
            log.warn("Offer expiry sweep failed: {}", ex.getMessage());
            return 0;
        }
    }
}
