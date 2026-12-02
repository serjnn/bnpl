# Risk Scoring Service (`risk-scoring-service`)

Port **`8087`** · PostgreSQL schema **`scoring_schema`** · Pre-authorization underwriting and regulatory PDN engine implementing Fast/Heavy tracks, fail-closed Redis Lua sliding-window velocity limits, single-flight BKI report caching, card stop-list management, and Kafka-driven cumulative exposure tracking.

---

## 1. Responsibilities & Core Invariants

- **Idempotent Underwriting (`orderId`):** `scoring_decisions.order_id` is unique; repeat calls for the same `orderId` return the persisted decision immediately without re-consuming velocity quota or BKI calls.
- **Fast Track vs. Heavy Track (`bnpl.scoring.heavy-track-threshold: 50000.00`):** Evaluates `effectiveExposure = activeExposure(userId) + orderAmount`. Orders `< 50,000.00` run `FAST_TRACK` (stop-list + velocity -> instant approval); orders `>= 50,000.00` require full `HEAVY_TRACK` KYC + BKI PDN assessment.
- **Active Card Stop-List:** Rejects stop-listed `cardBlindHash` values immediately (`score = 100`, `CARD_IN_STOP_LIST: <reason>`). Soft/reactivated entries use `active` flag and keyset cursor listing.
- **Fail-Closed Redis Sliding-Window Velocity (`VelocityCheckService`):** Atomically tracks per-user (`scoring:velocity:user:{userId}`) and per-card (`scoring:velocity:card:{cardBlindHash}`) ZSET windows (`600s`, max `5` attempts). Any Redis failure aborts fail-closed (`503 SERVICE_UNAVAILABLE`, `VELOCITY_CHECK_UNAVAILABLE`). Exceeding the limit yields `REJECTED` (`score = 200`, `VELOCITY_LIMIT_EXCEEDED`).
- **Single-Flight BKI Cache + Regulatory PDN (`HEAVY_TRACK`):**
  - Fetches authoritative decrypted passport & `monthlyIncome` from `customer-profile-service` outside `@Transactional`.
  - Reads Redis cache (`bki:credit-report:{userId}:{sha256Prefix12}`, `24h` TTL), coordinating concurrent misses via a short `bki:lock:{userId}:{prefix}` single-flight lock (`5s` TTL, Lua atomic release).
  - Computes regulatory PDN:
    $$\text{PDN} = \frac{\text{BKI Monthly Obligations} + (\text{activeExposure} / 2) + (\text{orderAmount} / 2)}{\text{monthlyIncome}}$$
  - Rejects `overdueCount > 0` (`ACTIVE_BKI_DELINQUENCY`) or `pdnRatio > maxPdnRatio` (`0.50`, `PDN_EXCEEDS_50_PERCENT`).
- **Cumulative Exposure Synchronization:** Kafka listeners update `scoring_schema.customer_exposure` on `ORDER_AUTHORIZED` (adds remaining financed principal across shares 2–4) and `INSTALLMENT_PAID` (subtracts paid amount).

---

## 2. Architecture & Transaction Boundaries

```
checkout-service (INTERNAL_SERVICE JWT)
  └─► POST /v1/scoring/evaluate   [Strictly NO outer @Transactional]
        ├─ 1. Check idempotency (order_id) & active customer_exposure + card_stop_list
        ├─ 2. VelocityCheckService -> Redis Lua ZSET sliding window (fail-closed -> 503)
        ├─ 3. FAST_TRACK (< 50,000) -> persist APPROVED & return
        └─ 4. HEAVY_TRACK (>= 50,000):
             ├─ HTTP GET customer-profile-service (/pii, @CircuitBreaker)
             ├─ Redis single-flight cache -> HTTP POST bki-gateway-service (/credit-report, @CircuitBreaker)
             ├─ Evaluate BKI delinquency + PDN <= 0.50
             └─ Persist ScoringDecisionEntity (@Transactional) + increment bnpl.scoring.decisions

Kafka: bnpl.orders.events / bnpl.contracts.events
  └─► ScoringExposureListener -> RiskScoringTransactionService (@Transactional)
        └─ Claim processed_events -> update customer_exposure.active_exposure
```

---

## 3. Database Schema & Liquibase Migrations

- **Migrations:**
  - [`001-init-scoring-schema.sql`](src/main/resources/db/changelog/changes/001-init-scoring-schema.sql)
  - [`002-r5-scoring-hardening.sql`](src/main/resources/db/changelog/changes/002-r5-scoring-hardening.sql)
- **PostgreSQL Roles:** Runtime app uses `scoring_app`; Liquibase schema owner uses `scoring_migrator`.

| Table (`scoring_schema`) | Key Columns | Constraints & Indexes |
| --- | --- | --- |
| `scoring_decisions` | `id`, `order_id`, `user_id`, `order_amount`, `track`, `pdn_ratio` (`NUMERIC(9,4)`), `score`, `decision`, `rejection_reason`, `created_at` | `PK (id)`, `UNIQUE (order_id)`, `idx_scoring_decisions_user_id` |
| `card_stop_list` | `card_blind_hash`, `reason`, `active` (`DEFAULT TRUE`), `created_at`, `updated_at` | `PK (card_blind_hash)`, partial cursor index `idx_card_stop_list_active_cursor (created_at DESC, card_blind_hash DESC) WHERE active = TRUE` |
| `customer_exposure` | `user_id`, `active_exposure` (`NUMERIC(19,2) DEFAULT 0.00`), `updated_at` | `PK (user_id)` |
| `processed_events` | `event_id`, `processed_at` | `PK (event_id)` (Kafka exposure inbox) |

---

## 4. Security & Access Control

Configured in [`ScoringSecurityConfig.java`](src/main/java/com/bnpl/scoring/config/ScoringSecurityConfig.java) using `BnplSecurityFilterFactory`:

| Path Pattern | Required Role / Access |
| --- | --- |
| `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info` | `permitAll` |
| `/v1/scoring/**` | `ROLE_INTERNAL_SERVICE` or `ROLE_ADMIN` |
| Any other route | `authenticated()` |

**Outbound Service Auth (`RestClientConfig`):** Both `bkiGatewayRestClient` and `customerProfileRestClient` attach short-lived `INTERNAL_SERVICE` JWTs via `BnplSecurityClientHttpSupport.serviceAuthInterceptor("risk-scoring-service", ...)`.

---

## 5. REST API Reference

Controller: [`RiskScoringController.java`](src/main/java/com/bnpl/scoring/controller/RiskScoringController.java) · Exception handler: [`RiskScoringExceptionHandler.java`](src/main/java/com/bnpl/scoring/controller/RiskScoringExceptionHandler.java)

All `/v1/scoring/**` endpoints require an `INTERNAL_SERVICE` or `ADMIN` JWT.

| Method & Path | Request / Query | Response / Status |
| --- | --- | --- |
| `POST /v1/scoring/evaluate` | `@Valid ScoringEvaluateRequest(orderId, userId, orderAmount > 0, cardBlindHash)` | `200 OK` -> `ScoringEvaluateResponse` |
| `POST /v1/scoring/stop-list` | `@Valid StopListRequest(cardBlindHash, reason)` | `201 Created` -> `StopListResponse` |
| `DELETE /v1/scoring/stop-list/{cardBlindHash}` | Path `cardBlindHash` | `204 No Content` |
| `GET /v1/scoring/stop-list` | `lastCreatedAt`, `lastHash`, `limit=50` (`1..200`) | `200 OK` -> `List<StopListResponse>` (keyset paginated) |

### Error Codes (`ProblemDetail` / `ApiErrorResponse`)

| Exception | HTTP Status | `errorCode` |
| --- | --- | --- |
| `MethodArgumentNotValidException` | `400 Bad Request` | `VALIDATION_ERROR` |
| `IllegalArgumentException` / `ConstraintViolationException` | `400 Bad Request` | `BAD_REQUEST` |
| `StopListEntryNotFoundException` | `404 Not Found` | `NOT_FOUND` |
| `VelocityUnavailableException` | `503 Service Unavailable` | `VELOCITY_CHECK_UNAVAILABLE` |
| Unhandled `Exception` | `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` |

### Quick `curl` Examples
```bash
# Evaluate underwriting decision
curl -s -X POST http://localhost:8087/v1/scoring/evaluate \
  -H "Authorization: Bearer $BNPL_INTERNAL_JWT" \
  -H "Content-Type: application/json" \
  -d '{
    "orderId":"2e9e4c51-6b9e-4c63-9188-44d6321899a1",
    "userId":"a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
    "orderAmount":10000.00,
    "cardBlindHash":"blind_hash_sample"
  }'

# Manage card stop-list
curl -i -X POST http://localhost:8087/v1/scoring/stop-list \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT" \
  -H "Content-Type: application/json" \
  -d '{"cardBlindHash":"stolen_card_hash","reason":"FRAUD_CHARGEBACK"}'
```

---

## 6. Kafka Integration

Consumed by [`ScoringExposureListener.java`](src/main/java/com/bnpl/scoring/listener/ScoringExposureListener.java) (`ScoringKafkaConfig` + `BnplKafkaErrorHandling`):
- **`bnpl.orders.events`** (`groupId = "risk-scoring-orders-group"`): `ORDER_AUTHORIZED` increases `active_exposure` by `remainingDebtAfterFirstShare()` (shares 2–4).
- **`bnpl.contracts.events`** (`groupId = "risk-scoring-contracts-group"`):
  - `INSTALLMENT_PAID` decrements `active_exposure` by paid amount.
  - `CONTRACT_CLOSED` and `INSTALLMENT_OVERDUE` deduplicated/acknowledged in `processed_events`.
- **Retries & DLQ:** Exponential backoff (`bnpl.kafka.retry.*`) routing exhausted failures to `bnpl.dlq`.

---

## 7. Configuration Reference

Defined in [`application.yml`](src/main/resources/application.yml) and [`ScoringProperties.java`](src/main/java/com/bnpl/scoring/config/ScoringProperties.java):

| Property | Env / Default | Purpose |
| --- | --- | --- |
| `server.port` | `8087` | HTTP server port |
| `spring.datasource.*` | `scoring_app` / `ScoringAppPass2026!` | Runtime PostgreSQL pool (`open-in-view: false`) |
| `spring.liquibase.*` | `scoring_migrator` / `ScoringMigratorPass2026!` | Liquibase migration credentials (`default-schema: scoring_schema`) |
| `spring.data.redis.*` | `localhost:6379` / `2000ms` | Redis velocity ZSET + BKI report cache & single-flight locks |
| `bnpl.scoring.heavy-track-threshold` | `50000.00` | Cumulative exposure threshold triggering Heavy Track |
| `bnpl.scoring.max-pdn-ratio` | `0.50` | Maximum allowed PDN (`50%`) |
| `bnpl.scoring.bki-cache-ttl-hours` | `24` | Redis cache TTL for BKI credit reports |
| `bnpl.scoring.velocity-window-seconds` / `max-velocity-attempts` | `600` / `5` | Sliding-window velocity limit |
| `bnpl.scoring.bki-gateway-url` / `bki-timeout-ms` | `http://localhost:8086` / `1200` | BKI Gateway base URL & HTTP timeout |
| `bnpl.scoring.customer-profile-url` / `customer-profile-timeout-ms` | `http://localhost:8085` / `800` | Customer Profile Vault base URL & HTTP timeout |
| `resilience4j.circuitbreaker.instances.*` | `bkiGatewayService`, `customerProfileService` | Circuit breakers on downstream HTTP clients |
| `bnpl.security.internal-auth-secret` | `INTERNAL_AUTH_SECRET` | Shared HMAC secret for internal service/admin JWTs |

---

## 8. Observability & Testing

- **Health & Metrics Endpoints:** `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`, `/actuator/info`.
- **Custom Business Metrics (`RiskScoringService`):**
  - `bnpl.bki.cache.requests` (Counter, tag: `result` = `hit` \| `miss`)
  - `bnpl.scoring.decisions` (Counter, tags: `track`, `decision`)
- **Running Locally & Tests:**
  ```bash
  # Build & run risk-scoring-service unit + Testcontainers suite (9 tests)
  mvn test -pl common-contracts,risk-scoring-service -am -B

  # Run service locally (requires infra from root docker-compose.yml)
  mvn spring-boot:run -pl risk-scoring-service
  ```
- **Test Suites (`9` tests):**
  - `RiskScoringServiceTest`
  - `RiskScoringIntegrationTest` (Testcontainers PostgreSQL + Redis + WireMock)
  - `ScoringExposureKafkaIntegrationTest` (Testcontainers PostgreSQL + Redis + Kafka)
