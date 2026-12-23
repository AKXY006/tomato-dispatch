# AI Usage Log

This project is built with AI assistance as a pair-programming tool. This log records what the AI helped with, what was reviewed or changed by hand, and the guardrails used. It is updated as the build progresses.

## Tools

| Tool | Model | Role |
|---|---|---|
| OpenCode (coding agent) | DeepSeek V4.1 Flash | Scaffolding, code generation, tests, documentation drafts |
| Human author (Akshay Kumar) | — | Requirements, design decisions, review, verification, deployment |

## Guardrails

- No real secrets are given to the AI or committed to the repository. `.env` is git-ignored; only `.env.example` with placeholders is committed.
- Every generated behaviour has a test or a manual check before it is considered done.
- Concurrency-critical code (dispatch claim, capacity checks, webhook verification) is reviewed line by line and covered by dedicated tests.
- The AI does not invent API endpoints or statuses: the contract comes from the brief and is kept exactly.

## Log

### 2026-12-21 — Day 1: foundation

| Task | AI contribution | Human review / verification |
|---|---|---|
| Project skeleton | Generated Spring Initializr project (Java 21, Spring Boot 4.2.1, Maven) with web, security, JPA, Redis, validation, actuator starters | Checked dependency set and package layout |
| Dependencies | Added springdoc 3.2.1, jjwt 0.13.0, H2 test dependency | Verified versions resolve and compile |
| Auth | Drafted `User` entity, `AuthService`, `AuthController`, JWT service/filter, security config, role rules | Reviewed role restrictions, password hashing, token claims, 401/403 behaviour |
| Validation and errors | Drafted request DTO validation and `GlobalExceptionHandler` plus security error writers | Verified every error path returns the same envelope |
| Tests | Drafted 10 MockMvc integration tests | Ran `mvn test` — 10/10 passing |
| Docker and config | Drafted `Dockerfile`, `docker-compose.yml`, `.env.example`, `application.yml` | Ran against real PostgreSQL 16 + Redis 7; checked `/actuator/health`, `/docs`, register/login |
| Docs | Drafted `README.md`, `ARCHITECTURE.md`, `AI_USAGE.md` | Corrected details, checked against the brief and submission checklist |

**Prompts used (summarised):**

1. “Build Day 1 of the Tomato dispatch backend: Spring Boot skeleton, JWT auth with four roles, validation, one error format, Swagger at `/docs`, eval flag, Docker, tests.”
2. “Follow the submission checklist: README with setup, `.env.example`, test logins, feature status, AI usage log; ARCHITECTURE.md with diagram, data model, trade-offs; exact endpoint names.”
3. “Add integration tests for registration, login, validation errors, and protected endpoints.”

**Outcome:** Day 1 scope complete; tests pass; app verified against PostgreSQL and Redis.

### 2026-12-21 — Day 2: orders, state machine, idempotency

| Task | AI contribution | Human review / verification |
|---|---|---|
| Order data model | Drafted `Order`, `OrderItem`, `OrderStatusEvent`, `OrderStatus`, `PaymentStatus` entities with unique `(customer_id, idempotency_key)` and indexes | Reviewed constraints, cascade rules, and timestamp fields |
| Idempotent creation | Drafted `OrderService.create` with canonical request hashing, replay detection, key-reuse conflict, and race handling on `DataIntegrityViolationException` | Reviewed replay semantics and concurrent-request fallback |
| State machine | Drafted transition table, role checks, cancellation rules, payment gate, and `SELECT ... FOR UPDATE` locking | Verified every legal/illegal path and actor rule |
| Payment hooks | Drafted `markPaymentSucceeded` / `markPaymentFailed` for the Day 5 webhook | Verified amount check and idempotency |
| API layer | Drafted `OrderController` endpoints and OpenAPI descriptions | Checked status codes, `Idempotent-Replayed` header, exact paths from the brief |
| Tests | Drafted 12 MockMvc integration tests for orders | Ran `mvn test` — 22/22 passing; smoke-tested against PostgreSQL 16 + Redis 7 |
| Docs | Updated README, ARCHITECTURE, and this log | Checked contract status and examples |

**Prompts used (summarised):**

1. “Implement Day 2: `POST /api/orders` with `Idempotency-Key`, `GET /api/orders/:id`, `POST /api/orders/:id/status`, order state machine with cancellation rules, server-calculated total.”
2. “Add integration tests for idempotent replay, key reuse with a different payload, illegal transitions, payment gate, cancellation rules, and role enforcement.”

**Outcome:** Day 2 scope complete; 22/22 tests pass; order endpoints verified against real PostgreSQL and Redis.

---

### 2026-12-22 — Day 3: riders, location store, offline detection

| Task | AI contribution | Human review / verification |
|---|---|---|
| Location store | Drafted `LocationStore`, `RedisLocationStore` (`riders:geo`, `rider:last_seen`, `riders:online` ZSET, atomic Lua sweep), `InMemoryLocationStore`, `GeoDistance` | Verified `(lng, lat)` argument order for Redis GEO and stale-check-on-read + race-safe Lua eviction |
| Offline sweeper | Drafted `RiderOfflineSweeper` and `SchedulingConfig` with injectable `Clock` | Verified configurable threshold (`PT60S`) and sweep interval (`PT10S`) |
| Rider profiles & API | Drafted `RiderService`, `RiderController` (`POST /api/riders/{id}/location`, `GET /api/riders/{id}/offers`, `GET /api/riders/{id}`, `GET /api/riders/nearby`), DTOs, and profile creation in `AuthService` / `DataSeeder` | Verified zero Postgres writes on ping path, RBAC, and exact `{"offers": [{"offer_id", "order_id"}]}` contract |
| Tests | Drafted 8 `RiderFlowTest` integration tests and 3 `RedisLocationStoreTest` unit tests | Ran `mvn test` — 33/33 passing (fixed `GeoArgs` → `GeoSearchCommandArgs` compile error and `JsonPath` map assertion) |
| Docs | Updated `README.md`, `ARCHITECTURE.md`, `.env.example`, and this log | Checked contract status and test counts |

**Outcome:** Day 3 scope complete; 33/33 tests pass.

---

### 2026-12-22 — Day 4 & Day 5: dispatch concurrency, SSE tracking, payments webhook

| Task | AI contribution | Human review / verification |
|---|---|---|
| Dispatch model & atomicity | Drafted `Assignment` (`uk_assignments_active_order`), `Offer.pendingOrderId` (`uk_offers_pending_order`), conditional SQL updates (`claimOffer`, `reserveCapacity`, `releaseCapacity`, `assignRider`, `cancelPendingOffer`), `OrderReadyEvent` `AFTER_COMMIT` listener | Verified DB-level uniqueness works identically on PostgreSQL and H2 |
| Async queue & Lua guard | Drafted `DispatchQueue`, `RedisDispatchQueue` (Redis Streams `dispatch:ready` + consumer group), `InMemoryDispatchQueue`, `DispatchGuard`, `RedisDispatchGuard` (`SET NX PX` + Lua compare-and-delete), `DispatchWorker`, `OfferExpirySweeper` | Caught and fixed `maxCandidates=20` saturation bug and full-rider offer cancellation via the 100 riders / 300 orders test |
| Tracking timeline persistence | Persisted status/assignment snapshots inside the committing transaction (`BEFORE_COMMIT`) and kept SSE fan-out `AFTER_COMMIT`; rider GPS pings own transaction only when SSE subscribers exist | Diagnosed Hikari pool starvation/deadlock caused by `REQUIRES_NEW` timeline writes holding two connections per concurrent status update; 60/60 tests and 200 orders / 100 riders simulator pass |
| Payment webhook | Drafted `Payment`, `WebhookEvent` (unique `event_id`), `PaymentSignatureVerifier` (raw-body HMAC-SHA256, 300s replay window, constant-time compare), `PaymentWebhookService`, `PaymentWebhookController` | Verified Jackson 3 (`tools.jackson.databind`) compatibility and exact `X-Signature` contract |
| Tests | Drafted `DispatchFlowTest` (5), `DispatchRaceTest` (5, incl. 100/300 sim), `RedisDispatchGuardTest` (2), `PaymentWebhookTest` (5), `TrackingFlowTest` (3) | Ran `mvn test` — **53/53 passing** |
| Docs | Updated `README.md`, `ARCHITECTURE.md`, `.env.example`, and this log | Checked contract status, env vars, and test counts |

**Outcome:** Day 4 & Day 5 scope complete; 53/53 tests pass.

---

### 2026-12-22 — Day 6: AI support, eval hooks, simulator, final docs

| Task | AI contribution | Human review / verification |
|---|---|---|
| AI support | Drafted `DelayReason`, `SupportTools` (`get_order`, `get_tracking_events`, `get_delay_reasons`), `SupportService`, `SupportController` (`POST /api/support/ask`, `GET /api/support/orders/{orderId}/delay`) | Verified grounded deterministic tool-call answers never invent a status and enforce order ownership |
| Eval hooks | Drafted `EvalService`, `EvalController`, `EvalActorsRequest`, `EvalActorsResponse` (`POST /api/eval/actors`) | Verified `EVAL_ENABLED` gate (`404 EVAL_DISABLED`), exact JSON contract, seeded online riders, and usable JWTs |
| Simulator | Drafted `scripts/simulate.py` (stdlib Python 3, 200 orders + 100 moving riders, HMAC-signed webhooks, duplicate-assignment assertion) | Reviewed CLI flags and end-to-end flow |
| Tests | Drafted `SupportFlowTest` (3), `EvalActorsTest` (1), `EvalActorsEnabledTest` (1), plus wrapped `BUSYGROUP` queue-restart test | Ran `mvn test` - **60/60 passing** |
| Simulator load tuning | Diagnosed load failure (first default Hikari pool of 10, then `REQUIRES_NEW` tracking writes holding a second connection per concurrent status update); switched simulator HTTP client to persistent keep-alive connections with retry, and made Hikari pool/Tomcat threads configurable via env | Live 200 orders / 100 moving riders run: created=200, paid=200, ready=200, accepted=200, delivered=200, riders_active=100, errors=0, zero duplicate assignments |
| Redis queue restart bug | Diagnosed existing consumer group (`BUSYGROUP`) being wrapped in Spring Data's generic `Error in execution`; fixed cause-chain detection in `RedisDispatchQueue.ensureConsumerGroup` | Added unit test for wrapped `BUSYGROUP`; live restart smoke verified dispatch offer created |
| Docs | Updated `README.md`, `ARCHITECTURE.md`, `AI_USAGE.md`, `.env.example`, and added `render.yaml` | Checked complete contract table, env vars, and Render deploy instructions |

**Outcome:** All 6 days implemented; 60/60 tests pass; 200-order / 100-rider simulator passes with zero errors. Remaining manual step: deploy to Render with `EVAL_ENABLED=true` and `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`.

---

### 2026-12-23 - Day 1 improvements: dispatch retry + bonus rate limiting

| Task | AI contribution | Human review / verification |
|---|---|---|
| Waiting `READY` order fix | Added `OrderRepository.findReadyOrderIdsAwaitingDispatch`, `DispatchService.requeueWaitingReadyOrders` with a 3-second per-order throttle, and called it from `OfferExpirySweeper` so orders that became `READY` with no eligible rider are retried when capacity/availability returns | Added `DispatchFlowTest.waitingReadyOrderIsRequeuedAndOfferedOnceRiderCapacityFreesUp` (rider full -> order waits -> rider delivers -> order offered) |
| Bonus: rate limiting | Added `ratelimit` package: `RateLimitProperties`, `RateLimitDecision`, `RateLimiter`, `RedisRateLimiter` (atomic Lua `INCR` + `PEXPIRE` fixed window), `InMemoryRateLimiter`, `RateLimitFilter` (login per IP, orders per customer, location per rider, support per user; 429 `RATE_LIMITED` envelope + `Retry-After` + `X-RateLimit-*`; fail-open on Redis outage), CORS exposed headers, env config | Added `RateLimitFlowTest` (3 integration tests), `InMemoryRateLimiterTest` (window reset), `RedisRateLimiterTest` (allow/reject/fail-open) |
| Load verification | Ran rubric simulator against fresh PostgreSQL + Redis: `--orders 300 --riders 100 --rider-capacity 3` | 300 created/paid/READY/accepted/delivered in 64.8s, 100 riders active, 0 errors, 0 double assignments |
| Docs | Updated `README.md`, `ARCHITECTURE.md`, `.env.example`, and this log with rate-limit design, env vars, 300/100 simulator command/result, and new tests | Counts verified from Surefire XML reports |

**Outcome:** 68/68 tests pass; waiting-order retry and rate limiting verified; 300 orders / 100 riders simulator passes in 64.8s. Remaining: durable Render deployment, plus optional surge-aware assignment and batching.

---

### 2026-12-24 - Bonus: surge-aware dispatch + load verification

| Task | AI contribution | Human review / verification |
|---|---|---|
| Surge policy | Added `DispatchSurgePolicy` (`evaluate(now)` reads unassigned `READY` orders and online riders; triggers on `DISPATCH_SURGE_MIN_PENDING_ORDERS` + `DISPATCH_SURGE_DEMAND_SUPPLY_RATIO`; logs `ENABLED`/`DISABLED` transitions) and `OrderRepository.countReadyUnassigned` | Thresholds and ratio math reviewed; surge state exposed as an immutable `SurgeState` snapshot |
| Surge-aware dispatch | Wired `DispatchService` to expand search radius by `DISPATCH_SURGE_RADIUS_MULTIPLIER` and rank eligible riders by committed load `(activeOrders + pendingOffers) / capacity` (distance tie-break) while surge is active; normal distance-first ordering unchanged outside surge | Existing dispatch-flow tests still pass; new tests confirm radius expansion and load-balanced offers |
| Admin endpoint + config | Added `GET /api/dispatch/surge` (ADMIN only) and `DISPATCH_SURGE_*` settings in `application.yml`, `application-test.yml`, `.env.example` | Live tunnel OpenAPI lists 17 paths including `/api/dispatch/surge`; non-admin access remains forbidden by `@PreAuthorize` |
| Tests | Added `surgeExpandsSearchRadiusAndIsExposedThroughAdminEndpoint` and `surgeBalancesOffersAcrossAvailableRidersInsteadOfFillingClosestRiderFirst` to `DispatchFlowTest`, plus test backlog cleanup helpers | `mvn test`: **70/70 passing** (verified from Surefire XML: 16 suites, 0 failures, 0 errors) |
| Load verification | Ran `scripts/simulate.py --orders 300 --riders 100 --rider-capacity 3` against fresh PostgreSQL + Redis on the surge-enabled build | First attempt hit transient Redis timeouts under a host CPU spike and stalled at 299/300 (`PICKED_UP`); after fresh DB/Redis reset the rerun delivered **300/300** with 0 errors and `unique_orders_assigned = 300`. Wall time 197.5s under 90–100% host CPU (earlier idle-host runs: 64.8s–74.2s); the load drained completely despite transient Redis timeouts |
| Docs + live check | Updated `README.md`, `ARCHITECTURE.md`, `.env.example`, and this log; refreshed the temporary public tunnel URL | Live check via public URL: `/actuator/health` 200 `UP`, `/docs` 200, `/v3/api-docs` 17 paths |

**Outcome:** 70/70 tests pass; both bonus features (Redis rate limiting, surge-aware dispatch) implemented; 300 orders / 100 riders simulator delivers all 300 orders with zero double assignments. Remaining: durable Render deployment (needs user account/login) and optional batching.

---

### 2026-12-24 (later) - Bonus: same-restaurant batching + full verification

| Task | AI contribution | Human review / verification |
|---|---|---|
| Batching config | Added `AppProperties.Batching` (`enabled`, `maxOrders`, `maxDropoffKm`) with `app.batching` config in `application.yml` / `application-test.yml` and `DISPATCH_BATCHING_*` env vars in `.env.example` | Defaults: enabled, max 2 committed orders per batch, dropoff radius 3 km; validation falls back safely |
| Batching dispatch | Added `OrderRepository.findActiveAssignedByRiderIds`; in `DispatchService.createOfferTx` added `activeOrdersByRider`, `selectBatchPartner`, and `isBatchCompatible`. Before regular selection, an eligible online rider already carrying an accepted order (`READY`/`PICKED_UP`) from the same restaurant with a dropoff within `maxDropoffKm` gets the new order as a batch partner, provided committed load `activeOrders + pendingOffers` is below both capacity and `maxOrders`. Under surge, compatible riders are ranked by load then distance; outside surge nearest compatible wins. Per-order offers, atomic accept, SSE, ETA, and unique assignment constraints are unchanged | Existing dispatch flow / race tests still pass; batch preference, restaurant/dropoff guards, and two-order cap verified by new tests |
| Tests | Added `DispatchFlowTest.batchingPairsSecondOrderFromSameRestaurantWithLoadedRider`, `batchingSkipsDifferentRestaurantAndFarDropoff`, and `batchingStopsAfterTwoOrdersPerRider` | `mvn test`: **73/73 passing** (16 suites, 0 failures, 0 errors, 0 skipped from Surefire XML) |
| Simulator verification | Ran `scripts/simulate.py --orders 300 --riders 100 --restaurants 5 --customers 20 --rider-capacity 3` against fresh PostgreSQL + Redis on the final jar | Latest clean run: **101.7s**, created=300, paid=300, ready=300, accepted=300, delivered=300, riders_active=100, errors=0, `unique_orders_assigned=300`, 0 leftover active assignments. DB check: 90 riders used, 77 same-restaurant rider pairs; app logs show surge `ENABLED` (readyUnassigned=51, onlineRiders=100, ratio=0.51, radius 10 km) then `DISABLED` (ratio 0.45). First attempt failed during a 93–97% host CPU spike with Docker DNS `gaierror`s and DB/Redis timeouts (295/300 created); after fresh reset with `--add-host=host.docker.internal:host-gateway`, rerun passed 300/300 |
| Smoke verification | Ran the 27-check live smoke script against a fresh DB/Redis after simulator cleanup | First post-simulator smoke scored 18/20 because 100 simulator riders were still online, so the smoke order's offer went to one of them (created in 0.07s) instead of the script's two eval riders. Fresh DB/Redis reset + app restart gave **27/27 passed** |
| Docs + live check | Updated `README.md`, `ARCHITECTURE.md`, `.env.example`, and this log with batching design, env vars, test/simulator/smoke results | Public tunnel verified after final restart: `/actuator/health` 200 UP, `/docs` 200, 17 OpenAPI paths including `/api/dispatch/surge` |

**Outcome:** 73/73 tests pass; all three optional bonuses (Redis rate limiting, surge-aware dispatch, same-restaurant two-order batching) implemented; 300 orders / 100 riders simulator delivers all 300 in 101.7s with zero double assignments; 27/27 smoke checks pass. Remaining external blocker: durable Render deployment needs the user's Render account login/credentials (temporary Quick Tunnel is live until then).
