package com.tomato.dispatch.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.tomato.dispatch.domain.WebhookEvent;

public interface WebhookEventRepository extends JpaRepository<WebhookEvent, UUID> {

    boolean existsByEventId(String eventId);
}
