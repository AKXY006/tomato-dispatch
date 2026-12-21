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
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/**
 * A dispatch offer sent to one rider for one order. Offers expire after a short
 * window; the accept path claims them atomically.
 * <p>
 * {@code pendingOrderId} holds {@code orderId} while {@code status = PENDING}
 * and {@code null} otherwise. The unique constraint guarantees at most one
 * active {@code PENDING} offer per order even if multiple dispatch workers run
 * concurrently.
 */
@Entity
@Table(name = "offers",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_offers_pending_order", columnNames = "pending_order_id"),
        indexes = {
                @Index(name = "idx_offers_rider_status", columnList = "rider_id,status"),
                @Index(name = "idx_offers_order", columnList = "order_id"),
                @Index(name = "idx_offers_status_expires", columnList = "status,expires_at")
        })
public class Offer {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OfferStatus status;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "responded_at")
    private Instant respondedAt;

    @Column(name = "pending_order_id")
    private UUID pendingOrderId;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
        syncPendingOrderId();
    }

    @PreUpdate
    void onUpdate() {
        syncPendingOrderId();
    }

    private void syncPendingOrderId() {
        this.pendingOrderId = this.status == OfferStatus.PENDING ? this.orderId : null;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public void setOrderId(UUID orderId) {
        this.orderId = orderId;
        syncPendingOrderId();
    }

    public UUID getRiderId() {
        return riderId;
    }

    public void setRiderId(UUID riderId) {
        this.riderId = riderId;
    }

    public OfferStatus getStatus() {
        return status;
    }

    public void setStatus(OfferStatus status) {
        this.status = status;
        syncPendingOrderId();
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getRespondedAt() {
        return respondedAt;
    }

    public void setRespondedAt(Instant respondedAt) {
        this.respondedAt = respondedAt;
    }

    public UUID getPendingOrderId() {
        return pendingOrderId;
    }
}
