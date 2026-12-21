package com.tomato.dispatch.dispatch;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.dispatch.queue-type", havingValue = "memory")
public class InMemoryDispatchGuard implements DispatchGuard {

    private final ConcurrentHashMap<UUID, String> locks = new ConcurrentHashMap<>();

    @Override
    public boolean tryLockOrder(UUID orderId, String token, Duration ttl) {
        return locks.putIfAbsent(orderId, token) == null;
    }

    @Override
    public void unlockOrder(UUID orderId, String token) {
        locks.remove(orderId, token);
    }
}
