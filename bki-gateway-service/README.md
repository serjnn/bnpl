# BKI Gateway Service (`bki-gateway-service`)

Port **`8086`** · PostgreSQL schema **`bki_schema`** · Credit Bureau (218-FZ) integration service providing deterministic mock credit reports for underwriting and ShedLock-coordinated nightly batch reporting with GOST R 34.10-2012 (mock) XML signing.

---

## 1. Responsibilities & Core Invariants

- **Synchronous 218-FZ Credit Report Lookup:** Serves `POST /internal/v1/bki/credit-report` via `MockBkiCreditReportService`, returning deterministic obligation, credit score, and overdue counts keyed by passport suffix (`NBKI_MOCK_218FZ`) without logging raw passport numbers.
- **Event-Driven Export Queue (`bki_export_queue`):** Consumes order and contract lifecycle events (`bnpl.orders.events`, `bnpl.contracts.events`), deduplicating via `bki_schema.processed_events` before queueing PCI-free JSONB payloads.
- **Batch Export & Strict Transaction Boundaries (`BkiBatchExportJob`):**
  1. Keyset-paginates due `PENDING` queue items (`next_attempt_at <= now`) ordered by `(next_attempt_at, id)`.
  2. Deduplicates distinct `userId`s per batch and fetches full PII in a single batch HTTP call to `customer-profile-service` *strictly outside `@Transactional`* (protected by Resilience4j `@CircuitBreaker(name = "customerProfileService")`).
  3. Builds `<SignedBkiPackage>` XML (`<BkiReport218FZ>` + HMAC-based `<GostSignature algorithm="GOST-R-34.10-2012-MOCK">`), records `export_batch_id` + `gost_digest` + `exported_at`, or schedules exponential retry backoff (`maxRetries=5`, `retryBaseSeconds=60`).

---

## 2. Architecture & Transaction Boundaries

```
risk-scoring-service (INTERNAL_SERVICE JWT)
  └─► POST /internal/v1/bki/credit-report
        └─► MockBkiCreditReportService (stateless, zero DB I/O)

Kafka: bnpl.orders.events / bnpl.contracts.events
  └─► BkiContractEventListener -> BkiQueueTransactionService.enqueueEvent (@Transactional)
        └─ Claim processed_events -> Insert bki_export_queue (status=PENDING)

ShedLock Cron (03:00 daily) OR POST /v1/bki/export/run (202 Accepted)
  └─► BkiBatchExportJob.executeBatchExport()   [NO outer DB @Transactional]
        ├─ 1. @Transactional read: keyset batch PENDING (next_attempt_at <= now)
        ├─ 2. HTTP POST customer-profile-service /internal/v1/profiles/batch-pii (JWT + CircuitBreaker)
        ├─ 3. GostXmlExportBuilder.buildSignedXmlPackage(...) outside Tx
        └─ 4. @Transactional update per item: markExported or recordExportFailure (backoff)
```

---

## 3. Database Schema & Liquibase Migrations

- **Migrations:**
  - [`001-init-bki-schema.sql`](src/main/resources/db/changelog/changes/001-init-bki-schema.sql)
  - [`002-r4-bki-hardening.sql`](src/main/resources/db/changelog/changes/002-r4-bki-hardening.sql)
- **PostgreSQL Roles:** Runtime app uses `bki_app`; Liquibase schema owner uses `bki_migrator`.

| Table (`bki_schema`) | Key Columns | Constraints & Indexes |
| --- | --- | --- |
| `bki_export_queue` | `id`, `contract_id`, `user_id`, `event_type`, `payload` (`JSONB`), `status`, `retry_count`, `next_attempt_at`, `last_error`, `export_batch_id`, `gost_digest`, `exported_at`, `version`, `created_at` | `PK (id)`, optimistic `@Version`, partial due cursor `idx_bki_export_due_cursor (next_attempt_at, id) WHERE status = 'PENDING'`, list cursor `idx_bki_export_status_cursor (status, created_at DESC, id DESC)` |
| `processed_events` | `event_id`, `processed_at` | `PK (event_id)` (inbox deduplication) |

---

## 4. Security & Access Control

Configured in [`BkiSecurityConfig.java`](src/main/java/com/bnpl/bki/config/BkiSecurityConfig.java) using `BnplSecurityFilterFactory`:

| Path Pattern | Required Role / Access |
| --- | --- |
| `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info` | `permitAll` |
| `/internal/**`, `/v1/bki/**` | `ROLE_INTERNAL_SERVICE` or `ROLE_ADMIN` |
| Any other route | `authenticated()` |

**Outbound Service Auth (`RestClientConfig`):** Uses `BnplSecurityClientHttpSupport.serviceAuthInterceptor("bki-gateway-service", ...)` when calling `customer-profile-service` `/internal/v1/profiles/batch-pii`.

---

## 5. REST API Reference

Controller: [`BkiController.java`](src/main/java/com/bnpl/bki/controller/BkiController.java) · Exception handler: [`BkiExceptionHandler.java`](src/main/java/com/bnpl/bki/controller/BkiExceptionHandler.java)

All `/internal/**` and `/v1/bki/**` routes require an `INTERNAL_SERVICE` or `ADMIN` JWT.

| Method & Path | Request / Query | Response / Status |
| --- | --- | --- |
| `POST /internal/v1/bki/credit-report` | `@Valid CreditReportRequest(userId, passportNumber)` | `200 OK` -> `CreditReportResponse` (`source: "NBKI_MOCK_218FZ"`) |
| `POST /v1/bki/export/run` | — | `202 Accepted` -> `BkiExportRunResponse("ACCEPTED", 0, 0, [])` (async on `bkiExportExecutor`) |
| `GET /v1/bki/queue` | `status` (optional), `lastCreatedAt`, `lastId`, `limit=50` (`1..200`) | `200 OK` -> `List<BkiQueueItemResponse>` (keyset paginated) |

### Deterministic Mock Rules (`MockBkiCreditReportService`)

| Normalized Passport Suffix | Monthly Obligations | Credit Score | Active Loans | Overdue Count |
| --- | --- | --- | --- | --- |
| `9999` | `90000.00` | `480` | `5` | `2` |
| `8888` | `60000.00` | `610` | `3` | `0` |
| `7777` | `35000.00` | `420` | `2` | `1` |
| Any other | `15000.00` | `760` | `1` | `0` |

### Error Codes (`ProblemDetail` / `ApiErrorResponse`)

| Exception | HTTP Status | `errorCode` |
| --- | --- | --- |
| `MethodArgumentNotValidException` | `400 Bad Request` | `VALIDATION_ERROR` |
| `IllegalArgumentException` / `ConstraintViolationException` | `400 Bad Request` | `BAD_REQUEST` |
| Unhandled `Exception` | `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` |

### Quick `curl` Examples
```bash
# Request synchronous 218-FZ credit report
curl -s -X POST http://localhost:8086/internal/v1/bki/credit-report \
  -H "Authorization: Bearer $BNPL_INTERNAL_JWT" \
  -H "Content-Type: application/json" \
  -d '{"userId":"a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d","passportNumber":"4510123456"}'

# Trigger async BKI batch export & inspect queue
curl -i -X POST http://localhost:8086/v1/bki/export/run \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT"
curl -s "http://localhost:8086/v1/bki/queue?limit=20" \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT"
```

---

## 6. Kafka Integration & Scheduled Jobs

### Consumers (`BkiKafkaConfig` + `BnplKafkaErrorHandling`)
- **`bnpl.orders.events`** (`groupId = "bki-gateway-orders-group"`): consumes `ORDER_AUTHORIZED` -> enqueues `BkiEventType.CONTRACT_ISSUED` (`BkiContractIssuedPayload`).
- **`bnpl.contracts.events`** (`groupId = "bki-gateway-contracts-group"`): consumes `CONTRACT_CLOSED`, `INSTALLMENT_OVERDUE` (`OVERDUE`), `INSTALLMENT_PAID` (`INSTALLMENT_PAID`).
- **Retries & DLQ:** Uses `bnpl.kafka.retry.*` (`1000ms`, `x4.0`, max `16000ms`, `3` retries) routing failures to `bnpl.dlq`.

### Scheduled Export (`BkiSchedulingConfig` + `ShedLockConfig`)
- **Cron:** `BkiBatchExportJob.executeBatchExport()` on `${bnpl.bki.export-cron:0 0 3 * * ?}` protected by Redis ShedLock (`bnpl:shedlock` / `nightlyBkiExportLock`, `lockAtMostFor = 10m`, `lockAtLeastFor = 10s`), toggled via `bnpl.scheduling.enabled`.

---

## 7. Configuration Reference

Defined in [`application.yml`](src/main/resources/application.yml) and [`BkiProperties.java`](src/main/java/com/bnpl/bki/config/BkiProperties.java):

| Property | Env / Default | Purpose |
| --- | --- | --- |
| `server.port` | `8086` | HTTP server port |
| `spring.datasource.*` | `bki_app` / `BkiAppPass2026!` | Runtime PostgreSQL pool (`open-in-view: false`) |
| `spring.liquibase.*` | `bki_migrator` / `BkiMigratorPass2026!` | Liquibase migration credentials (`default-schema: bki_schema`) |
| `spring.data.redis.*` | `localhost:6379` / `2000ms` | Redis ShedLock backend |
| `bnpl.bki.customer-profile-url` | `http://localhost:8085` | Base URL for batch PII lookup |
| `bnpl.bki.export-cron` | `0 0 3 * * ?` | Nightly BKI export schedule |
| `bnpl.bki.export-batch-size` | `50` | Keyset batch size |
| `bnpl.bki.timeout-ms` | `3000` | HTTP timeout for `customer-profile-service` |
| `bnpl.bki.gost-signing-secret` | `BKI_GOST_SIGNING_SECRET` | HMAC secret for mocked GOST R 34.10-2012 XML signature |
| `bnpl.bki.max-retries` / `retry-base-seconds` | `5` / `60` | Export failure retry bounds |
| `resilience4j.circuitbreaker.instances.customerProfileService` | `slidingWindowSize=10`, `failureRateThreshold=50%` | Circuit breaker guarding PII Vault batch fetches |
| `bnpl.security.internal-auth-secret` | `INTERNAL_AUTH_SECRET` | Shared HMAC secret for internal service/admin JWTs |

---

## 8. Observability & Testing

- **Health & Metrics Endpoints:** `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`, `/actuator/info`.
- **Running Locally & Tests:**
  ```bash
  # Build & run bki-gateway-service unit + Testcontainers suite (5 tests)
  mvn test -pl common-contracts,bki-gateway-service -am -B

  # Run service locally (requires infra from root docker-compose.yml)
  mvn spring-boot:run -pl bki-gateway-service
  ```
- **Test Suites (`5` tests):**
  - `MockBkiCreditReportServiceTest`
  - `BkiBatchExportJobTest`
  - `BkiGatewayIntegrationTest` (Testcontainers PostgreSQL)
  - `BkiKafkaDlqIntegrationTest` (Testcontainers PostgreSQL + Kafka)
