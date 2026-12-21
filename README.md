# 🍅 Tomato Dispatch

Backend for a food-delivery marketplace that handles **50,000 orders per day in one city**: an order API, an asynchronous dispatch worker, high-frequency rider location ingestion, live customer tracking with ETA, signed payment webhooks, and grounded AI support.

Built with **Java 21 + Spring Boot 4**, PostgreSQL, and Redis. One deployable, modular monolith.

> **Live deployment:** _pending — scheduled for Day 6 of the build (see [Roadmap](#roadmap))._
> The API contract, docs, and run instructions below are already final.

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

**Next days:** dispatch worker, live tracking, payments, AI support, eval hooks. See [Roadmap](#roadmap).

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
| `JPA_DDL_AUTO` | Hibernate schema mode | `update` |
| `REDIS_HOST` / `REDIS_PORT` | Redis connection | `localhost` / `6379` |
| `REDIS_PASSWORD` | Redis auth (managed Redis) | _empty_ |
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
| `EVAL_ENABLED` | Enable evaluation hooks | `false` |
| `CORS_ALLOWED_ORIGINS` | Comma-separated origins or `*` | `*` |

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
| 500 | `INTERNAL_ERROR` |

The security entry point and access-denied handler use the same envelope, so clients never have to parse HTML error pages.

---

## Required contract status

| Required endpoint | Status |
|---|---|
| `POST /api/orders` (with `Idempotency-Key`) | ✅ Day 2 |
| `POST /api/orders/:id/status` | ✅ Day 2 |
| `POST /api/riders/:id/location` | ✅ Day 3 |
| `POST /api/riders/:id/offers/:offerId/accept` | Day 4 |
| `GET /api/orders/:id` | ✅ Day 2 |
| `GET /api/orders/:id/track` (SSE) | Day 5 |
| `GET /docs` | ✅ Day 1 |
| `POST /api/eval/actors` (flag-gated) | Day 6 |
| `GET /api/riders/:id/offers` | ✅ Day 3 |
| `POST /api/payments/webhook` (HMAC) | Day 5 |
| `POST /api/support/ask` | Day 6 |

Implemented so far: Day 1 auth/docs/errors, Day 2 orders/state machine/idempotency, and Day 3 rider locations/offline sweep/offers lookup.

---

## Tests

```bash
mvn test
```

- **33 tests**, all passing (10 auth + 12 orders + 8 rider integration + 3 Redis location-store unit tests).
- Uses H2 in PostgreSQL mode and `InMemoryLocationStore` (`app.riders.location-store=memory`); PostgreSQL and Redis are **not** required for tests.
- Auth coverage: registration, duplicate email, validation envelope, malformed JSON, role restrictions, login, `/me`, missing token, unknown path, root redirect.
- Order coverage: server-calculated totals, idempotent replay with no duplicate row, key reuse with a different payload, missing key, invalid payloads/coordinates, access control, illegal transitions, payment gate, amount mismatch, full lifecycle, cancellation rules, role enforcement.
- Rider coverage: automatic `RiderProfile` creation, location ping & online status, coordinate validation, RBAC, nearest-rider sorting & capacity filtering, 60s silence boundary & sweep eviction, exact `GET /api/riders/:id/offers` contract, and mocked Redis `GEOADD`/`GEOSEARCH`/Lua sweep argument verification.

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
├── repository/      # Spring Data repositories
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

Planned target: **Render** (Docker web service) + managed PostgreSQL + managed Redis, all on free tiers.

The submission requires the live link to keep working until **31 January**:

1. Deploy the Docker image to Render.
2. Set `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD`, `JWT_SECRET`, `DEMO_SEED`, and (for evaluation) `EVAL_ENABLED=true`.
3. Point an uptime monitor (UptimeRobot / cron-job.org) at `/actuator/health` every 10 minutes so the free instance does not sleep for long.
4. Verify `/docs` and `/actuator/health` in an incognito window.

The live URL will be added at the top of this README on deployment day.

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
| 4 | Dispatch worker, 30s offers, atomic accept, capacity, race tests | ⏳ Next |
| 5 | SSE tracking + ETA, payment webhook (HMAC, replay-safe) | ⏳ Planned |
| 6 | AI support with tool calls, eval hooks, simulator, deployment, docs | ⏳ Planned |

**Good-to-have (if time allows):** batching two orders per rider, surge-aware assignment, rate limiting.

---

## Author

Built by **Akshay Kumar** as a 6-day backend engineering challenge.
