# Order & Inventory Platform — project rules

Portfolio project: a production-style order and inventory backend. The owner must be able to
explain and defend every line in a technical interview, so **clarity beats cleverness**.

Design details live in `docs/DESIGN.md`. Measured performance lives in `docs/BENCHMARKS.md`.

## Non-negotiable requirements

- **Honesty:** never document, claim or advertise behavior that is not implemented *and* covered by a
  test or a recorded measurement. Benchmark numbers come only from real runs; record the command,
  hardware and date next to every number.
- **Synthetic data only.** No real customer data, names, addresses or payment details.
- **One deployable.** A modular monolith (single Spring Boot app). Kafka decouples the fulfillment
  consumer from the order write path; do not split into microservices.
- **No speculative technology.** Every dependency must solve a problem this project actually has.
  Do not add service meshes, API gateways, Kubernetes manifests, GraphQL, etc.
- **No secrets in git.** Dev-only defaults are allowed in `docker-compose.yml` / `application.yml` only
  when clearly labelled and overridable by environment variables.

## Stack (pinned)

Java 21 · Spring Boot 4.1.x · Spring Data JPA (Hibernate) · PostgreSQL 17 · Flyway · Redis 7
(Spring Cache) · Apache Kafka 4.2 (KRaft, no ZooKeeper) · Spring Security OAuth2 resource server (HS256
JWT) · springdoc-openapi · JUnit 5 · Mockito · AssertJ · Testcontainers · Docker Compose · GitHub
Actions · k6 (benchmarks, run via Docker).

## Architecture decisions (summary — rationale in docs/DESIGN.md)

1. **Synchronous stock reservation in the same DB transaction as order creation.** No saga: one
   database, so ACID is simpler and stronger than eventual consistency.
2. **Oversell prevention via conditional atomic UPDATE** (`... SET available = available - :q WHERE
   available >= :q`) plus a `CHECK (available_quantity >= 0)` constraint as the last line of defense.
   Multi-item orders lock rows in ascending `product_id` order to avoid deadlocks.
3. **Order state transitions are conditional updates** (`WHERE status = 'PENDING'`) so cancel and
   confirm cannot both win.
4. **Idempotency-Key header (required) on POST /api/orders**, stored on the order row with
   `UNIQUE (user_id, idempotency_key)` plus a SHA-256 hash of the request body. Postgres is the source
   of truth; Redis is never used for correctness.
5. **Transactional outbox** → Kafka. Events are inserted into `outbox_events` in the same transaction as
   the state change; a scheduled publisher sends them (`FOR UPDATE SKIP LOCKED`). Delivery is
   at-least-once; consumers must be idempotent (`processed_events` table).
6. **Redis caches product catalog reads only** (not stock). Redis failures degrade to DB reads; they must
   never fail a request.
7. **Stateless JWT auth.** Roles: `CUSTOMER`, `ADMIN`. Customers can only see their own orders (others
   return 404, not 403, to avoid leaking existence).
8. **Errors use RFC 9457 Problem Details** (`application/problem+json`) from one `@RestControllerAdvice`.

## Code conventions

- Base package `dev.orderplatform`, packaged **by feature**: `auth`, `catalog`, `order`, `outbox`,
  `fulfillment`, `common`. No `service/impl` layering; no interface unless there are two implementations
  or a test genuinely needs a seam.
- Controllers are thin: validate, call one service method, map to a response record. Business rules live
  in services. Transactions (`@Transactional`) live on service methods only.
- DTOs are Java `record`s with Jakarta Validation annotations. Never expose JPA entities from controllers.
- Money is `long` cents. Never `double`. Timestamps are `Instant` / `timestamptz` (UTC).
- Schema changes only through new Flyway migrations (`V<n>__description.sql`); never edit an applied one.
- Configuration in `application.yml` with env-var overrides; custom settings under the `app.` prefix,
  bound with `@ConfigurationProperties` records.
- Log with SLF4J placeholders; never log passwords, tokens or full request bodies.
- Comments explain *why*, not *what*. Keep methods short; prefer plain code over frameworks-on-frameworks.

## Testing standards

- **Unit tests** (JUnit 5 + Mockito + AssertJ): business rules in services, pure helpers. No Spring context.
  Suffix `*Test`.
- **Integration tests** (`*IT`, run by Failsafe in `mvn verify`): real PostgreSQL, Redis and Kafka via
  Testcontainers singleton containers (`IntegrationTestBase`). No H2, no embedded Kafka — test against what
  production runs.
- Every bug-prone guarantee needs a test that would fail without it: oversell under concurrency,
  idempotent replay, cancel/confirm race, outbox delivery, duplicate event handling, auth boundaries,
  validation error shape, Redis outage fallback.
- Tests must be deterministic: no `Thread.sleep` for synchronization — use Awaitility with timeouts.
- `./mvnw verify` must pass before any milestone is considered done. CI runs the same command.

## Commands

```bash
./mvnw test                 # unit tests only (no Docker needed)
./mvnw verify               # unit + integration tests (Docker required)
docker compose up --build   # full local stack on http://localhost:8080 (Swagger UI: /swagger-ui.html)
scripts/smoke-test.sh       # end-to-end check against the running stack (CI runs it too)
bench/run-all.sh            # benchmarks (see docs/BENCHMARKS.md)
```

Local environment note: Docker runs inside WSL2 Ubuntu on the owner's machine, so Docker-dependent commands
are run inside WSL (`wsl -d Ubuntu -- bash -lc "cd /mnt/c/Users/User/Documents/order-inventory-platform && ./mvnw verify"`).
