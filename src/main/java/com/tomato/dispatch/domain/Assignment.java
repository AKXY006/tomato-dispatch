package com.tomato.dispatch.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * Durable record of a rider assigned to an order.
 * <p>
 * {@code activeOrderId} holds {@code orderId} while {@code active = true} and
 * {@code null} once released. A standard UNIQUE constraint on that nullable
 * column enforces "at most one active assignment per order" on both PostgreSQL
 * and H2 (equivalent to PostgreSQL's partial unique index
 * {@code WHERE active = true}).
 */
@Entity
@Table(name = "assignments",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_assignments_active_order", columnNames = "active_order_id"),
        indexes = {
                @Index(name = "idx_assignments_order", columnList = "order_id"),
                @Index(name = "idx_assignments_rider_active", columnList = "rider_id,active")
        })
public class Assignment {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Column(name = "offer_id")
    private UUID offerId;

    @Column(nullable = false)
    private boolean active = true;

    @Column(name = "active_order_id")
    private UUID activeOrderId;

    @Column(name = "accepted_at", nullable = false, updatable = false)
    private Instant acceptedAt;

    @Column(name = "released_at")
    private Instant releasedAt;

    @PrePersist
    void onCreate() {
        if (acceptedAt == null) {
            acceptedAt = Instant.now();
        }
        this.activeOrderId = this.active ? this.orderId : null;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public void setOrderId(UUID orderId) {
        this.orderId = orderId;
        if (this.active) {
            this.activeOrderId = orderId;
        }
    }

    public UUID getRiderId() {
        return riderId;
    }

    public void setRiderId(UUID riderId) {
        this.riderId = riderId;
    }

    public UUID getOfferId() {
        return offerId;
    }

    public void setOfferId(UUID offerId) {
        this.offerId = offerId;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
        this.activeOrderId = active ? this.orderId : null;
    }

    public UUID getActiveOrderId() {
        return activeOrderId;
    }

    public Instant getAcceptedAt() {
        return acceptedAt;
    }

    public void setAcceptedAt(Instant acceptedAt) {
        this.acceptedAt = acceptedAt;
    }

    public Instant getReleasedAt() {
        return releasedAt;
    }

    public void setReleasedAt(Instant releasedAt) {
        this.releasedAt = releasedAt;
    }
}
