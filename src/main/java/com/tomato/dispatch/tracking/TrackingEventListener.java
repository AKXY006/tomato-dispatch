package com.tomato.dispatch.tracking;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Fans out tracking updates strictly after DB transactions commit so SSE
 * subscribers never observe uncommitted status or assignment changes.
 */
@Component
public class TrackingEventListener {

    private final TrackingService trackingService;

    public TrackingEventListener(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void persistOrderStatusChanged(OrderStatusChangedEvent event) {
        trackingService.persistStatusEvent(event.orderId());
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void persistOrderAssigned(OrderAssignedEvent event) {
        trackingService.persistAssignedEvent(event.orderId(), event.riderId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(OrderStatusChangedEvent event) {
        trackingService.onOrderStatusChanged(event.orderId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderAssigned(OrderAssignedEvent event) {
        trackingService.onOrderAssigned(event.orderId(), event.riderId());
    }
}
