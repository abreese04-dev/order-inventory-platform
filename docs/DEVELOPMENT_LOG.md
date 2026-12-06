# Development log

One place for the decisions, problems and evidence from building this project, in the order they happened.
`docs/DESIGN.md` is the target design; this file explains **how we got there and why**, including mistakes
caught along the way. Every "verified" claim below points at a command whose output was actually observed.

---

## 1. Environment and tooling (2026-11-30)

| Item | Decision / finding | Why |
|---|---|---|
| Project location | `C:\Users\User\Documents\order-inventory-platform`, its own git repo | Kept separate from the job-search folder (owner's choice). |
| JDK | Temurin 21.0.8 on Windows; OpenJDK 21 inside WSL | Java 21 is the current LTS that Spring Boot 4 supports. |
| Build tool | Maven via the **Maven wrapper** (`./mvnw`, Maven 3.9.16) | Maven was not installed; the wrapper makes builds reproducible on any machine and in CI. Maven chosen over Gradle as the more common choice in Java job postings. |
| Docker | Docker Engine 29.10 + Compose v5.8 **inside WSL2 Ubuntu** (installed by the owner with `scripts/wsl-dev-setup.sh`) | Docker Desktop was not installed; the owner chose Docker Engine in WSL. Consequence: Docker-dependent commands (`./mvnw verify`, `docker compose`, benchmarks) are run inside WSL. Unit tests (`./mvnw test`) run anywhere. |
| Spring Boot version | **4.1.3** (latest patch of the 4.1 line), not 4.2.0 | Checked Maven Central on 2026-11-30: 4.2.0 had just shipped; 4.1.x had three patch releases of bug fixes. 3.5.x was past open-source support. |
| Dependency versions | Managed by the Boot BOM: Hibernate 7.4, Jackson 3.1, Kafka client 4.2.2, Testcontainers 2.0.5, Flyway 12.4, PostgreSQL driver 42.7. springdoc **3.1.1** (the release built against Boot 4.1). | Pinning through the BOM avoids incompatible combinations. |
| Container images | `postgres:17-alpine`, `redis:7-alpine`, `apache/kafka:4.2.2` (KRaft mode, no ZooKeeper) | Kafka image matches the client version; KRaft removes a whole extra service. |

### Spring Boot 4 migration gotchas met (useful interview material: "what changed in Boot 4?")
- Starters were split and renamed: `spring-boot-starter-webmvc` (was `-web`), Flyway now needs `spring-boot-starter-flyway`,
  Kafka has `spring-boot-starter-kafka`, and test support is per-module (`spring-boot-starter-webmvc-test`, ...).
- Jackson 3: packages moved from `com.fasterxml.jackson` to `tools.jackson` (annotations stayed). The auto-configured
  mapper bean is `tools.jackson.databind.json.JsonMapper`.
- Spring Data 4 moved `PropertyReferenceException` to `org.springframework.data.core`.
- Testcontainers 2 moved modules to `org.testcontainers.<module>` packages (e.g. `org.testcontainers.postgresql.PostgreSQLContainer`, no generic parameter) and renamed artifacts (`testcontainers-postgresql`).
- `Jwt.getIssuer()` converts `iss` to a `URL`; a plain string issuer must be read with `getClaimAsString("iss")`.

---

## 2. Architecture decisions

Each decision: what, why, and the alternative we rejected. These are the answers to "why did you do it this way?"

### D1. Modular monolith, not microservices
One Spring Boot app with feature packages (`auth`, `catalog`, `order`, `outbox`, `fulfillment`, `common`).
All data is in one PostgreSQL database, so placing an order and reserving stock is **one ACID transaction**.
*Rejected:* separate order and inventory services, which would need a saga (reserve → confirm/compensate) and add
failure modes like partial reservation, with no benefit at this scale. The fulfillment consumer talks to the rest
of the app only through Kafka, so it is the natural first piece to extract if the system grew.

### D2. Oversell prevention: conditional atomic UPDATE + CHECK constraint
`UPDATE inventory SET available = available - :q WHERE product_id = :id AND available >= :q` returns 1 or 0 rows.
PostgreSQL row-locks the row and re-evaluates the `WHERE` against the latest committed version, so two buyers of the
last unit cannot both succeed. `CHECK (available_quantity >= 0)` is a backstop.
*Rejected:* read-then-write in Java (lost updates); `SELECT ... FOR UPDATE` then update (two round trips, same
outcome); optimistic `@Version` (retries storm under contention on hot products).

### D3. Deadlock avoidance: lock rows in ascending product id order
Multi-item orders reserve lines sorted by `product_id`; cancellation releases in the same order (`@OrderBy("productId")`).
Two transactions can then never hold locks in opposite orders, which is the classic deadlock cycle.

### D4. Idempotency key stored on the order row
`POST /api/orders` requires `Idempotency-Key`. `UNIQUE (user_id, idempotency_key)` plus a SHA-256 hash of the
canonicalized request (lines sorted, so item order doesn't matter).
- Same key + same body → original order, HTTP 200, `Idempotent-Replayed: true`.
- Same key + different body → 422 `idempotency-key-reused`.
- Concurrent duplicates: the order row is inserted and flushed **before** any stock is touched; the loser blocks
  on the unique index until the winner commits, gets a constraint violation, its transaction rolls back, and it
  returns the winner's order from a fresh read.
- `placeOrder` is deliberately **not** `@Transactional`; it uses a `TransactionTemplate` for the inner write so the
  failed transaction is fully rolled back before the winner is read.
*Rejected:* Redis-based idempotency (a cache must never be the source of truth for correctness); a generic
idempotency table (only one endpoint needs it; the unique constraint on the order row is simpler).
Keys are scoped per user so one customer cannot collide with (or probe) another's keys.

### D5. Order state transitions are compare-and-set UPDATEs
`UPDATE orders SET status = :to WHERE id = :id AND status = 'PENDING'`. Cancel and fulfillment-confirm can race;
exactly one sees 1 row updated. Cancel → 409 if it lost; confirm → logged no-op.

### D6. Inventory is a separate table from products
Stock rows are written on every order; product rows rarely change. Separating them keeps catalog caching free of
stock churn, and stock row locks never block catalog edits.

### D7. Money as `long` cents, times as `Instant`/`timestamptz` in UTC; unit price snapshotted on order items
No floating-point money. Later price changes don't rewrite order history (tested).

### D8. Stateless JWT (HS256) with Spring Security's resource server
Spring's built-in `NimbusJwtEncoder/Decoder` — no third-party JWT library. 15-minute tokens, `sub` = user id,
`role` claim mapped to `ROLE_*`. Issuer is validated. The secret has **no default** and must be ≥ 32 bytes, or the app
refuses to start. All URL authorization rules live in `SecurityConfig` so they can be audited in one place.
Login returns the same 401 for unknown email and wrong password, and does a dummy BCrypt check for unknown emails so
response time doesn't reveal which accounts exist. Customers loading someone else's order get **404, not 403**,
so order ids can't be probed. Self-registration always creates `CUSTOMER`; admins come from bootstrap config.
*Known limitation:* no refresh tokens or revocation (a token stays valid until it expires).

### D9. Errors are RFC 9457 Problem Details with a stable `code`
One `@RestControllerAdvice`. Validation errors include a field list. Database connectivity errors map to 503.
Unexpected errors return a generic 500 without internals. 401/403 from the security filter chain use the same format.

### D10. Readiness depends only on PostgreSQL
Found when the first integration run returned 503 from `/actuator/health`: the Redis health indicator was DOWN.
Redis is a cache with a database fallback and Kafka is buffered by the outbox, so neither should take an instance
out of a load balancer. `/actuator/health/readiness` includes only `readinessState` and `db`; Redis and Kafka
status remain visible in the full `/actuator/health` (admin).

### D11. Transactional outbox for Kafka events (Milestone 5)
`OrderPlaced` / `OrderCancelled` rows are inserted into `outbox_events` by `OutboxWriter` **in the same transaction** as
the order change (`@Transactional(propagation = MANDATORY)` so it can't be called outside one). `OutboxPublisher`
polls every 500 ms: `SELECT ... FOR UPDATE SKIP LOCKED LIMIT 100`, sends asynchronously, waits for acks in order, marks
acknowledged rows `published_at`, and on the first failure records `attempts`/`last_error` and stops the batch.
- *Why not send to Kafka in the request?* "Commit DB, then send" loses events if the process dies between the two;
  "send, then commit" publishes events for orders that rolled back. The outbox makes both atomic with one DB commit.
- *Delivery guarantee:* at-least-once (a crash after the ack but before the UPDATE re-sends). Consumers deduplicate.
- *Kafka down:* producer `max.block.ms=5000`, `delivery.timeout.ms=10000`; if a send fails synchronously the batch stops
  immediately so the publisher doesn't block once per row. Orders keep succeeding because they only touch PostgreSQL.
- *Multiple instances:* `SKIP LOCKED` lets instances share the work without sending the same row concurrently.
- *Ordering:* key = order id → one partition per order; oldest-first; batch stops at the first failure. Cross-instance
  ordering is not strictly guaranteed, which is acceptable because the consumer's status compare-and-set makes
  out-of-order `OrderPlaced` after `OrderCancelled` harmless.
- *Growth:* published rows are deleted after 7 days by an hourly job; a partial index covers only unpublished rows.
- *Rejected:* Debezium/CDC (an extra platform to run for one table); Kafka transactions (don't span PostgreSQL).
- Implementation note: the outbox uses `JdbcClient` rather than JPA — it needs `FOR UPDATE SKIP LOCKED`, a `jsonb`
  cast and bulk updates, which are clearer in SQL. `JpaTransactionManager` shares the same connection/transaction.

### D12. Idempotent consumer and error handling (Milestone 5)
`FulfillmentConsumer` (Kafka listener, group `fulfillment`, 3 threads for 3 partitions) parses the event and calls
`FulfillmentService.handle`, which inserts the event id into `processed_events` (`ON CONFLICT DO NOTHING`) and confirms
the order with the compare-and-set UPDATE — **in one transaction**. Duplicate → 0 rows inserted → skipped.
Error handling (`DefaultErrorHandler`):
- malformed JSON → not retryable → `order-events.DLT` immediately;
- database unavailable → retry the same record every 2 s indefinitely (an outage shouldn't fill the DLT);
- anything else (e.g. `OrderPlaced` for an order that doesn't exist) → 3 retries at 200/400/800 ms → DLT.
Retries are blocking per partition; non-blocking retry topics were rejected as more moving parts and they break
per-order ordering.

### D13. Concurrency verification through real parallel HTTP (Milestone 3)
`ConcurrencyIT` fires N requests at the running app through a ready/start latch pair (`race(...)`): every thread
parks on the start gate, then all are released at once so the requests genuinely overlap in PostgreSQL. It goes
through HTTP rather than calling services directly so the whole stack (transactions, exception translation, error
mapping) is under test. The five races and what each one proves:

| Test | Race | Guarantee under test |
|---|---|---|
| `concurrentOrdersNeverOversellStock` | 50 buyers, 10 units | conditional `UPDATE ... WHERE available_quantity >= :q` (D2): exactly 10 × 201, 40 × 409 `insufficient-stock`, stock 0, ordered quantity = 10 |
| `concurrentMultiItemOrdersInOppositeOrderNeverDeadlock` | 40 two-item orders, half listing A,B and half B,A | ascending-`product_id` lock order (D3): all 201, exact final stock |
| `concurrentDuplicateIdempotencyKeyCreatesExactlyOneOrder` | 20 requests, same key and body | `UNIQUE (user_id, idempotency_key)` + replay after rollback (D4): one 201, 19 × 200 with `Idempotent-Replayed: true`, one order row, stock reserved once |
| `concurrentCancellationsRestoreStockAtMostOnce` | 10 cancels of one order (plus the fulfillment consumer racing to confirm) | compare-and-set transition (D5): at most one cancel wins; stock is restored exactly once, or not at all if confirmation won |
| `concurrentRestocksAndOrdersKeepInventoryConsistent` | 20 `+1` restocks vs 20 one-unit orders on an empty product | no lost updates: final stock = restocks − successful orders, never negative |

**Does the test actually catch the bug?** Checked by mutation on 2026-12-04: with the `.sorted(...)` call removed from
`OrderService.createOrder`, one `ConcurrencyIT` run failed `concurrentMultiItemOrdersInOppositeOrderNeverDeadlock`
(several 500 responses; the log showed 116 `ERROR: deadlock detected` lines, surfaced by Spring as
`CannotAcquireLockException`). With the sort restored the test passes. Command:
`./mvnw verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ConcurrencyIT` (in WSL2 Ubuntu on the
owner's Windows 11 machine).

**Stability:** the same command was run 5 times in a row on 2026-12-04: 5/5 green.

### D14. Container image, Compose stack and CI (Milestone 6)
**Dockerfile** (multi-stage):
- Build stage `eclipse-temurin:21-jdk` runs `./mvnw package -DskipTests` with a BuildKit cache mount for `~/.m2`, so
  dependencies are downloaded once per machine but never stored in an image layer. Tests are skipped in the image build
  because the integration tests need Docker themselves; CI runs them as a separate job.
- Runtime stage `eclipse-temurin:21-jre-alpine`: JRE only (no JDK, Maven or sources), runs as an unprivileged `app`
  user. Exec-form `ENTRYPOINT` makes `java` PID 1, so `docker stop`'s SIGTERM reaches the JVM and triggers Spring's
  graceful shutdown. `-XX:MaxRAMPercentage=75` because the JVM's default heap is only 25% of the container limit.
- *Rejected:* Spring Boot layered-jar extraction (better layer caching on redeploys, but more Dockerfile to explain
  for no measurable benefit here); Jib / buildpacks (another tool instead of a readable Dockerfile).

**docker-compose.yml**: PostgreSQL 17, Redis 7, Kafka 4.2.2 (single KRaft node) and the app, each with a health check.
The app starts only after the three dependencies are healthy, and its own health check is
`/actuator/health/readiness`, so `docker compose up --wait` returns only when the app can actually serve orders.
- Kafka has two client listeners: `kafka:19092` for containers and `localhost:<KAFKA_HOST_PORT>` for tools on the
  host. A Kafka client connects to whatever address the broker *advertises*, so one address can't serve both.
- Credentials are labelled dev-only defaults, overridable through environment variables. Host ports are overridable
  (`POSTGRES_HOST_PORT`, `REDIS_HOST_PORT`, `KAFKA_HOST_PORT`, `APP_HOST_PORT`) because the owner's machine already
  had another project's PostgreSQL and Redis on 5432/6379.

**scripts/smoke-test.sh**: drives the running stack over HTTP — readiness, bootstrap-admin login, create a product
(5 units), register a customer, place an order (stock → 3), then poll until the order is `CONFIRMED`, which proves the
outbox → Kafka → consumer path works inside Compose, not just in Testcontainers.

**GitHub Actions** (`.github/workflows/ci.yml`), on pushes to `main`, pull requests and manual runs, two parallel jobs:
1. `./mvnw -B -ntp verify` on `ubuntu-latest` with Temurin 21 and the Maven cache. Testcontainers uses the runner's
   Docker engine. Surefire/Failsafe reports are uploaded when it fails.
2. `docker compose up --build --wait`, then the smoke test; service logs are printed on failure; the stack is always
   torn down.

**Verified locally on 2026-12-05** (WSL2 Ubuntu, Docker Engine 29.10.1, Compose v5.8.1, on the owner's Windows 11
machine), with host ports moved to 15432/16379/19092/18080:
- `docker compose up --build --detach --wait` → all four services healthy; app started in 19.5 s.
- `scripts/smoke-test.sh http://localhost:18080` → PASS (order placed, stock 5 → 3, order `CONFIRMED`). Run twice.
- `/swagger-ui.html` → 302 → 200; `/v3/api-docs` → 200.
- `docker compose stop app` → log shows "Commencing graceful shutdown" … "Graceful shutdown complete".
- Container runs as `uid=100(app)`.
- `shellcheck` (smoke script), `actionlint` (workflow), `docker compose config` → clean.

---

## 3. Mistakes caught by tests (and what they teach)

| Found by | Problem | Fix |
|---|---|---|
| First compile | Wrong packages for `AccessDeniedHandler` and Spring Data 4's `PropertyReferenceException` | Imports corrected. |
| `TokenServiceTest` | `Jwt.getIssuer()` throws for a non-URL issuer | Read the raw claim. |
| First integration run (Hibernate `ddl-auto: validate`) | Migration declared `request_hash CHAR(64)` but the entity maps `String` → `VARCHAR` | Column changed to `VARCHAR(64)`. V1 had never been applied to a persistent database, so it was edited in place; after the first real deployment, schema changes must be new migrations only. Lesson: `validate` mode is what catches entity/schema drift at startup. |
| First integration run | `/actuator/health` 503 because Redis was DOWN | Readiness group (D10). |
| Code review while writing | `@Modifying(clearAutomatically = true)` on the stock reservation would detach the just-persisted order inside the same transaction | Reservation query does not clear the persistence context; queries that do clear are followed by an explicit re-read. |
| Preparing CI (Milestone 6) | `mvnw` was committed with file mode `100644` (created on Windows). It runs locally, but `./mvnw` on a Linux CI runner fails with "permission denied" | `git update-index --chmod=+x mvnw`; same for `scripts/smoke-test.sh`. |
| `shellcheck` on the smoke test | `curl ... \| grep -q` under `set -o pipefail`: `grep -q` exits at the first match, `curl` can then die of SIGPIPE, and the pipeline fails at random even though the app is up (SC2337) | Parse the full response instead of grepping it. |

---

## 4. Milestone status

| # | Milestone | Status | Evidence |
|---|---|---|---|
| 0 | Design, CLAUDE.md, scaffold | Done | `CLAUDE.md`, `docs/DESIGN.md` |
| 1–2 | Minimal end-to-end + auth | Done | `AuthIT`, `CatalogIT`, `OrderIT`, unit tests |
| 3 | Concurrency verification | Done | `ConcurrencyIT` (5 races, 5/5 repeated runs, mutation check — D13) |
| 4 | Redis cache with outage fallback | Done | `ProductCacheIT`, `RedisUnavailableIT`, `CacheErrorHandlerTest` |
| 5 | Outbox → Kafka → idempotent consumer | Done | `OutboxFulfillmentIT`, `KafkaOutageRecoveryIT`, `ConsumerErrorHandlingConfigTest` |
| 6 | Dockerfile, Compose stack, CI | Done | D14; first GitHub Actions run (#47556643440, 2026-12-05, commit `b599282`) green: verify job 20 unit + 42 integration tests in 2m25s, Compose smoke-test job PASS in 1m28s |
| 7 | Benchmarks | Not started | |
| 8 | README, interview study guide, final review | README done; study guide and review not started | README claims each map to a named test; its curl walkthrough was run verbatim against a fresh `docker compose` stack on 2026-12-06 and every response matched the text. Untested behaviour is listed under "Known limitations". |

All of the above verified together on 2026-12-04: `./mvnw verify` in WSL → 20 unit + 42 integration tests, 0 failures.
