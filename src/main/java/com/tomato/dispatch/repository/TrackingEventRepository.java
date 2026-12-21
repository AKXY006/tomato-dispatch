package com.tomato.dispatch.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.tomato.dispatch.domain.TrackingEvent;

public interface TrackingEventRepository extends JpaRepository<TrackingEvent, UUID> {

    List<TrackingEvent> findByOrderIdOrderByCreatedAtAsc(UUID orderId);
}
