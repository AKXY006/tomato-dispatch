package com.tomato.dispatch.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

/**
 * Append-only tracking timeline for an order (status changes and rider
 * location snapshots). Used by live SSE tracking and Day 6 AI support tools.
 */
@Entity
@Table(name = "tracking_events", indexes = {
        @Index(name = "idx_tracking_events_order_time", columnList = "order_id,created_at")
})
public class TrackingEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OrderStatus status;

    @Column
    private Double lat;

    @Column
    private Double lng;

    @Column(name = "eta_seconds")
    private Long etaSeconds;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }

    public static TrackingEvent of(UUID orderId, OrderStatus status, Double lat, Double lng,
            Long etaSeconds, Instant createdAt) {
        TrackingEvent event = new TrackingEvent();
        event.orderId = orderId;
        event.status = status;
        event.lat = lat;
        event.lng = lng;
        event.etaSeconds = etaSeconds;
        event.createdAt = createdAt;
        return event;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public Double getLat() {
        return lat;
    }

    public Double getLng() {
        return lng;
    }

    public Long getEtaSeconds() {
        return etaSeconds;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
