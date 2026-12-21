package com.tomato.dispatch.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * Processed payment webhook events. The unique {@code event_id} constraint
 * guarantees idempotent handling even under concurrent duplicate deliveries.
 */
@Entity
@Table(name = "webhook_events", uniqueConstraints = @UniqueConstraint(
        name = "uk_webhook_events_event_id", columnNames = "event_id"))
public class WebhookEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "event_id", nullable = false, length = 255)
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    @Column(name = "order_id")
    private UUID orderId;

    @Column(name = "processed_at", nullable = false, updatable = false)
    private Instant processedAt;

    @PrePersist
    void onCreate() {
        if (processedAt == null) {
            processedAt = Instant.now();
        }
    }

    public static WebhookEvent of(String eventId, String eventType, UUID orderId, Instant processedAt) {
        WebhookEvent event = new WebhookEvent();
        event.eventId = eventId;
        event.eventType = eventType;
        event.orderId = orderId;
        event.processedAt = processedAt;
        return event;
    }

    public UUID getId() {
        return id;
    }

    public String getEventId() {
        return eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }
}
