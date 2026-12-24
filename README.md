# 🍅 Tomato Dispatch

Backend for a food-delivery marketplace that handles **50,000 orders per day in one city**: an order API, an asynchronous dispatch worker, high-frequency rider location ingestion, live customer tracking with ETA, signed payment webhooks, and grounded AI support.

Built with **Java 21 + Spring Boot 4**, PostgreSQL, and Redis. One deployable, modular monolith.

> **Status:** All 6 days + all optional bonus features implemented - **73/73 automated tests passing** (including the 100 riders / 300 orders concurrency test, Redis rate limiting, surge-aware dispatch, same-restaurant order batching, live SSE tracking, HMAC payment webhooks, grounded AI support, and eval actors hook). `scripts/simulate.py` runs the 200 orders / 100 moving riders simulation and the 300 orders / 100 riders rubric check.
> This repository is a deployable Docker image; see [Deployment and uptime](#deployment-and-uptime) for the live URL and environment settings.
> **Live demo:** https://tomato-dispatch-n39l.onrender.com — Swagger at `/docs`, health at `/actuator/health`. See [Deployment and uptime](#deployment-and-uptime) for free-tier keep-alive and renewal steps.

---

## Table of contents

- [What is implemented](#what-is-implemented)
- [Architecture](#architecture)
- [Tech stack](#tech-stack)
- [Quick start (Docker)](#quick-start-docker)
- [Run locally without Docker](#run-locally-without-docker)
- [Environment variables](#environment-variables)
- [Test logins](#test-logins)
- [API documentation](#api-documentation)
- [Auth flow](#auth-flow)
- [Orders API](#orders-api)
- [Riders API](#riders-api)
- [Dispatch API](#dispatch-api)
- [Live Tracking (SSE)](#live-tracking-sse)
- [Payments Webhook](#payments-webhook)
- [AI Support](#ai-support)
- [Eval Hooks & Simulator](#eval-hooks--simulator)
- [Error format](#error-format)
- [Required contract status](#required-contract-status)
- [Tests](#tests)
- [Project structure](#project-structure)
- [Secrets](#secrets)
- [Deployment and uptime](#deployment-and-uptime)
- [AI usage log](#ai-usage-log)
- [Roadmap](#roadmap)

---

## What is implemented

**Day 1 — foundation (done):**

- Project skeleton with clear modules (`auth`, `security`, `common`, `config`, `domain`, `repository`, `web`).
- JWT authentication with four roles: `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`.
- Registration, login, and `GET /api/auth/me`.
- Bean validation on every request body.
- **One consistent error envelope** for 400/401/403/404/405/409/415/500, including errors raised inside security filters.
- OpenAPI / Swagger UI at **`/docs`**, raw spec at `/v3/api-docs`.
- PostgreSQL + Redis wiring, Dockerfile, `docker-compose.yml`, `.env.example`.
- Actuator health endpoint (`/actuator/health`) with Postgres + Redis checks.

**Day 2 — orders, state machine, idempotency (done):**

- `POST /api/orders` with a required **`Idempotency-Key`** header; unique per customer.
  - Same key + same payload → returns the same order (`Idempotent-Replayed: true`), never a duplicate.
  - Same key + different payload → `409 IDEMPOTENCY_KEY_REUSED`.
  - Server calculates `total` from `items` and starts orders as `PLACED` / `PENDING` payment.
- `GET /api/orders/{id}` with role/ownership checks.
- `POST /api/orders/{id}/status` enforcing the state machine with row-level locking.
- Cancellation allowed only from `PLACED` or `ACCEPTED`.
- Acceptance is gated on successful payment (`409 PAYMENT_REQUIRED` until paid).
- Append-only `order_status_events` audit trail.

**Day 3 — riders, location store, offline detection, offers (done):**

- `POST /api/riders/{id}/location` writes pings directly to Redis (`GEOADD riders:geo`, `HSET rider:last_seen`, `ZADD riders:online`) with **no PostgreSQL writes** on the hot path.
- Silent-rider detection: riders silent for 60 seconds (`RIDER_OFFLINE_THRESHOLD`) are excluded from nearest-rider queries immediately and evicted by a background sweeper (`RiderOfflineSweeper`) using `ZRANGEBYSCORE` + an atomic Lua script.
- `GET /api/riders/{id}/offers` returns pending, non-expired offers in the exact contract format `{"offers": [{"offer_id", "order_id"}]}`.
- `GET /api/riders/{id}` returns capacity, active order count, online status, and last known location.
- `GET /api/riders/nearby` (admin-only) queries nearest online (and optionally available) riders via Redis `GEOSEARCH`.
- Automatic `RiderProfile` creation when a `RIDER` registers or is seeded.

**Day 4 — dispatch worker, concurrency, atomic accept (done):**

- Async dispatch via queue (`RedisDispatchQueue` on Redis Streams `dispatch:ready` with consumer group `dispatch-workers`, `InMemoryDispatchQueue` in tests). `OrderService` publishes `OrderReadyEvent` consumed strictly `AFTER_COMMIT` — dispatch never runs inside the HTTP request.
- `DispatchWorker` background threads run `GEOSEARCH` (expanding candidate search if the closest batch is saturated), skip offline/full riders, balance across `activeOrders + pendingOffers < capacity`, and create a `PENDING` offer with a 30s TTL (`uk_offers_pending_order` prevents duplicate pending offers per order).
- `POST /api/riders/{id}/offers/{offerId}/accept` combines a Redis Lua order lock (`SET NX PX` + atomic compare-and-delete unlock) with conditional SQL updates (`claimOffer` checks `expires_at > now()`, `reserveCapacity` checks `active_orders < capacity`, `assignRider` checks `status = READY AND rider_id IS NULL`) and a DB unique constraint (`uk_assignments_active_order`) on `assignments.active_order_id`.
- Late accept returns `409 OFFER_EXPIRED`; full rider returns `409 RIDER_AT_CAPACITY` (and cancels the pending offer immediately so the order re-dispatches); `DELIVERED`/`CANCELLED` releases the active assignment and rider capacity.
- `OfferExpirySweeper` expires overdue offers and re-enqueues unassigned `READY` orders so the next nearest rider gets offered. It also periodically retries `READY` orders that have no rider and no pending offer (for example when all riders were full or offline at `READY` time), so a waiting order is dispatched as soon as rider capacity or availability returns.

**Day 5 — live tracking (SSE), ETA, signed payments webhook (done):**

- `GET /api/orders/{id}/track` streams `text/event-stream` events (`snapshot`, `assigned`, `status`, `location`, plus `: heartbeat` comments every 15s) to the customer, restaurant, assigned rider, or admin.
- `EtaCalculator` computes `eta_seconds` and `distance_km` from haversine distance / average urban speed + handover buffer, recomputed on every rider GPS ping (`null` once `DELIVERED`/`CANCELLED`).
- `TrackingEvent` rows persist a timeline snapshot in the same committing transaction as each status/assignment change (SSE fan-out still runs strictly `AFTER_COMMIT`; rider location pings outside a transaction use a committed write), feeding Day 6 AI support tools.
- `POST /api/payments/webhook` verifies `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` over the **raw body bytes** with a 300s replay window and constant-time comparison (`MessageDigest.isEqual`), de-duplicates `event_id` via unique `webhook_events`, checks exact order total match, and unlocks `PLACED -> ACCEPTED` on `payment.succeeded`.

**Day 6 — grounded AI support, eval hooks, simulator, deploy prep (done):**

- `POST /api/support/ask` answers `"where is my order?"` and `"why is it late?"` strictly from real DB/Redis state via tool calls (`get_order`, `get_tracking_events`, `get_delay_reasons`), returning exact `status`, `eta_seconds`, `delay_reason`, and executed `tool_calls`. Never invents a status (`found: false`, `delay_reason: NOT_FOUND` when missing).
- `GET /api/support/orders/{orderId}/delay` returns structured delay classification for ops (`NONE`, `PAYMENT_PENDING`, `PAYMENT_FAILED`, `PREP_DELAY`, `NO_RIDER_AVAILABLE`, `RIDER_DELAY`, `CANCELLED`).
- `POST /api/eval/actors` (flag-gated by `EVAL_ENABLED=true`, returns `404 EVAL_DISABLED` otherwise) implements the exact test hook contract, creates `RiderProfile`s with the requested `rider_capacity`, seeds riders online near `near.{lat,lng}`, and returns usable JWTs.
- `scripts/simulate.py` (stdlib Python 3) simulates **200 orders + 100 moving riders** end-to-end (eval actors → orders → HMAC webhooks → accept → pickup → deliver) and asserts zero double assignments.

**Bonus - Redis rate limiting (done):**

- `RateLimitFilter` applies fixed-window limits on `POST /api/auth/login` (20/min per client IP), `POST /api/orders` (600/min per customer), `POST /api/riders/{id}/location` (30/sec per rider), and `POST /api/support/ask` (30/min per user).
- Counters are incremented and expired atomically by a Redis Lua script (`rl:<rule>:<subject>:<windowStart>`), so the limits hold across multiple app instances. All limits are env-configurable; if Redis is unavailable the limiter fails open and logs a warning so rate limiting cannot take down order ingestion.
- Rejections return `429 Too Many Requests` with the standard error envelope (`code: RATE_LIMITED`), `Retry-After`, and `X-RateLimit-Limit/Remaining/Reset` headers.

**Bonus - surge-aware dispatch (done):**

- `DispatchSurgePolicy` samples live demand and supply before each dispatch decision: demand = unassigned `READY` orders, supply = online riders (silent riders excluded immediately). Surge activates when the backlog is at least `DISPATCH_SURGE_MIN_PENDING_ORDERS` and demand/supply is at least `DISPATCH_SURGE_DEMAND_SUPPLY_RATIO`.
- In surge mode the nearest-rider search radius is multiplied by `DISPATCH_SURGE_RADIUS_MULTIPLIER` (5 km → 10 km by default), and eligible riders within radius are ranked by **committed load** `(activeOrders + pendingOffers) / capacity`, breaking ties by distance. That spreads offers across spare riders instead of filling the single closest rider first.
- Outside surge the original distance-first order is unchanged. State transitions (`ENABLED` / `DISABLED`) are logged, and admins can inspect the live snapshot at `GET /api/dispatch/surge`.

**Bonus - same-restaurant order batching (done):**

- When an order becomes `READY`, dispatch first checks whether an eligible online rider is already carrying an accepted order (`READY` / `PICKED_UP`) from the **same restaurant** whose dropoff is within `DISPATCH_BATCH_MAX_DROPOFF_KM` (default 3 km). If so, that rider is offered the new order as a second batch stop before any distance-only selection.
- Batching is capped at `DISPATCH_BATCH_MAX_ORDERS` (default 2) committed orders per rider (`activeOrders + pendingOffers`) and still requires open rider capacity; a rider with two committed orders is skipped and normal nearest-rider selection resumes. During surge, compatible batch riders are ranked by load then distance.
- Disable with `DISPATCH_BATCHING_ENABLED=false`. Every offer and assignment stays per-order, so SSE tracking, ETA, atomic accept, and the unique assignment constraint keep working unchanged for each order in the batch.

---

## Architecture

The full design — diagram, data model, concurrency strategy, and trade-offs — is in **[ARCHITECTURE.md](ARCHITECTURE.md)**.

```text
Client / Swagger / automated tests
        │  HTTPS + JWT
        ▼
┌─────────────────────────────────────────────┐
│              Spring Boot app                │
│  Auth │ Orders │ Riders │ Tracking │ Payments│
│              │ Dispatch worker              │
└───────┬───────────────────────┬─────────────┘
        │                       │
   PostgreSQL               Redis
 (orders, users,        (GEO locations, queue,
  offers, payments)      locks, last-seen)
```

**Key decisions (details in ARCHITECTURE.md):**

- Dispatch never runs inside the HTTP request; orders are enqueued and a worker offers them to riders.
- Double assignment is prevented by a **unique active assignment per order** plus an **atomic offer claim** (`UPDATE ... WHERE status = 'PENDING' AND expires_at > now()`).
- Rider capacity is enforced with an atomic conditional counter update.
- Rider pings are **Redis `GEOADD`** writes; Postgres is not touched on the hot path.
- Tracking uses **SSE** (simpler than WebSocket for one-way updates, works through proxies).

---

## Tech stack

| Layer | Choice |
|---|---|
| Language | Java 21 |
| Framework | Spring Boot 4.2.1, Spring Security 7 |
| Persistence | Spring Data JPA / Hibernate 7, PostgreSQL 16 |
| Location store / queue | Redis 7 |
| API docs | springdoc-openapi 3.2.1 (Swagger UI) |
| Auth | JWT (HS256, jjwt 0.13.0), BCrypt |
| Build / deploy | Maven, Docker, Render |
| Tests | JUnit 5, MockMvc, H2 (PostgreSQL mode) |

---

## Quick start (Docker)

```bash
cp .env.example .env      # optional for local use; defaults work
docker compose up --build
```

- API + Swagger UI: **http://localhost:8080/docs**
- Health: **http://localhost:8080/actuator/health**
- PostgreSQL: `localhost:5433` (`tomato` / `tomato`)
- Redis: `localhost:6379`

The compose file seeds demo accounts because `DEMO_SEED=true` by default.

---

## Run locally without Docker

Start only the infrastructure:

```bash
docker compose up -d db redis
```

Then run the app (PowerShell):

```powershell
$env:DB_URL="jdbc:postgresql://localhost:5433/tomato"
$env:DB_USERNAME="tomato"
$env:DB_PASSWORD="tomato"
$env:REDIS_HOST="localhost"
$env:REDIS_PORT="6379"
$env:DEMO_SEED="true"
mvn spring-boot:run
```

or with Bash:

```bash
DB_URL=jdbc:postgresql://localhost:5433/tomato \
DB_USERNAME=tomato DB_PASSWORD=tomato \
REDIS_HOST=localhost REDIS_PORT=6379 DEMO_SEED=true \
mvn spring-boot:run
```

---

## Environment variables

All supported variables are documented in **[.env.example](.env.example)**. The most important ones:

| Variable | Purpose | Default |
|---|---|---|
| `PORT` | HTTP port | `8080` |
| `DB_URL` | JDBC URL | `jdbc:postgresql://localhost:5432/tomato` |
| `DB_USERNAME` / `DB_PASSWORD` | DB credentials | `tomato` / `tomato` |
| `DB_POOL_MAX_SIZE` / `DB_POOL_MIN_IDLE` | Hikari connection pool size | `20` / `5` |
| `DB_POOL_CONNECTION_TIMEOUT_MS` | Hikari wait timeout | `10000` |
| `JPA_DDL_AUTO` | Hibernate schema mode | `update` |
| `REDIS_HOST` / `REDIS_PORT` | Redis connection | `localhost` / `6379` |
| `REDIS_PASSWORD` | Redis auth (managed Redis) | _empty_ |
| `REDIS_SSL_ENABLED` | Enable TLS for managed Redis | `false` |
| `TOMCAT_MAX_THREADS` / `TOMCAT_ACCEPT_COUNT` | HTTP worker and accept queue sizing | `200` / `200` |
| `JWT_SECRET` | HS256 signing key, **32+ bytes** | dev-only value |
| `JWT_TTL` | Token lifetime (ISO-8601) | `PT24H` |
| `DEMO_SEED` | Create demo accounts | `false` |
| `DEMO_PASSWORD` | Password for demo accounts | `Password123!` |
| `ADMIN_EMAIL` / `ADMIN_PASSWORD` | Bootstrap admin | _empty_ |
| `REQUIRE_PAYMENT_BEFORE_ACCEPT` | Block `PLACED -> ACCEPTED` until paid | `true` |
| `RIDER_OFFLINE_THRESHOLD` | Silence window before a rider goes offline | `PT60S` |
| `RIDER_CAPACITY` | Default max concurrent orders per rider | `3` |
| `RIDER_SWEEP_INTERVAL` | Background offline-sweep delay | `PT10S` |
| `RIDER_LOCATION_STORE` | `redis` (prod/local) or `memory` (tests) | `redis` |
| `RIDER_SWEEP_ENABLED` | Enable scheduled offline sweeper | `true` |
| `DISPATCH_OFFER_TTL` | Offer acceptance timeout | `PT30S` |
| `DISPATCH_RADIUS_KM` | Nearest-rider search radius | `5.0` |
| `DISPATCH_SURGE_RADIUS_MULTIPLIER` | Radius multiplier while surge is active | `2.0` |
| `DISPATCH_SURGE_DEMAND_SUPPLY_RATIO` | Minimum unassigned `READY` orders per online rider to trigger surge | `0.5` |
| `DISPATCH_SURGE_MIN_PENDING_ORDERS` | Minimum unassigned `READY` backlog to trigger surge | `3` |
| `DISPATCH_BATCHING_ENABLED` | Enable same-restaurant two-order batching preference | `true` |
| `DISPATCH_BATCH_MAX_ORDERS` | Maximum committed orders (`active + pending`) in a batch | `2` |
| `DISPATCH_BATCH_MAX_DROPOFF_KM` | Maximum distance between batched dropoffs | `3.0` |
| `DISPATCH_QUEUE_TYPE` | `redis` (Streams) or `memory` (tests) | `redis` |
| `DISPATCH_WORKER_ENABLED` | Start async dispatch & expiry workers | `true` |
| `TRACKING_AVERAGE_SPEED_KMH` | Urban speed used for ETA | `25.0` |
| `TRACKING_HANDOVER_BUFFER_SECONDS` | Handover buffer added to ETA | `120` |
| `PAYMENT_WEBHOOK_SECRET` | HMAC secret (**set to `whsec_aiopen_r2_test` on eval deploy**) | dev-only placeholder |
| `PAYMENT_WEBHOOK_REPLAY_WINDOW` | Max allowed `|now - t|` on webhooks | `PT300S` |
| `EVAL_ENABLED` | Enable evaluation hooks | `false` |
| `CORS_ALLOWED_ORIGINS` | Comma-separated origins or `*` | `*` |
| `RATE_LIMIT_ENABLED` | Enable bonus rate limiting filter | `true` |
| `RATE_LIMIT_STORE` | `redis` (shared) or `memory` (tests) | `redis` |
| `RATE_LIMIT_LOGIN_PER_MINUTE` | Login attempts per client IP per minute | `20` |
| `RATE_LIMIT_ORDERS_PER_MINUTE` | Order create requests per customer per minute | `600` |
| `RATE_LIMIT_LOCATION_PER_SECOND` | Location pings per rider per second | `30` |
| `RATE_LIMIT_SUPPORT_PER_MINUTE` | Support questions per user per minute | `30` |

---

## Test logins

With `DEMO_SEED=true` (the Docker default), these accounts are created automatically:

| Role | Email | Password |
|---|---|---|
| Customer | `customer@tomato.test` | `Password123!` |
| Restaurant | `restaurant@tomato.test` | `Password123!` |
| Rider | `rider@tomato.test` | `Password123!` |
| Admin | `admin@tomato.test` | `Password123!` |

You can also bootstrap an admin with `ADMIN_EMAIL` and `ADMIN_PASSWORD`. Change all of these before any public deployment.

---

## API documentation

- **Swagger UI:** `/docs`
- **OpenAPI JSON:** `/v3/api-docs`
- **Health:** `/actuator/health`

Opening the deployment root (`/`) redirects to `/docs`.

Use the **Authorize** button in Swagger UI with `Bearer <token>` from the login response.

---

## Auth flow

### Register

```bash
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{
    "email": "new.customer@example.com",
    "password": "Password123!",
    "fullName": "New Customer",
    "phone": "9876543210",
    "role": "CUSTOMER"
  }'
```

`201 Created`:

```json
{
  "accessToken": "eyJhbGciOiJIUzI1NiJ9...",
  "tokenType": "Bearer",
  "expiresInSeconds": 86400,
  "user": {
    "id": "0f8fad5b-d9cb-469f-a165-70867728950e",
    "email": "new.customer@example.com",
    "fullName": "New Customer",
    "role": "CUSTOMER",
    "createdAt": "2026-12-21T18:00:00Z"
  }
}
```

### Login

```bash
curl -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"customer@tomato.test","password":"Password123!"}'
```

### Current user

```bash
curl http://localhost:8080/api/auth/me \
  -H "Authorization: Bearer <accessToken>"
```

Allowed self-registration roles: `CUSTOMER`, `RESTAURANT`, `RIDER`. `ADMIN` accounts cannot be self-registered.

---

## Orders API

All order endpoints require `Authorization: Bearer <token>`.

### Create an order

Requires a `CUSTOMER` token and an `Idempotency-Key` header.

```bash
curl -X POST http://localhost:8080/api/orders \
  -H "Authorization: Bearer <customerToken>" \
  -H "Idempotency-Key: order-7f3c1a2b" \
  -H "Content-Type: application/json" \
  -d '{
    "restaurantId": "<restaurant-user-id>",
    "items": [
      {"name": "Margherita Pizza", "quantity": 2, "unitPrice": 249.50},
      {"name": "Garlic Bread", "quantity": 1, "unitPrice": 99.00}
    ],
    "deliveryAddress": "221B Baker Street",
    "dropoffLat": 12.9716,
    "dropoffLng": 77.5946,
    "notes": "Ring the bell"
  }'
```

`201 Created` (`Idempotent-Replayed: false`):

```json
{
  "id": "b1f4c9d2-6a7e-4a1e-9f0c-2d8f6c1b7a10",
  "customerId": "...",
  "restaurantId": "...",
  "riderId": null,
  "status": "PLACED",
  "paymentStatus": "PENDING",
  "total": 598.00,
  "items": [
    {"name": "Margherita Pizza", "quantity": 2, "unitPrice": 249.50, "lineTotal": 499.00},
    {"name": "Garlic Bread", "quantity": 1, "unitPrice": 99.00, "lineTotal": 99.00}
  ],
  "deliveryAddress": "221B Baker Street",
  "dropoffLat": 12.9716,
  "dropoffLng": 77.5946,
  "createdAt": "2026-12-22T10:00:00Z"
}
```

**Idempotency rules:**

| Situation | Result |
|---|---|
| First request with a key | `201`, order created, `Idempotent-Replayed: false` |
| Same key + same payload | `201`, same order returned, `Idempotent-Replayed: true`, no new row |
| Same key + different payload | `409 IDEMPOTENCY_KEY_REUSED` |
| Missing `Idempotency-Key` header | `400 MISSING_HEADER` |
| Blank key | `400 INVALID_IDEMPOTENCY_KEY` |

Keys are scoped per customer, so two customers can use the same key independently.

### Get an order

```bash
curl http://localhost:8080/api/orders/<orderId> \
  -H "Authorization: Bearer <token>"
```

Visible to the order's customer, its restaurant, the assigned rider, and admins. Everyone else gets `403 FORBIDDEN`; unknown IDs return `404 ORDER_NOT_FOUND`.

### Update order status

```bash
curl -X POST http://localhost:8080/api/orders/<orderId>/status \
  -H "Authorization: Bearer <restaurantToken>" \
  -H "Content-Type: application/json" \
  -d '{"status":"ACCEPTED"}'
```

**State machine:**

```text
PLACED ──▶ ACCEPTED ──▶ READY ──▶ PICKED_UP ──▶ DELIVERED
   │           │
   └───────────┴──▶ CANCELLED
```

| Transition | Who can do it | Rules |
|---|---|---|
| `PLACED -> ACCEPTED` | Owning restaurant or admin | Requires `paymentStatus = SUCCEEDED`, otherwise `409 PAYMENT_REQUIRED` |
| `ACCEPTED -> READY` | Owning restaurant or admin | — |
| `READY -> PICKED_UP` | Rider (assigned rider once dispatch assigns one) or admin | If no rider was assigned yet, the rider performing pickup becomes the assigned rider |
| `PICKED_UP -> DELIVERED` | Assigned rider or admin | — |
| `PLACED/ACCEPTED -> CANCELLED` | Owning customer, owning restaurant, or admin | Not allowed from `READY` onward |
| Any other change | — | `409 INVALID_TRANSITION` |
| Repeating the current status | Any user who can view the order | No-op, returns `200` |

Transitions are serialized with a `SELECT ... FOR UPDATE` row lock so concurrent requests cannot both apply conflicting changes.

> **Payment gate:** until the payment webhook (Day 5) marks an order paid, `ACCEPTED` returns `409 PAYMENT_REQUIRED`. For local manual testing you can set `REQUIRE_PAYMENT_BEFORE_ACCEPT=false` (not recommended for production). The Day 2 automated tests call the internal `markPaymentSucceeded` service method to simulate a verified payment.

---

## Riders API

All rider endpoints require `Authorization: Bearer <token>`.

### Ingest location ping

Allowed for the rider themselves (`actor.id == id`) or an admin. Performs no PostgreSQL writes.

```bash
curl -X POST http://localhost:8080/api/riders/<riderId>/location \
  -H "Authorization: Bearer <riderToken>" \
  -H "Content-Type: application/json" \
  -d '{"lat": 12.9716, "lng": 77.5946}'
```

### List active offers

Allowed for the rider themselves or an admin. Returns only `PENDING`, non-expired offers:

```json
{
  "offers": [
    { "offer_id": "...", "order_id": "..." }
  ]
}
```

### Rider status & nearby query

- `GET /api/riders/{id}` (rider themselves or admin): capacity, `activeOrders`, `online`, `lat`, `lng`, `lastSeenAt`.
- `GET /api/riders/nearby?lat=12.9716&lng=77.5946&radiusKm=5&limit=10&onlyAvailable=false` (`ADMIN` only): nearest online riders via Redis `GEOSEARCH`, filtering out riders silent for 60s+.

---

## Dispatch API

When an order transitions to `READY`, an `OrderReadyEvent` is published and enqueued strictly `AFTER_COMMIT` onto Redis Streams (`dispatch:ready`). Background worker threads select a rider and create a 30-second offer: first a compatible same-restaurant batch partner (up to two committed orders per rider), then surge load-balanced candidates, otherwise the nearest available rider.

### Accept an offer

```bash
curl -X POST http://localhost:8080/api/riders/<riderId>/offers/<offerId>/accept \
  -H "Authorization: Bearer <riderToken>"
```

- `200 OK`: `{"offerId": "...", "orderId": "...", "riderId": "...", "status": "ACCEPTED", "acceptedAt": "..."}`
- `409 OFFER_EXPIRED`: accepted after the 30s TTL
- `409 ORDER_ALREADY_ASSIGNED`: another rider won the order
- `409 RIDER_AT_CAPACITY`: rider already holds `capacity` active orders (offer is cancelled immediately so the order re-dispatches)

### Surge state (admin)

```bash
curl http://localhost:8080/api/dispatch/surge \
  -H "Authorization: Bearer <adminToken>"
```

Returns `{"surge": false, "readyUnassignedOrders": 2, "onlineRiders": 100, "demandSupplyRatio": 0.02, "baseRadiusKm": 5.0, "effectiveRadiusKm": 5.0}`. When `surge` is `true`, `effectiveRadiusKm` is expanded and offers are load-balanced across available riders.

---

## Live Tracking (SSE)

```bash
curl -N http://localhost:8080/api/orders/<orderId>/track \
  -H "Authorization: Bearer <customerToken>"
```

Events (`text/event-stream`):

- `snapshot` — sent immediately on subscribe (`order_id`, `status`, `rider_id`, `rider_location`, `distance_km`, `eta_seconds`, `timestamp`)
- `assigned` — sent when a rider accepts the order
- `status` — sent on every status change (`DELIVERED` / `CANCELLED` omits `eta_seconds` and closes the stream)
- `location` — sent on every rider GPS ping with updated `distance_km` and `eta_seconds`
- `: heartbeat` comment every 15s keeps connections open through proxies

Note: standard browser `EventSource` cannot attach an `Authorization` header; use `fetch()` streaming or `curl -N -H "Authorization: Bearer <token>"`.

---

## Payments Webhook

```text
POST /api/payments/webhook
X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
Content-Type: application/json

{"id":"evt_123","type":"payment.succeeded","data":{"order_id":"<uuid>","amount":598.00}}
```

- Forged/tampered signatures and timestamps outside `PAYMENT_WEBHOOK_REPLAY_WINDOW` (300s) return `401`.
- Duplicate `id` values return `200 {"status":"duplicate",...}` without re-applying.
- Mismatched amounts return `400 AMOUNT_MISMATCH`.
- Set `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test` on the evaluation deployment.

---

## AI Support

Grounded Q&A backed by real read-only tool calls (`get_order`, `get_tracking_events`, `get_delay_reasons`):

```bash
curl -X POST http://localhost:8080/api/support/ask \
  -H "Authorization: Bearer <customerToken>" \
  -H "Content-Type: application/json" \
  -d '{"question": "why is it late?", "order_id": "<orderId>"}'
```

Returns `answer`, `found`, exact `status` (omitted when not found — never invented), `delay_reason`, `eta_seconds`, `tool_calls`, and `mode`. If `order_id` is omitted for a `CUSTOMER`, the assistant looks up their latest order.

Ops delay classification endpoint: `GET /api/support/orders/{orderId}/delay`.

---

## Eval Hooks & Simulator

### Eval actors hook

Enabled only when `EVAL_ENABLED=true` (returns `404 EVAL_DISABLED` otherwise):

```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders": 100, "restaurants": 5, "customers": 20, "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2}'
```

Returns: `{"riders": [{"id", "token", "capacity"}], "restaurants": [{"id", "token"}], "customers": [{"id", "token"}]}`.

### Load simulator (G2)

```bash
python3 scripts/simulate.py \
  --base-url http://localhost:8080 \
  --orders 200 \
  --riders 100 \
  --webhook-secret whsec_aiopen_r2_test
```

Uses only the Python 3 standard library. Uses persistent keep-alive connections per worker thread with retries. Verified locally: 200 orders created, paid, READY, accepted, and delivered by 100 moving riders in ~69s with 0 errors and 0 double assignments.

Rubric load check (**300 orders / 100 riders within 2 minutes**):

```bash
python3 scripts/simulate.py \
  --base-url http://localhost:8080 \
  --orders 300 \
  --riders 100 \
  --restaurants 5 \
  --customers 20 \
  --rider-capacity 3 \
  --webhook-secret whsec_aiopen_r2_test
```

Verified on a fresh PostgreSQL + Redis database: **300/300 orders** created, paid, READY, accepted, and delivered by 100 moving riders, `riders_active = 100`, `errors = 0`, `unique_orders_assigned = 300` (zero double assignments). Latest run on the batching + surge build (24 Dec) finished in **101.7s** with 90 riders used, 77 same-restaurant rider pairs, and surge `ENABLED`/`DISABLED` transitions logged in the app. Wall time on this development machine ranged from **~65s** on an idle host to **~102–198s** during Windows CPU spikes at 90–100% that also produced transient Redis command timeouts — the load still drained fully (300 delivered) thanks to fail-open rate limiting, worker retries, and the waiting-order sweep. A run hit by container DNS `gaierror`s during a CPU spike was reset and rerun cleanly (`--add-host=host.docker.internal:host-gateway`).

---

## Error format

Every error uses the same JSON envelope:

```json
{
  "timestamp": "2026-12-21T18:00:00Z",
  "status": 400,
  "code": "VALIDATION_FAILED",
  "message": "Request validation failed.",
  "path": "/api/auth/register",
  "errors": [
    { "field": "email", "message": "must be a valid email address" }
  ]
}
```

| HTTP | Code examples |
|---|---|
| 400 | `VALIDATION_FAILED`, `MALFORMED_JSON`, `MISSING_HEADER`, `INVALID_PARAMETER`, `ROLE_NOT_ALLOWED`, `INVALID_IDEMPOTENCY_KEY`, `INVALID_RESTAURANT`, `INVALID_COORDINATES`, `AMOUNT_MISMATCH` |
| 401 | `UNAUTHORIZED`, `INVALID_CREDENTIALS` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND`, `ORDER_NOT_FOUND` |
| 405 | `METHOD_NOT_ALLOWED` |
| 409 | `EMAIL_ALREADY_EXISTS`, `CONFLICT`, `INVALID_TRANSITION`, `PAYMENT_REQUIRED`, `IDEMPOTENCY_KEY_REUSED` |
| 415 | `UNSUPPORTED_MEDIA_TYPE` |
| 429 | `RATE_LIMITED` (also returns `Retry-After` and `X-RateLimit-*` headers) |
| 500 | `INTERNAL_ERROR` |

The security entry point and access-denied handler use the same envelope, so clients never have to parse HTML error pages.

---

## Required contract status

| Required endpoint | Status |
|---|---|
| `POST /api/orders` (with `Idempotency-Key`) | ✅ Day 2 |
| `POST /api/orders/:id/status` | ✅ Day 2 |
| `POST /api/riders/:id/location` | ✅ Day 3 |
| `POST /api/riders/:id/offers/:offerId/accept` | ✅ Day 4 |
| `GET /api/orders/:id` | ✅ Day 2 |
| `GET /api/orders/:id/track` (SSE) | ✅ Day 5 |
| `GET /docs` | ✅ Day 1 |
| `POST /api/eval/actors` (flag-gated) | ✅ Day 6 |
| `GET /api/riders/:id/offers` | ✅ Day 3 |
| `POST /api/payments/webhook` (HMAC) | ✅ Day 5 |
| `POST /api/support/ask` | ✅ Day 6 |

All required endpoints and automated test hooks are implemented.

---

## Tests

```bash
mvn test
```

- **73 tests**, all passing (10 auth + 12 orders + 8 rider integration + 3 Redis store unit + 11 dispatch flow + 5 dispatch race + 2 Redis guard unit + 2 Redis queue recovery unit + 5 payment webhook + 3 SSE tracking + 3 AI support + 2 eval hook + 3 rate limit filter integration + 1 in-memory limiter unit + 3 Redis limiter unit).
- Uses H2 in PostgreSQL mode, `InMemoryLocationStore`, `InMemoryDispatchQueue`, and `InMemoryRateLimiter`; PostgreSQL and Redis are **not** required for tests.
- Dispatch & concurrency coverage: after-commit enqueue, nearest available selection, late accept `409 OFFER_EXPIRED` + re-queue to next rider, capacity release on delivery, waiting `READY` order retried and offered once rider capacity frees up, surge radius expansion + admin `GET /api/dispatch/surge` snapshot, surge load-balanced offers across riders, same-restaurant batching preferred over a closer idle rider, batching skipped for different restaurants / far dropoffs, batching capped at two orders per rider, 10-thread same-offer race, DB unique constraint race, rider capacity race, parallel worker dedupe, Redis stream consumer-group recovery after a flush/restart (`RedisDispatchQueueTest`), and a **100 riders / 300 orders simulation** with zero double assignments and zero capacity overflow.
- Rate limiting coverage: allowed requests include `X-RateLimit-*` headers, over-limit requests return `429 RATE_LIMITED` with the standard envelope and `Retry-After`, budgets are isolated per customer / user / client IP, fixed windows reset deterministically, and the Redis limiter fails open if Redis is unavailable.
- Tracking & payments coverage: decreasing ETA on rider pings, full SSE stream (`snapshot` → `location` → `status` → `DELIVERED`), persisted timeline events, RBAC, HMAC verification over raw body bytes, replay timestamp rejection, duplicate `event_id` idempotency, amount mismatch rollback, and `payment.failed` gate.
- Support & eval coverage: grounded tool-call answers for `"where is my order?"` and `"why is it late?"`, delay classification (`PAYMENT_PENDING`, `PAYMENT_FAILED`, `NO_RIDER_AVAILABLE`, `PREP_DELAY`), unknown order never invents a status, RBAC, eval flag off (`404 EVAL_DISABLED`) and flag on exact JSON contract + usable JWTs.

---

## Project structure

```text
src/main/java/com/tomato/dispatch/
├── auth/            # register, login, current user
│   └── dto/
├── common/          # ApiError, ApiException, GlobalExceptionHandler
├── config/          # security, OpenAPI, properties, seeding
├── domain/          # User, Role, Order, OrderItem, OrderStatus, PaymentStatus
├── orders/          # order creation, idempotency, state machine
│   └── dto/
├── riders/          # location store (Redis GEO + ZSET + Lua sweep), offline sweeper, offers lookup
│   └── dto/
├── dispatch/        # Redis Streams queue, Lua order guard, async worker, expiry sweeper, atomic accept, surge policy, batching, admin endpoints
│   └── dto/
├── ratelimit/       # bonus Redis Lua fixed-window rate limiter + servlet filter
├── tracking/        # SSE emitter hub, ETA calculator, timeline persistence
│   └── dto/
├── payments/        # HMAC signature verifier, idempotent webhook handler
├── support/         # grounded AI support tool calls & delay classification
│   └── dto/
├── eval/            # flag-gated /api/eval/actors test harness
│   └── dto/
├── repository/      # Spring Data repositories
scripts/simulate.py  # 300-order / 100-moving-rider stdlib simulator
├── security/        # JWT service, filter, entry point, access denied handler
└── web/             # root redirect

src/main/resources/application.yml
src/test/resources/application-test.yml
Dockerfile
docker-compose.yml
.env.example
ARCHITECTURE.md
AI_USAGE.md
```

---

## Secrets

- Real values live only in `.env` (git-ignored) or the platform's environment settings.
- The repository contains **only** `.env.example` with placeholders.
- `JWT_SECRET` must be replaced with at least 32 random characters in production.
- The payment webhook secret will be provided through an environment variable, never committed.
- If a secret is ever exposed, rotate it and redeploy.

---

## Deployment and uptime

**Live link:** https://tomato-dispatch-n39l.onrender.com
- `GET /docs` → Swagger UI (200 after redirect)
- `GET /actuator/health` → `UP` (200, PostgreSQL + Redis checks)
- `GET /v3/api-docs` → 17 paths including every required endpoint and `GET /api/dispatch/surge`
- End-to-end smoke test against the Render URL: **27/27 checks passed** (eval actors, demo logins, order/idempotency/state machine, dispatch offer/accept, location ping, SSE tracking, HMAC webhook, grounded support, RBAC).
- Render's free instance is **0.1 CPU / 512 MB RAM**; it is meant for functional checks on the live link. The heavy **300 orders / 100 moving riders** load simulator passes on local Docker in ~102s (and in the automated test suite), so run that against `http://localhost:8080` via `docker compose up` rather than the free Render instance.

Render resources are provisioned in **Singapore** (same region as the database and Redis): web service `tomato-dispatch` (`https://tomato-dispatch-n39l.onrender.com`), PostgreSQL `tomato-db`, and Key Value `tomato-redis`. The service is defined by `render.yaml`; the five secret values (`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_HOST`, `PAYMENT_WEBHOOK_SECRET`) are set in the Render dashboard (never committed).

Keeping the free deployment working until **31 January**:

1. `.github/workflows/keepalive.yml` pings `/actuator/health` every 5 minutes from GitHub Actions so the free web service does not pay the ~1 minute cold start (no extra account needed). A free uptime monitor such as UptimeRobot or cron-job.org can be added as a backup — use a 10-minute interval or less. One always-on free web service uses ~744 instance hours in a 31-day month, inside Render's 750-hour free allowance, but only if no other free web service shares the workspace.
2. **Zero-cost PostgreSQL renewal (~21–22 January):** Free Render Postgres expires 30 days after creation (~23 January 2027), before the 31 January deadline. Render allows one free Postgres per workspace, so shortly before expiry delete the old `tomato-db` and create a new Free PostgreSQL 16 in Singapore, then update `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD` on the web service and redeploy. `JPA_DDL_AUTO=update` and `DEMO_SEED=true` recreate the schema and demo accounts automatically; old orders and eval actors are not preserved, which is fine because evaluation creates fresh actors through `POST /api/eval/actors`. The replacement database expires ~30 days later (~21 February), covering the deadline with no payment. (Free Key Value has no expiry and is in-memory only, so nothing needs renewing there.)

---

## AI usage log

AI assistance is documented honestly in **[AI_USAGE.md](AI_USAGE.md)**: which parts were generated, which were reviewed or rewritten, and the guardrails used (no secrets, tests for every behaviour, manual review of concurrency-critical code).

---

## Roadmap

| Day | Scope | Status |
|---|---|---|
| 1 | Skeleton, auth/roles, validation, error envelope, Swagger, Docker, tests | ✅ Done |
| 2 | Orders, state machine, idempotent creation | ✅ Done |
| 3 | Rider profiles, Redis GEO location ingest, offline detection, offers API | ✅ Done |
| 4 | Dispatch worker, 30s offers, atomic accept, capacity, race tests | ✅ Done |
| 5 | SSE tracking + ETA, payment webhook (HMAC, replay-safe) | ✅ Done |
| 6 | AI support with tool calls, eval hooks, simulator, deployment prep, docs | ✅ Done |

**Bonus implemented:** Redis fixed-window rate limiting (`ratelimit/`) with 429 + `Retry-After` + standard error envelope; surge-aware dispatch (`DispatchSurgePolicy`) expanding the search radius and balancing offers by rider load; same-restaurant two-order batching with load/dropoff guards.

**Good-to-have:** all three optional bonuses (rate limiting, surge-aware assignment, batching two orders per rider) are implemented.

---

## Author

Built by **Akshay Kumar** as a 6-day backend engineering challenge.
