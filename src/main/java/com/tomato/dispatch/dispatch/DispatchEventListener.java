package com.tomato.dispatch.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Enqueues a {@code READY} order into the async {@link DispatchQueue} strictly
 * after the DB transaction commits so the worker always sees the committed
 * state and rolled-back transitions never produce offers.
 */
@Component
public class DispatchEventListener {

    private static final Logger log = LoggerFactory.getLogger(DispatchEventListener.class);

    private final DispatchQueue dispatchQueue;

    public DispatchEventListener(DispatchQueue dispatchQueue) {
        this.dispatchQueue = dispatchQueue;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderReady(OrderReadyEvent event) {
        try {
            dispatchQueue.enqueue(event.orderId());
            log.debug("Enqueued order {} for async dispatch", event.orderId());
        } catch (RuntimeException ex) {
            log.error("Failed to enqueue order {} for dispatch: {}", event.orderId(), ex.getMessage());
        }
    }
}
