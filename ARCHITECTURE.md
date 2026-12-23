# Architecture — Tomato Dispatch

This document describes the system design, data model, concurrency strategy, and trade-offs. **All 6 days are implemented** and verified by 58 automated tests.

---

## 1. Goals and constraints

- 50,000 orders/day in one city (~0.6 orders/sec average, with 5–10× peaks at meal times).
- When an order becomes `READY`, the nearest free rider must receive an offer within seconds.
- No order may be assigned to two riders; no rider may exceed their capacity.
- Riders ping every 5 seconds; silent for 60 seconds means offline.
- Customers see rider location and status live, with an updating ETA.
- Payments are confirmed by a signed mock-provider webhook.
- AI support answers from real order data only — never invents a status.
- Single deployable with clear modules is acceptable.

---

## 2. High-level architecture

```text
                         ┌──────────────────────────────┐
  Customer / Restaurant  │         Spring Boot 4        │
  Rider / Admin / Tests  │                              │
        │                │  ┌────────┐  ┌────────────┐  │
        │ HTTPS + JWT    │  │  Auth  │  │   Orders   │  │
        └───────────────▶│  └────────┘  └─────┬──────┘  │
                         │                    │         │
                         │  ┌────────────┐    │ enqueue │
                         │  │  Riders    │    ▼         │
                         │  └─────┬──────┘  Redis       │
                         │        │ GEO     Streams     │
                         │        │         │           │
                         │        │    ┌────▼────────┐  │
                         │        │    │  Dispatch   │  │
                         │        │    │   worker    │  │
                         │        │    └────┬────────┘  │
                         │        │         │ offers    │
                         │  ┌─────▼─────────▼───────┐  │
                         │  │  Realtime gateway SSE │  │
                         │  └───────────┬───────────┘  │
                         │  ┌───────────▼───────────┐  │
                         │  │ Payments │ AI Support  │  │
                         │  └───────────┬───────────┘  │
                         └──────────────┼──────────────┘
                                        │
                              ┌─────────▼─────────┐
                              │   PostgreSQL      │
                              │ users, orders,    │
                              │ offers, payments  │
                              └───────────────────┘
```

### Modules

| Module | Responsibility | Status |
|---|---|---|
| `auth` / `security` | JWT issue/verify, roles, register/login/me, filter chain | ✅ Implemented |
| `common` | Error envelope, exception handler, validation mapping | ✅ Implemented |
| `config` | Security, CORS, OpenAPI, properties, demo/admin seeding | ✅ Implemented |
| `orders` | Order creation, idempotency, state machine, status updates | ✅ Implemented (Day 2) |
| `riders` | Rider profile, capacity, location ingest, offline sweep, offers list | ✅ Implemented (Day 3) |
| `dispatch` | Queue consumer, nearest-rider search, offers with TTL, atomic accept, surge-aware radius/load balancing, same-restaurant batching + admin surge state | ✅ Implemented (Day 4 + bonus) |
| `tracking` | SSE subscriptions, ETA computation, event fan-out | ✅ Implemented (Day 5) |
| `payments` | HMAC webhook verification, idempotent event processing | ✅ Implemented (Day 5) |
| `support` | Grounded AI answers via tool calls, delay classification | ✅ Implemented (Day 6) |
| `eval` | Flag-gated actor factory for automated tests | ✅ Implemented (Day 6) |
| `ratelimit` | Bonus Redis Lua fixed-window limiter + servlet filter | ✅ Implemented (bonus) |

---

## 3. Authentication and roles

- **JWT HS256**, stateless. Claims: `sub` (user UUID), `email`, `role`, `iat`, `exp`.
- Token lifetime is configurable (`JWT_TTL`, default 24h).
- Passwords hashed with **BCrypt** (cost 10).
- Roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
- `JwtAuthenticationFilter` validates the signature, loads the user from PostgreSQL, rejects inactive users, and sets authorities `ROLE_<role>`.
- Public routes: `/api/auth/register`, `/api/auth/login`, `/docs/**`, `/v3/api-docs/**`, `/actuator/health/**`, `/api/payments/webhook` (HMAC-protected instead), and `/api/eval/**` (guarded by `EVAL_ENABLED` at the controller).
- Admin routes are restricted with `hasRole("ADMIN")`; method security is enabled for finer checks.
- Self-registration cannot create `ADMIN`.

**Trade-off:** loading the user on every request costs one indexed query, but it makes deactivation and role changes take effect immediately. If needed later, a short-lived cache can remove that query.

---

## 4. Error contract

Every error — including 401/403 produced inside the security filter chain — returns:

```json
{
  "timestamp": "...",
  "status": 400,
  "code": "VALIDATION_FAILED",
  "message": "Request validation failed.",
  "path": "/api/auth/register",
  "errors": [{"field": "email", "message": "must be a valid email address"}]
}
```

- `@RestControllerAdvice` handles controller and validation errors.
- `RestAuthenticationEntryPoint` and `RestAccessDeniedHandler` write the same JSON from the filter chain.
- Unexpected exceptions are logged server-side and returned as `INTERNAL_ERROR` without leaking stack traces.

---

## 5. Data model

### Implemented (Days 1–2)

**`app_users`**

| Column | Type | Notes |
|---|---|---|
| `id` | UUID | Primary key |
| `email` | varchar(254) | Unique, stored lowercase |
| `password_hash` | varchar(100) | BCrypt |
| `full_name` | varchar(120) | |
| `phone` | varchar(20) | Optional |
| `role` | varchar(20) | Enum, indexed |
| `active` | boolean | |
| `created_at`, `updated_at` | timestamptz | UTC |

**`orders`**

| Column | Type / Notes |
|---|---|
| `id` | UUID PK |
| `customer_id`, `restaurant_id` | UUID, indexed |
| `rider_id` | UUID nullable (set by dispatch on Day 4, or by the picking-up rider before then) |
| `status` | `PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED` |
| `payment_status` | `PENDING`, `SUCCEEDED`, `FAILED` |
| `total` | `numeric(12,2)`, calculated server-side from items |
| `idempotency_key` | varchar(255); **unique together with `customer_id`** |
| `request_hash` | SHA-256 of the canonical request body, used to detect key reuse with a different payload |
| `delivery_address`, `dropoff_lat`, `dropoff_lng`, `notes` | Optional delivery details |
| `created_at`, `updated_at` | UTC |
| `accepted_at`, `ready_at`, `picked_up_at`, `delivered_at`, `cancelled_at` | Set on the matching transition |

Constraints/indexes: `uk_orders_customer_idempotency (customer_id, idempotency_key)`, indexes on customer, restaurant, and status.

**`order_items`**

`id` (UUID PK), `order_id` (FK, indexed), `name`, `quantity`, `unit_price`, `line_total`, `sort_order`.

**`order_status_events`** (append-only audit trail)

`id` (UUID PK), `order_id` (indexed), `from_status` (nullable for the initial `PLACED` event), `to_status`, `actor_id`, `created_at`.

### Implemented (Days 3–6)

**`rider_profiles`**

`id` (UUID PK), `user_id` (UUID, unique), `capacity`, `active_orders`, `created_at`, `updated_at`.
Constraint `uk_rider_profiles_user`. Capacity is reserved and released with conditional updates (`... where active_orders < capacity`), so concurrent accepts cannot exceed capacity.

**`offers`**

| Column | Notes |
|---|---|
| `id` | UUID PK |
| `order_id`, `rider_id` | Rider offered this order |
| `status` | `PENDING`, `ACCEPTED`, `EXPIRED`, `DECLINED`, `CANCELLED` |
| `expires_at` | `created_at + 30 seconds` |
| `created_at`, `responded_at` | UTC |
| `pending_order_id` | Equals `order_id` only while `status = PENDING`, `null` otherwise |

Unique constraint `uk_offers_pending_order (pending_order_id)` guarantees **at most one pending offer per order** on both PostgreSQL and H2 (a standard unique constraint on a nullable column, equivalent to a partial index). Indexes on `(rider_id, status)`, `order_id`, and `(status, expires_at)`.

**`assignments`**

| Column | Notes |
|---|---|
| `id` | UUID PK |
| `order_id`, `rider_id`, `offer_id` | Assigned rider and the offer that won |
| `active` | boolean |
| `active_order_id` | Equals `order_id` only while `active = true`, `null` once released |
| `accepted_at`, `released_at` | UTC |

Unique constraint `uk_assignments_active_order (active_order_id)` is the database-level **at-most-one-active-assignment-per-order** backstop. Indexes on `order_id` and `(rider_id, active)`.

**`payments`**

`id` (UUID PK), `order_id` (indexed), `amount numeric(12,2)`, `status`, `provider_event_id` (unique), `created_at`.

**`webhook_events`**

`id` (UUID PK), `event_id` (**unique**, `uk_webhook_events_event_id`), `event_type`, `order_id`, `processed_at` — makes webhook handling idempotent under retries and concurrent deliveries.

**`tracking_events`** (append-only timeline for SSE and AI support)

`id` (UUID PK), `order_id`, `status`, `lat`, `lng`, `eta_seconds`, `created_at`. Index `(order_id, created_at)`.

**Redis state** (never the source of truth for business data):

- GEO key `riders:geo` — `GEOADD riders:geo lng lat <riderId>` on every ping.
- Hash `rider:last_seen` — `riderId -> lastSeenEpochMs`.
- Sorted set `riders:online` — scored by `lastSeenEpochMs`; the offline sweep queries only stale members with `ZRANGEBYSCORE` and evicts each with an atomic Lua compare-and-delete so a concurrent ping is never lost.
- Stream `dispatch:ready` — dispatch jobs, consumed by consumer group `dispatch-workers`.
- String keys `lock:order:<orderId>` — short `SET NX PX` locks around dispatch and offer acceptance (released with Lua compare-and-delete).

Tests swap Redis for `InMemoryLocationStore` and `InMemoryDispatchQueue` via `app.riders.location-store=memory` and `app.dispatch.queue-type=memory`.

---

## 6. Order state machine (implemented Day 2)

```text
PLACED ──▶ ACCEPTED ──▶ READY ──▶ PICKED_UP ──▶ DELIVERED
   │           │
   └───────────┴──▶ CANCELLED
```

- Transitions are validated in `OrderService`; illegal transitions return `409 INVALID_TRANSITION`.
- **Actors:** `ACCEPTED`/`READY` by the owning restaurant or admin; `PICKED_UP`/`DELIVERED` by a rider (the assigned rider once dispatch assigns one) or admin; `CANCELLED` by the owning customer, owning restaurant, or admin. Wrong actor returns `403 FORBIDDEN`.
- **Cancellation** is only allowed from `PLACED` or `ACCEPTED`. Once food is `READY`, cancellation is rejected.
- **Payment gate:** `PLACED -> ACCEPTED` requires `paymentStatus = SUCCEEDED`; otherwise `409 PAYMENT_REQUIRED`. The gate can be disabled with `REQUIRE_PAYMENT_BEFORE_ACCEPT=false` for local manual testing.
- **Concurrency:** every transition locks the order row with `SELECT ... FOR UPDATE`, so two concurrent transitions (for example accept + cancel) are serialized and the second sees the updated status.
- **Idempotent creation:** `POST /api/orders` requires `Idempotency-Key`. `(customer_id, idempotency_key)` is unique in PostgreSQL. The same key with the same canonical request hash returns the original order (`Idempotent-Replayed: true`); the same key with a different payload returns `409 IDEMPOTENCY_KEY_REUSED`. Concurrent requests with the same key race on the unique constraint; the loser catches `DataIntegrityViolationException` and resolves the winner's order as a replay.
- Every transition appends a row to `order_status_events` for audit, tracking, and AI support.
- **Server-calculated total:** `sum(quantity * unitPrice)`, stored with scale 2. Client-sent totals are ignored.
- `markPaymentSucceeded` / `markPaymentFailed` are the internal hooks the payment webhook handler will call on Day 5 after signature verification and event de-duplication.

---

## 7. Dispatch and concurrency (implemented Day 4)

**Flow:**

1. `POST /api/orders/:id/status` marks the order `READY` and publishes `OrderReadyEvent`. Its `@TransactionalEventListener(phase = AFTER_COMMIT)` listener pushes a job to the Redis Stream `dispatch:ready` — nothing is dispatched inside the HTTP request.
2. A pool of `DISPATCH_WORKER_THREADS` (default 4) consumers reads the stream through consumer group `dispatch-workers` and searches for the nearest available rider inside `DISPATCH_RADIUS_KM` using `GEOSEARCH riders:geo BYRADIUS ... ASC`.
3. It creates an offer with a **30-second expiry** (`uk_offers_pending_order` enforces one pending offer per order).
4. When the rider accepts, the server atomically claims the offer and assigns the order.
5. If the offer expires or the rider is at capacity, the expiry sweeper cancels/expires it and re-enqueues the order so the next nearest rider gets it.

**Preventing double assignment**

- A per-order Redis lock (`lock:order:<orderId>`, `SET NX PX`) serializes dispatch and acceptance across app instances.
- Offer claim is a single conditional update inside a transaction:

  ```sql
  UPDATE offers
     SET status = 'ACCEPTED', pending_order_id = null, responded_at = now()
   WHERE id = :offerId
     AND rider_id = :riderId
     AND status = 'PENDING'
     AND expires_at > now()
  ```

  If it updates 0 rows, the offer is expired, already accepted, or cancelled → `409 OFFER_EXPIRED` / `OFFER_NOT_AVAILABLE`.

- Order assignment is also conditional (`UPDATE orders SET rider_id = :riderId WHERE id = :orderId AND status = 'READY' AND rider_id IS NULL`).
- The unique constraint `uk_assignments_active_order` on `assignments.active_order_id` is the database-level backstop: even if two transactions raced, only one active assignment insert succeeds → `409 ORDER_ALREADY_ASSIGNED`.
- **Capacity** is reserved atomically before assignment:

  ```sql
  UPDATE rider_profiles
     SET active_orders = active_orders + 1
   WHERE user_id = :riderId
     AND active_orders < capacity;
  ```

  Zero rows updated means the rider is full → `409 RIDER_AT_CAPACITY`; the transaction rolls back the offer claim, the pending offer is cancelled immediately, and the order re-dispatches.

**Late accept after timeout**

- The accept endpoint checks `expires_at > now()` in the same conditional update. If the deadline has passed, it returns `409 OFFER_EXPIRED` and does not assign the rider. The worker may already have offered the order to someone else; the unique assignment constraint guarantees only one rider wins.

**Worker safety**

- Redis Streams consumer groups give at-least-once delivery; the worker is idempotent (creating an offer for an order that already has an active offer is a no-op).
- A sweep job expires overdue offers and re-queues the order if it is still `READY` and unassigned. It also scans for `READY` orders with no rider and no `PENDING` offer (e.g. every rider was full/offline when the order became ready) and re-enqueues them with a 3-second per-order throttle, so waiting orders are offered as soon as capacity or availability returns.

---

## 8. Location writes at scale (implemented Day 3)

- Every rider ping (one per 5 seconds) performs only:
  - `GEOADD riders:geo <lng> <lat> <riderId>` — O(log N);
  - `HSET rider:last_seen <riderId> <epochMs>` — O(1);
  - `ZADD riders:online <epochMs> <riderId>` — O(log N).
- No PostgreSQL write on the ping path.
- `findNearest` runs `GEOSEARCH` ascending and batch-reads `last_seen` via `HMGET`, filtering out riders silent for `>= 60s` even before the background sweep runs.
- `RiderOfflineSweeper` runs on a configurable delay (`RIDER_SWEEP_INTERVAL`, default 10s), queries only expired riders with `ZRANGEBYSCORE riders:online -inf cutoffMs`, and removes each candidate using an atomic Lua script that re-checks `ZSCORE <= cutoffMs` so a ping arriving mid-sweep is never deleted.
- At 1,000 riders, pings are ~200 writes/sec — easily handled by a single Redis instance.
- If the city grows, shard `riders:geo` by city/geohash cell; the API stays the same.

**Why Redis GEO instead of PostGIS:** the hot path is writes + nearest-neighbour queries, both native and very fast in Redis; PostgreSQL keeps durable business state. Trade-off: Redis is not the source of truth for history — optional periodic snapshots can be persisted if analytics need them.

---

## 9. Live tracking and ETA (implemented Day 5)

- `GET /api/orders/:id/track` returns `text/event-stream` (SSE).
- On subscribe, the server sends the current snapshot (`status`, `rider_location`, `eta_seconds`) and then pushes updates on:
  - rider location pings for the assigned rider;
  - order status changes.
- Heartbeat comment every 15 seconds keeps proxies from closing idle connections.
- **ETA** = haversine distance from the rider to drop-off ÷ `max(5 km/h, TRACKING_AVERAGE_SPEED_KMH)` + a handover buffer (`TRACKING_HANDOVER_BUFFER_SECONDS`), with a 30-second floor. Recomputed on every ping; `null`/omitted when no rider is assigned, there are no drop-off coordinates, or the order is delivered/cancelled.
- Timeline rows are persisted to `tracking_events` before commit using the same transaction/connection as the status/assignment change; SSE updates are still broadcast strictly after commit so clients never observe uncommitted state. Rider GPS pings persist timeline rows only while an SSE subscriber is watching the order.
- Access check: only the order's customer, its restaurant, the assigned rider, or an admin may subscribe.
- Spring Security permits `ASYNC`/`ERROR` dispatches so the SSE stream can complete normally.

**Why SSE over WebSocket:** updates are one-way server → client, SSE works over plain HTTP, reconnects automatically, and is simpler to test with `curl`.

---

## 10. Payments (implemented Day 5)

- `POST /api/payments/webhook` accepts `{ "id", "type": "payment.succeeded", "data": { "order_id", "amount" } }`.
- Header: `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`.
- Verification:
  1. Parse `t` and `v1`.
  2. Reject if `|now - t| > 300 seconds` (replay window).
  3. Recompute HMAC over the **raw request body** and compare using a constant-time comparison.
  4. Store `event_id` in `webhook_events` with a unique constraint; duplicate deliveries return `200` without re-applying.
- Only a verified `payment.succeeded` for the matching amount marks the payment succeeded and allows the order to proceed.

---

## 11. AI support (implemented Day 6)

- `POST /api/support/ask` answers questions like “where is my order?” and “why is it late?”.
- It calls real read-only tools:
  - `get_order(order_id)` — status, payment state, timestamps, rider, drop-off;
  - `get_latest_order_for_customer(customer_id)` — used when a customer omits `order_id`;
  - `get_tracking_events(order_id)` — committed timeline;
  - `get_delay_reasons(order_id)` — prep delay, no rider available, rider delay, payment pending/failed, cancelled.
- Every tool invocation is recorded in the response `tool_calls` array with its arguments and observed result.
- The assistant is **deterministic** (no external LLM key required): answers are composed only from tool output, so the endpoint is reliable, testable, and never invents a status. If the order is missing it returns `found: false` with `delay_reason: NOT_FOUND` and no `status`; if it exists but the caller has no access it returns `403`.
- `GET /api/support/orders/{orderId}/delay` exposes the same delay classification for ops dashboards.
- The tool layer is isolated in `SupportTools`, so an LLM can be placed in front of the same grounded tool calls later without changing the contract.

---

## 12. Rate limiting (bonus, implemented)

- `RateLimitFilter` runs after the security chain and applies a fixed-window budget per subject and endpoint:
  - `POST /api/auth/login`: 20/min per client IP (`X-Forwarded-For` first hop, then `X-Real-IP`, then socket address);
  - `POST /api/orders`: 600/min per authenticated customer;
  - `POST /api/riders/{id}/location`: 30/sec per authenticated rider;
  - `POST /api/support/ask`: 30/min per authenticated user.
- `RedisRateLimiter` executes one atomic Lua script on key `rl:<rule>:<subject>:<floor(now/window)>` that increments the counter and sets `PEXPIRE` on the first request. The fixed-window key means each window naturally rolls over and all app instances share the same counters; tests use `InMemoryRateLimiter` with an injectable `Clock`.
- Over-limit requests return `429 Too Many Requests` with the standard error envelope (`code: RATE_LIMITED`), `Retry-After`, and `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset` headers (also exposed through CORS).
- If Redis is temporarily unavailable the limiter fails open (allows the request and logs a warning) so a rate-limit outage cannot block order ingestion. All limits and the store are env-configurable (`RATE_LIMIT_*`).

### 12.1 Surge-aware dispatch (bonus, implemented)

- `DispatchSurgePolicy.evaluate(now)` reads live demand (unassigned `READY` orders via `OrderRepository.countReadyUnassigned`) and supply (online riders from the Redis location store, silent riders excluded immediately). Surge is active when `readyUnassigned >= DISPATCH_SURGE_MIN_PENDING_ORDERS` **and** `readyUnassigned / max(1, onlineRiders) >= DISPATCH_SURGE_DEMAND_SUPPLY_RATIO`.
- When active, dispatch multiplies the search radius by `DISPATCH_SURGE_RADIUS_MULTIPLIER` (default 5 km → 10 km) and `selectCandidate` ranks eligible riders by committed load `(activeOrders + pendingOffers) / capacity`, breaking ties by distance. Offers therefore spread across spare riders instead of stacking on the closest one; normal mode keeps distance-only ordering.
- State flips are logged once (`Dispatch surge ENABLED` / `DISABLED`) with demand, supply, ratio, and effective radius. `GET /api/dispatch/surge` (ADMIN only) exposes the same snapshot for operations and tests.
- Verified by `DispatchFlowTest.surgeExpandsSearchRadiusAndIsExposedThroughAdminEndpoint` and `surgeBalancesOffersAcrossAvailableRidersInsteadOfFillingClosestRiderFirst`; the full 300 orders / 100 riders simulator also runs with surge enabled and still produces zero double assignments.

### 12.2 Same-restaurant order batching (bonus, implemented)

- Before regular candidate selection, `DispatchService.selectBatchPartner` looks for an eligible online rider who already has an accepted order (`READY` or `PICKED_UP`) from the same restaurant and a dropoff within `DISPATCH_BATCH_MAX_DROPOFF_KM` (default 3 km) of the incoming order's dropoff. That rider is offered the second order as a batch partner even if another idle rider is closer.
- Load guards keep batches bounded: the rider must have open capacity, must not already have been offered this order, and committed load `activeOrders + pendingOffers` must be below both capacity and `DISPATCH_BATCH_MAX_ORDERS` (default 2). A third same-restaurant order falls back to normal nearest-rider/surge selection.
- Batching is a dispatch preference only: every order still gets its own offer, atomic accept, assignment row, SSE stream, and ETA. Disable with `DISPATCH_BATCHING_ENABLED=false`.
- Verified by `DispatchFlowTest.batchingPairsSecondOrderFromSameRestaurantWithLoadedRider`, `batchingSkipsDifferentRestaurantAndFarDropoff`, and `batchingStopsAfterTwoOrdersPerRider`.

---

## 13. Trade-offs

| Decision | Benefit | Cost / mitigation |
|---|---|---|
| Modular monolith, one deployable | Simple deploy, single transaction boundary, easy to test | Modules must stay decoupled; extract later if needed |
| PostgreSQL for business state | Strong constraints (unique assignment, idempotency) | Hot location path kept out of Postgres |
| Redis GEO for rider locations | O(log N) nearest queries, cheap high-frequency writes | Extra infrastructure; accept 5s ping cadence |
| JWT stateless auth | No server session store | Revocation needs short TTL or a denylist; DB lookup per request catches deactivation |
| SSE for tracking | Simple, proxy-friendly, auto-reconnect | One-way only (sufficient for tracking) |
| Async dispatch via Redis Streams | HTTP requests stay fast; retries and backpressure | At-least-once delivery requires idempotent worker |
| UUID primary keys | Safe to generate client-side / across services | Slightly larger indexes; acceptable at this scale |
| Demo accounts behind `DEMO_SEED` | Reviewers can log in instantly | Off by default; never enabled with real secrets |

---

## 14. Capacity sanity check (50k orders/day)

- Average: ~0.58 orders/sec; peak (10×): ~6 orders/sec.
- Dispatch work per order: a few Redis reads and one offer row — well within a single worker.
- Rider pings at 1,000 riders: ~200 writes/sec to Redis.
- PostgreSQL sees order/offer/payment writes only, not pings.
- Horizontal scaling path: run multiple stateless app instances; Redis Streams consumer group distributes dispatch; Postgres constraints keep assignment safe.

---

## 15. Day-by-day mapping

| Day | Deliverable | Verification |
|---|---|---|
| 1 | Auth, roles, validation, error envelope, docs, Docker, tests | 10/10 integration tests pass; `/docs` and `/actuator/health` work against real Postgres + Redis |
| 2 | Orders, state machine, idempotency | ✅ 12 order tests pass; duplicate `Idempotency-Key` returns same order; illegal transitions and unpaid accept rejected |
| 3 | Location ingest, offline detection, offers list | ✅ 8 rider integration + 3 Redis store unit tests pass; 60s silence marks rider offline & sweeps atomically |
| 4 | Dispatch worker + atomic accept | ✅ 5 flow + 5 race + 2 Redis guard tests pass (incl. 100 riders / 300 orders, zero double assignment, `409 OFFER_EXPIRED`) |
| 5 | SSE tracking + ETA, payments webhook | ✅ 3 SSE tracking + 5 webhook tests pass (raw-body HMAC, replay window, dedupe, live ETA updates) |
| 6 | AI support, eval hooks, simulator, deploy prep | ✅ 3 support + 2 eval tests pass; `scripts/simulate.py` verified 200 orders / 100 moving riders and 300 orders / 100 riders end-to-end (300/300 delivered, 0 errors, 0 double assignments; ~65s on an idle host, 101.7s on the latest batching + surge run, up to ~198s under a Windows CPU spike with transient Redis timeouts that still drained fully); deploy with `EVAL_ENABLED=true` and `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test` |
| Bonus | Redis fixed-window rate limiting + waiting `READY` order retry + surge-aware radius/load balancing + same-restaurant batching | ✅ 73/73 tests pass (new: waiting-order retry, rate limit 429/envelope/headers/isolation/window reset, Redis limiter Lua + fail-open, surge radius expansion + admin endpoint, surge offer balancing, batch pairing, restaurant/dropoff compatibility, two-order batch cap) |
