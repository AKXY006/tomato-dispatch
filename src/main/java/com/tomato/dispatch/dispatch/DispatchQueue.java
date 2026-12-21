package com.tomato.dispatch.dispatch;

import java.util.List;
import java.util.UUID;

/**
 * Asynchronous queue decoupling order state transitions from dispatch offer
 * creation. Backed by Redis Streams in production and an in-memory queue in
 * Redis-less tests.
 */
public interface DispatchQueue {

    void enqueue(UUID orderId);

    List<DispatchMessage> poll(int maxCount);

    void acknowledge(DispatchMessage message);
}
