package com.tomato.dispatch.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.tomato.dispatch.domain.OrderStatusEvent;

public interface OrderStatusEventRepository extends JpaRepository<OrderStatusEvent, UUID> {
}
