# Order & Inventory Platform

[![CI](https://github.com/abreese04-dev/order-inventory-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/abreese04-dev/order-inventory-platform/actions/workflows/ci.yml)

A production-style backend for an online store, built as a portfolio project. It is designed around three
guarantees:

- **Stock is never oversold**, even when hundreds of customers order the last units at the same moment.
- **Clients can safely retry**: a repeated order request returns the original order instead of creating a second one.
- **Downstream systems are notified reliably**: every order event reaches Kafka, even if Kafka was down when the
  order was placed, and an outage of fulfillment or Kafka never stops customers from ordering.

Java 21 · Spring Boot 4.1 · PostgreSQL 17 · Flyway · Redis 7 · Apache Kafka 4.2 (KRaft) · Spring Security (JWT) ·
Testcontainers · Docker Compose · GitHub Actions

Every behaviour described in this README is implemented **and** covered by an automated test or a recorded run; the
table below names the test for each guarantee. Things that are designed but not yet proven are listed under
[Known limitations](#known-limitations).

---

## Contents

- [Architecture](#architecture)
- [Guarantees and the tests that prove them](#guarantees-and-the-tests-that-prove-them)
- [Quick start](#quick-start)
- [API](#api)
- [Running the tests](#running-the-tests)
- [Configuration](#configuration)
- [Project layout](#project-layout)
- [Known limitations](#known-limitations)
- [Further reading](#further-reading)

---

## Architecture

```
                 ┌──────────────────────── order-platform (one Spring Boot app) ─────────────────────────┐
 HTTP + JWT      │                                                                                        │
 ──────────────► │  auth   catalog (products, inventory) ──cache──► Redis (product details only)          │
                 │  order ──┐                                                                             │
                 │          │ one ACID transaction: order + items + stock decrement + outbox event        │
                 │          ▼                                                                             │
                 │     PostgreSQL ◄─── outbox publisher (polls, FOR UPDATE SKIP LOCKED) ───┐              │
                 │          ▲                                                              ▼              │
                 │          │ confirm order + record event id (one transaction)   Kafka: order-events      │
                 │  fulfillment consumer ◄────────────────────────────────────────────────┘              │
                 │                         failed after retries ──► order-events.DLT                      │
                 └────────────────────────────────────────────────────────────────────────────────────────┘
```

**A modular monolith, on purpose.** All state lives in one PostgreSQL database, so placing an order (create the order,
reserve stock for every line, record the event) is a single ACID transaction. Splitting orders and inventory into
separate services would replace that with a distributed saga and its failure modes (partial reservations,
compensation) for no benefit at this scale. The code is packaged by feature, and the fulfillment consumer talks to the
rest of the app **only through Kafka**, so it is the natural first piece to extract if the system ever needed to split.

**Why Kafka at all?** Fulfillment is downstream. If order placement called it synchronously, a slow or failing
fulfillment system would slow or fail customers' orders. With the outbox and Kafka, placing an order depends only on
PostgreSQL.

**Order lifecycle:**

```
POST /api/orders ──► PENDING ──(OrderPlaced consumed by fulfillment)──► CONFIRMED
                        │
                        └──(customer cancels)──► CANCELLED   (stock released, OrderCancelled emitted)
```

Full design and rationale: [`docs/DESIGN.md`](docs/DESIGN.md).

---

## Guarantees and the tests that prove them

Integration tests (`*IT`) start the whole application against real PostgreSQL, Redis and Kafka containers
(Testcontainers) and talk to it over HTTP. There is no in-memory database and no embedded Kafka.

| Guarantee | How it works | Proven by |
|---|---|---|
| **No overselling** | Each line reserves stock with one conditional statement, `UPDATE inventory SET available_quantity = available_quantity - :q WHERE product_id = :id AND available_quantity >= :q`. PostgreSQL serialises updates to the row, and the second buyer of the last unit updates 0 rows. A `CHECK (available_quantity >= 0)` constraint is the backstop. | `ConcurrencyIT.concurrentOrdersNeverOversellStock`: 50 buyers race for 10 units, and exactly 10 succeed |
| **Orders are all-or-nothing** | If any line lacks stock, the whole transaction rolls back. | `OrderIT.orderIsAllOrNothingWhenOneLineLacksStock` |
| **No deadlocks between multi-item orders** | Lines are locked in ascending `product_id` order, so two orders can never wait on each other. | `ConcurrencyIT.concurrentMultiItemOrdersInOppositeOrderNeverDeadlock`. Removing the sort makes this test fail with `deadlock detected` ([mutation check](docs/DEVELOPMENT_LOG.md)) |
| **Safe retries (idempotency)** | `POST /api/orders` requires an `Idempotency-Key` header, stored on the order with `UNIQUE (user_id, idempotency_key)` plus a SHA-256 hash of the request body. A retry returns the original order (`200`, `Idempotent-Replayed: true`). The same key with a different body is rejected (`422`). | `OrderIT.retryWithSameIdempotencyKeyReturnsOriginalOrderWithoutReservingTwice`, `…reusingIdempotencyKeyWithDifferentBodyIsRejected`, `…idempotencyKeysAreScopedPerUser` |
| **Concurrent duplicate requests create one order** | The losing transaction hits the unique constraint, rolls back, and replays the winner's order. | `ConcurrencyIT.concurrentDuplicateIdempotencyKeyCreatesExactlyOneOrder`: 20 simultaneous identical requests give 1 order and stock reserved once |
| **Cancel and confirm can't both win** | Status changes are compare-and-set: `UPDATE orders SET status = … WHERE id = :id AND status = 'PENDING'`. | `OutboxFulfillmentIT.concurrentCancelAndConfirmHaveExactlyOneWinner`, `ConcurrencyIT.concurrentCancellationsRestoreStockAtMostOnce` |
| **Restocks and orders don't lose updates** | Both are atomic conditional updates on the same row. | `ConcurrencyIT.concurrentRestocksAndOrdersKeepInventoryConsistent` |
| **Events are never lost (transactional outbox)** | The event row is inserted in the same transaction as the order change. A scheduled publisher sends unpublished rows to Kafka and marks them published after the broker acknowledges. | `OutboxFulfillmentIT.placedOrderIsPublishedAndConfirmedAsynchronously` |
| **Kafka down ≠ orders down** | Orders only touch PostgreSQL, and events wait in the outbox until Kafka is back. | `KafkaOutageRecoveryIT.ordersKeepSucceedingDuringKafkaOutageAndEventsAreDeliveredAfterRecovery` |
| **Duplicate deliveries are harmless** | Delivery is at-least-once. The consumer records each event id in `processed_events` in the same transaction as its effect, so a redelivered event is skipped. | `OutboxFulfillmentIT.redeliveredEventIsProcessedOnlyOnce` |
| **Cancelled orders are never confirmed** | Confirmation is also a compare-and-set on `PENDING`. | `OutboxFulfillmentIT.orderCancelledBeforeFulfillmentIsNeverConfirmed` |
| **Bad messages don't block the topic** | Malformed messages go straight to `order-events.DLT`. Other failures are retried 3 times with exponential backoff, then dead-lettered. Database errors are recognised as outages and handled separately (see [Known limitations](#known-limitations)). | `OutboxFulfillmentIT.malformedMessageGoesToDeadLetterTopicAndConsumptionContinues`, `…eventForUnknownOrderIsRetriedWithBackoffThenDeadLettered`, `ConsumerErrorHandlingConfigTest` (outage classification) |
| **Redis down ≠ errors** | Redis caches product reads only, never stock. Cache failures are logged and fall through to PostgreSQL, and a 250 ms Redis timeout bounds the cost. | `RedisUnavailableIT.readsAndUpdatesSucceedWhenRedisIsUnavailable`, `CacheErrorHandlerTest` |
| **Cache is never stale after an edit** | Admin updates evict the cached product, and stock is never cached. | `ProductCacheIT.adminUpdateEvictsTheCachedProduct`, `…inventoryReadReflectsAnAdjustmentImmediately` |
| **Customers only see their own orders** | Orders are loaded by `(id, user_id)`. Another customer's order returns `404`, not `403`, so the order's existence isn't revealed. | `OrderIT.customersCannotSeeOtherCustomersOrdersButAdminsCan` |
| **Role-based access** | Stateless JWT (HS256, 15 min). `CUSTOMER` and `ADMIN` roles, with all URL rules in one `SecurityConfig`. | `AuthIT` (missing/tampered tokens, customers blocked from admin endpoints, metrics admin-only), `TokenServiceTest` (expired tokens, wrong signing key, secrets under 32 bytes refused) |
| **No account enumeration at login** | An unknown email and a wrong password get the same `401` response. For unknown emails the app also runs a dummy BCrypt check, so the response time is meant to match too (timing not measured). | `AuthIT.wrongPasswordAndUnknownEmailGiveTheSameAnswer`, `AuthServiceTest` |
| **Consistent errors** | Every error is RFC 9457 Problem Details (`application/problem+json`) with a stable `code`, plus per-field `errors` for validation. | `AuthIT.invalidRegistrationReturnsFieldErrors`, `CatalogIT.invalidProductReturnsFieldErrors`, `OrderIT.invalidOrdersAreRejectedBeforeTouchingStock` |

Concurrency tests were run 5 times in a row with no failures; see
[`docs/DEVELOPMENT_LOG.md`](docs/DEVELOPMENT_LOG.md) (D13).

---

## Quick start

**Prerequisites:** Docker with Compose v2. A JDK 21 is only needed to run the tests outside Docker.

```bash
docker compose up --build
```

This starts PostgreSQL, Redis, Kafka and the app. The app is ready when `docker compose ps` shows it as `healthy`
(add `--detach --wait` to block until then).

- API: http://localhost:8080
- Swagger UI: http://localhost:8080/swagger-ui.html
- Readiness: http://localhost:8080/actuator/health/readiness

The stack ships with **dev-only** credentials, including a bootstrap admin (`admin@example.test` /
`admin-dev-only-password`). Override them with environment variables in any shared environment (see
[Configuration](#configuration)). If ports 5432, 6379, 9092 or 8080 are taken on your machine, move them, e.g.
`POSTGRES_HOST_PORT=15432 REDIS_HOST_PORT=16379 docker compose up --build`.

To check the running stack end to end (log in, create a product, place an order, wait for Kafka to confirm it):

```bash
scripts/smoke-test.sh            # needs curl and python3
```

### Try it with curl

The examples use [`jq`](https://jqlang.org/) to pull values out of the JSON.

```bash
BASE=http://localhost:8080

# Log in as the bootstrap admin and create a product with 10 units in stock
ADMIN=$(curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"admin@example.test","password":"admin-dev-only-password"}' | jq -r .accessToken)

PRODUCT=$(curl -s -X POST $BASE/api/products -H "Authorization: Bearer $ADMIN" -H 'Content-Type: application/json' \
  -d '{"sku":"MUG-001","name":"Coffee mug","priceCents":1299,"initialQuantity":10}' | jq -r .id)

# Register a customer and log in
curl -s -X POST $BASE/api/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"customer@example.test","password":"password-123"}'

TOKEN=$(curl -s -X POST $BASE/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"customer@example.test","password":"password-123"}' | jq -r .accessToken)

# Place an order for 2 mugs -> 201 Created, status PENDING
curl -s -i -X POST $BASE/api/orders -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-0001' -d "{\"items\":[{\"productId\":$PRODUCT,\"quantity\":2}]}"

# Send the exact same request again -> 200 with "Idempotent-Replayed: true" and the same order id; stock is not touched
curl -s -i -X POST $BASE/api/orders -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-0001' -d "{\"items\":[{\"productId\":$PRODUCT,\"quantity\":2}]}"

# Stock was reserved once: 8 left
curl -s $BASE/api/products/$PRODUCT/inventory

# A moment later the fulfillment consumer has confirmed the order via Kafka -> "CONFIRMED"
curl -s $BASE/api/orders -H "Authorization: Bearer $TOKEN" | jq -r '.content[0].status'

# Ask for more than is left -> 409 Problem Details with code "insufficient-stock"
curl -s -X POST $BASE/api/orders -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-0002' -d "{\"items\":[{\"productId\":$PRODUCT,\"quantity\":100}]}"
```

The last request returns:

```json
{
  "detail": "Insufficient stock for product 1",
  "instance": "/api/orders",
  "status": 409,
  "title": "Conflict",
  "code": "insufficient-stock"
}
```

To start over with an empty database: `docker compose down --volumes`.

---

## API

All endpoints are under `/api` and documented interactively in Swagger UI (`/swagger-ui.html`).

| Method & path | Who | Notes |
|---|---|---|
| `POST /api/auth/register` | public | `{email, password}` → `201`. Password 8–72 chars; email is case-insensitive and unique. |
| `POST /api/auth/login` | public | → `{accessToken, tokenType, expiresInSeconds}` |
| `GET /api/products`, `GET /api/products/{id}` | public | Paged list; single product reads are cached in Redis. |
| `POST /api/products`, `PUT /api/products/{id}` | ADMIN | Create (with initial stock) / update. Duplicate SKU → `409`. |
| `GET /api/products/{id}/inventory` | public | Current stock, never cached. |
| `POST /api/products/{id}/inventory/adjustments` | ADMIN | `{delta}`. Restock or write-off; refused with `409` if stock would go negative. |
| `POST /api/orders` | customer or admin | Requires `Idempotency-Key`. 1–50 lines, quantity 1–1000, no duplicate products. `201` new, `200` replay, `409` insufficient stock, `422` unknown/inactive product or key reused with a different body. |
| `GET /api/orders`, `GET /api/orders/{id}` | owner or admin | Customers see only their own orders (newest first). |
| `POST /api/orders/{id}/cancel` | owner or admin | `PENDING` only (else `409`); releases the stock. |
| `GET /actuator/health/**` | public | Liveness/readiness probes. Readiness depends only on PostgreSQL. |
| `GET /actuator/metrics` | ADMIN | |

The full contract with every error case is in [`docs/DESIGN.md` §4](docs/DESIGN.md#4-api-contracts).

---

## Running the tests

```bash
./mvnw test      # 20 unit tests (JUnit 5, Mockito, AssertJ). No Docker needed.
./mvnw verify    # unit tests + 42 integration tests against real PostgreSQL, Redis and Kafka containers. Needs Docker.
```

CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) runs on every push to `main` and on pull requests:

1. `./mvnw verify`
2. builds the Docker image, starts the full Compose stack, and runs `scripts/smoke-test.sh` against it.

Tests never use `Thread.sleep` to wait for asynchronous work; they poll with Awaitility and a timeout.

---

## Configuration

Set through environment variables (see [`src/main/resources/application.yml`](src/main/resources/application.yml)).

| Variable | Default | Purpose |
|---|---|---|
| `APP_JWT_SECRET` | **none: required**, ≥ 32 bytes (Compose sets a dev-only value) | HS256 signing key. The app refuses to start without it. |
| `DB_URL` / `DB_USER` / `DB_PASSWORD` | `jdbc:postgresql://localhost:5432/orders` / `orders` / `orders-dev-only` | PostgreSQL connection (password is a dev-only default) |
| `DB_POOL_SIZE` | `20` | Hikari connection pool size |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | Redis (cache only) |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka brokers |
| `APP_BOOTSTRAP_ADMIN_EMAIL` / `APP_BOOTSTRAP_ADMIN_PASSWORD` | empty (no admin created) | Creates an admin account at startup when both are set |
| `PRODUCT_CACHE_TTL` | `10m` | How long product details stay in Redis |
| `POSTGRES_HOST_PORT`, `REDIS_HOST_PORT`, `KAFKA_HOST_PORT`, `APP_HOST_PORT` | `5432`, `6379`, `9092`, `8080` | Host ports published by `docker-compose.yml` |

---

## Project layout

Packaged by feature, not by layer:

```
src/main/java/dev/orderplatform/
├── auth/          registration, login, JWT issuing/validation, SecurityConfig, bootstrap admin
├── catalog/       products, inventory (conditional stock updates), Redis cache config
├── order/         order placement, idempotency, cancellation, order events
├── outbox/        outbox writer (same transaction) and scheduled Kafka publisher
├── fulfillment/   Kafka consumer, idempotent event handling, retry/DLT policy
└── common/        Problem Details error handling, paging, clock
src/main/resources/db/migration/   Flyway migrations (schema changes only through new migrations)
src/test/java/...                  *Test = unit tests, *IT = integration tests (Testcontainers)
```

Conventions worth knowing: money is `long` cents (never `double`), timestamps are `Instant` / `timestamptz` in UTC,
DTOs are Java `record`s with Jakarta Validation, and JPA entities never leave the service layer.

---

## Known limitations

Deliberately out of scope: payments, shipping, carts, search, multiple currencies or warehouses, refresh tokens, and a UI.

Known gaps and things that are implemented but **not yet verified by a test**:

- **No token revocation or refresh tokens.** A JWT stays valid until it expires (15 minutes).
- **PostgreSQL outage → `503`:** the error handler maps connection failures to `503 service-unavailable`, but no test
  takes the database down yet.
- **Multiple app instances:** the outbox publisher uses `FOR UPDATE SKIP LOCKED` so instances can share the work, but
  only single-instance runs have been tested. Event order across instances is not strictly guaranteed; the consumer's
  compare-and-set makes a late `OrderPlaced` after `OrderCancelled` harmless.
- **Consumer during a database outage:** database errors are classified as outages (unit-tested) and retried every
  2 s indefinitely instead of being dead-lettered, but no integration test stops the database while events flow.
- **Outbox cleanup:** an hourly job deletes published outbox rows older than 7 days; it has no test yet.
- **Single-node Kafka in Compose** (replication factor 1): fine for local use, not a production topology.
- **Performance has not been measured yet.** Benchmarks (latency, throughput, failure recovery with k6) are the next
  milestone; this README will only quote numbers from real, recorded runs.

---

## Further reading

- [`docs/DESIGN.md`](docs/DESIGN.md): requirements, data model, API contracts, consistency and failure handling.
- [`docs/DEVELOPMENT_LOG.md`](docs/DEVELOPMENT_LOG.md): every design decision with its alternatives, bugs the tests
  caught, and the evidence (commands, dates) behind each milestone.
