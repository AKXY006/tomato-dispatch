package com.tomato.dispatch.dispatch;

import java.time.Duration;
import java.util.UUID;

/**
 * Per-order short-lived lock serializing hot accept/dispatch attempts before
 * they hit PostgreSQL. Database unique constraints and conditional updates
 * remain the authoritative guarantee even if a lock expires or Redis restarts.
 */
public interface DispatchGuard {

    boolean tryLockOrder(UUID orderId, String token, Duration ttl);

    void unlockOrder(UUID orderId, String token);
}
