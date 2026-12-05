# Design

Status: design agreed before implementation (milestone 0). Sections marked *(planned)* are updated as
milestones land; the README only lists what is implemented and tested.

## 1. Problem and scope

A backend for an online store that must **never oversell stock**, must be **safe for clients to retry**,
and must notify downstream systems (fulfillment) **reliably** without coupling the order API's
availability to theirs.

In scope: catalog and inventory management (admin), customer registration and login, order placement with
stock reservation, order cancellation with stock release, asynchronous fulfillment confirmation, caching,
retries, failure recovery, tests, CI, local deployment and benchmarks.

Out of scope (deliberately): payments, shipping, carts, search, multi-currency, multi-warehouse stock,
refresh tokens, a UI.

## 2. Architecture

```
                       ┌─────────────────────────── order-platform (Spring Boot) ───────────────────────────┐
 HTTP + JWT            │                                                                                     │
 ────────────────────► │  auth  ─┐                                                                           │
                       │  catalog (products, inventory) ──cache──► Redis (product details only)              │
                       │  order  ─┘        │                                                                 │
                       │                   │ one ACID transaction: order + items + stock decrement + outbox  │
                       │                   ▼                                                                 │
                       │              PostgreSQL ◄──── outbox publisher (@Scheduled, SKIP LOCKED) ───┐       │
                       │                   ▲                                                         │       │
                       │                   │ confirm order + processed_events (one transaction)      ▼       │
                       │  fulfillment consumer (@KafkaListener) ◄──────────────── Kafka topic: order-events │
                       │                                         failed after retries ──► order-events.DLT   │
                       └─────────────────────────────────────────────────────────────────────────────────────┘
```

**Why a modular monolith:** the domain is small and all state lives in one database. Splitting order and
inventory into services would replace a single ACID transaction with a distributed saga, adding failure
modes (partial reservation, compensation) with no benefit at this scale. The fulfillment consumer talks to
the rest of the app **only through Kafka**, so it could be extracted into its own deployable without code
changes to the order path — that boundary is where a real split would happen first.

**Why Kafka at all:** fulfillment is a downstream concern. If it were a synchronous call, a slow or failing
fulfillment system would slow or fail order placement. With the outbox + Kafka, order placement depends only
on PostgreSQL.

## 3. Data model (PostgreSQL, Flyway-managed)

```sql
users           (id BIGSERIAL PK, email VARCHAR(254) UNIQUE, password_hash VARCHAR(100),
                 role VARCHAR(20) CHECK (role IN ('CUSTOMER','ADMIN')), created_at TIMESTAMPTZ)

products        (id BIGSERIAL PK, sku VARCHAR(64) UNIQUE, name VARCHAR(200), description VARCHAR(2000),
                 price_cents BIGINT CHECK (>= 0), active BOOLEAN, created_at, updated_at)

inventory       (product_id BIGINT PK FK→products, available_quantity INT CHECK (>= 0), updated_at)

orders          (id UUID PK, user_id BIGINT FK→users, status VARCHAR(20) CHECK (PENDING|CONFIRMED|CANCELLED),
                 total_cents BIGINT, idempotency_key VARCHAR(100), request_hash VARCHAR(64),
                 created_at, updated_at, UNIQUE (user_id, idempotency_key))

order_items     (id BIGSERIAL PK, order_id UUID FK→orders, product_id BIGINT FK→products,
                 quantity INT CHECK (> 0), unit_price_cents BIGINT, UNIQUE (order_id, product_id))

outbox_events   (id UUID PK, aggregate_id VARCHAR(64), event_type VARCHAR(50), payload JSONB,
                 created_at, published_at NULL, attempts INT, last_error VARCHAR(1000))
                 + partial index ON (created_at) WHERE published_at IS NULL

processed_events(event_id UUID PK, processed_at TIMESTAMPTZ)
```

Decisions:
- **Inventory is its own table**, not a column on `products`: stock rows are written on every order while
  product rows rarely change. Keeping them apart means catalog caching never has to deal with stock churn and
  row locks for stock never block catalog edits.
- **Order IDs are UUIDs** (exposed to customers and in events; not guessable/enumerable). Users and products
  use `BIGSERIAL` (internal, admin-created).
- **Unit price is snapshotted** into `order_items` so later price changes do not rewrite history.
- **The idempotency key lives on the order row** rather than a generic table: the only idempotent write is
  order creation, and the unique constraint makes concurrent duplicates impossible without extra locking.

## 4. API contracts

Base path `/api`. JSON. Errors are RFC 9457 Problem Details. OpenAPI/Swagger UI at `/swagger-ui.html`.

| Method & path | Auth | Request | Success | Notable errors |
|---|---|---|---|---|
| `POST /api/auth/register` | public | `{email, password}` (8–72 chars) | 201 `{id, email, role}` | 400 validation, 409 email taken |
| `POST /api/auth/login` | public | `{email, password}` | 200 `{accessToken, tokenType, expiresInSeconds}` | 401 bad credentials |
| `GET /api/products?page&size` | public | – | 200 page of products | 400 |
| `GET /api/products/{id}` | public | – | 200 product (**cached**) | 404 |
| `POST /api/products` | ADMIN | `{sku, name, description?, priceCents, initialQuantity}` | 201 + `Location` | 400, 409 duplicate SKU |
| `PUT /api/products/{id}` | ADMIN | `{name, description?, priceCents, active}` | 200 (evicts cache) | 400, 404 |
| `GET /api/products/{id}/inventory` | public | – | 200 `{productId, availableQuantity}` (never cached) | 404 |
| `POST /api/products/{id}/inventory/adjustments` | ADMIN | `{delta}` (non-zero) | 200 inventory | 404, 409 would go negative |
| `POST /api/orders` | CUSTOMER/ADMIN | header `Idempotency-Key`; `{items:[{productId, quantity}]}` | 201 + `Location`; replay → 200 + `Idempotent-Replayed: true` | 400, 409 insufficient stock, 422 unknown/inactive product or key reused with different body |
| `GET /api/orders/{id}` | owner or ADMIN | – | 200 order | 404 (also for other users' orders) |
| `GET /api/orders?page&size` | authenticated | – | 200 page of caller's orders | – |
| `POST /api/orders/{id}/cancel` | owner or ADMIN | – | 200 order (stock released) | 404, 409 not PENDING |

Validation limits: 1–50 line items, quantity 1–1000, no duplicate `productId` in one order,
`Idempotency-Key` 1–100 printable chars.

## 5. Order lifecycle and events

```
POST /orders ──► PENDING ──(OrderPlaced consumed by fulfillment)──► CONFIRMED
                    │
                    └──(customer cancel)──► CANCELLED  (stock released, OrderCancelled emitted)
```

Both transitions use `UPDATE orders SET status = :new WHERE id = :id AND status = 'PENDING'`; whichever commits
first wins and the other sees 0 rows updated (cancel → 409; confirm → no-op, logged).

Event envelope (JSON, Kafka key = orderId so all events for one order go to the same partition):
`{eventId, eventType, occurredAt, orderId, userId, totalCents, items:[{productId, quantity, unitPriceCents}]}`

## 6. Consistency, concurrency and failure handling

| Concern | Mechanism |
|---|---|
| Oversell | Conditional UPDATE per line item inside the order transaction; any line failing → whole transaction rolls back. DB `CHECK (>= 0)` as backstop. |
| Deadlocks between multi-item orders | Line items processed in ascending `product_id` order, so row locks are always taken in the same order. |
| Duplicate client retries | `Idempotency-Key` + `UNIQUE(user_id, idempotency_key)`; concurrent duplicates → one insert wins, the loser catches the constraint violation and returns the winner's order. Same key + different body → 422. |
| Cancel vs confirm race | Conditional status UPDATE (see §5). |
| Dual write (DB + Kafka) | Transactional outbox; event row commits atomically with the state change. |
| Kafka unavailable | Orders keep succeeding; outbox rows accumulate and are published when Kafka returns. Publisher records `attempts`/`last_error`. |
| Duplicate / redelivered events | Consumer inserts `event_id` into `processed_events` in the same transaction as its side effect; duplicates are skipped. |
| Poison messages | Spring Kafka `DefaultErrorHandler` with exponential backoff (3 retries), then `order-events.DLT`. Deserialization errors go straight to DLT. |
| Redis unavailable | `CacheErrorHandler` logs and falls through to PostgreSQL; short Redis command timeout bounds the latency cost. |
| PostgreSQL unavailable | Requests fail fast with 503 Problem Details; readiness probe reports DOWN. |
| Multiple app instances | Outbox publisher uses `FOR UPDATE SKIP LOCKED` so instances never publish the same row concurrently. |

## 7. Security

- Passwords hashed with BCrypt. JWT (HS256) signed with a secret from `APP_JWT_SECRET` (≥ 32 bytes);
  15-minute expiry; `sub` = user id, `role` claim.
- Stateless sessions, CSRF disabled (no cookies). All URL authorization rules (public reads, ADMIN-only writes and metrics) are declared in one place, `SecurityConfig`.
- Object-level authorization: orders are always loaded by `(id, user_id)` for customers.
- Admin account is created at startup only when `APP_BOOTSTRAP_ADMIN_EMAIL`/`_PASSWORD` are set.

## 8. Milestones

| # | Milestone | Done when |
|---|---|---|
| 0 | Design, CLAUDE.md, build scaffold | `./mvnw test` passes on an empty app |
| 1–2 | Minimal end-to-end **including auth** (orders belong to users, so auth could not wait): catalog, inventory, order creation in one transaction, idempotency, cancellation, validation, Problem Details, JWT roles and ownership | unit + Testcontainers ITs green |
| 3 | Concurrency verification: oversell, deadlock-free multi-item orders, concurrent duplicate keys, concurrent cancels, restock races | concurrency ITs green, repeated runs stable |
| 4 | Redis caching with outage fallback | cache hit/evict + Redis-down ITs green |
| 5 | Outbox → Kafka → idempotent fulfillment consumer with retries + DLT | end-to-end event ITs green |
| 6 | Dockerfile, full Compose stack, GitHub Actions CI | `docker compose up` works; CI workflow runs `./mvnw verify` |
| 7 | Benchmarks (latency, throughput, failure recovery) — measured | results + raw output committed in `docs/BENCHMARKS.md` |
| 8 | README, interview study guide, final review | review findings fixed or listed as known limitations |
