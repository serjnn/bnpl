# Ledger Service (`ledger-service`)

Port **`8084`** · PostgreSQL schema **`ledger_schema`** · Double-entry General Ledger (GL) microservice with PostgreSQL append-only immutability enforcement, MDR revenue/receivables accounting, compensating reversals, and ShedLock-coordinated bidirectional payment reconciliation.

---

## 1. Responsibilities & Core Invariants

- **Strict Double-Entry Accounting:** Every `JournalEntryEntity` must satisfy `SUM(DEBIT) == SUM(CREDIT)` (`BigDecimal`, `NUMERIC(19,2)`, `RoundingMode.HALF_UP`) and enforce `amount > 0` (`UnbalancedJournalEntryException` -> `422`).
- **Database-Enforced Append-Only Immutability:** `002-r4-ledger-hardening.sql` installs PostgreSQL triggers (`trg_journal_entries_immutable`, `trg_ledger_lines_immutable` calling `forbid_ledger_mutation()`) blocking all `UPDATE` and `DELETE` statements on `journal_entries` and `ledger_lines`, and revokes `UPDATE, DELETE` from runtime role `ledger_app`.
- **Compensating Reversals:** Entries are corrected only via append-only compensating `REVERSED` journal entries referencing `reversed_entry_id UNIQUE`, preventing double reversals (`DuplicateReversalException` -> `409`).
- **Chart of Accounts & Postings (`DoubleEntryLedgerService`):**
  - `ORDER_AUTHORIZED`:
    - `DEBIT  ASSET_RECEIVABLES` (`totalAmount`)
    - `CREDIT LIABILITY_MERCHANT_PAYABLE` (`totalAmount - mdrFee`)
    - `CREDIT REVENUE_MDR_FEE` (`totalAmount * mdrRate`, default `0.04`, when `> 0`)
  - `PAYMENT_SETTLED`:
    - `DEBIT  ASSET_ACQUIRING_CLEARING` (`settledAmount`)
    - `CREDIT ASSET_RECEIVABLES` (`settledAmount`)
- **Bidirectional Reconciliation (`ReconciliationJob`):** Protected by Redis ShedLock (`nightlyReconciliationLock`), uses a `60s` snapshot lag (`asOf`), keyset pagination, SQL `SUM` clearing aggregations, and soft-quarantine isolation (`reconciliation_quarantine`) without opening `@Transactional` across HTTP calls to `payment-service`.

---

## 2. Architecture & Transaction Boundaries

```
Kafka: bnpl.orders.events (ORDER_AUTHORIZED)
  └─► LedgerOrderEventListener -> DoubleEntryLedgerService.recordOrderAuthorized (@Transactional)
        └─ Claim processed_events -> Post balanced GL entry (Receivables vs Merchant Payable + MDR)

Kafka: bnpl.payments.results (PAYMENT_SETTLED)
  └─► LedgerPaymentEventListener -> DoubleEntryLedgerService.recordPaymentSettled (@Transactional)
        └─ Claim processed_events -> Post clearing vs receivables GL entry

ShedLock Cron (02:30 daily) OR POST /v1/ledger/reconciliation/run (202 Accepted)
  └─► ReconciliationJob.executeReconciliationAsOf(now - 60s)   [NO outer DB @Transactional]
        ├─ Sweep 1 (payment -> ledger):
        │    GET payment-service /internal/v1/payments/settled-orders (keyset, @CircuitBreaker)
        │    └─ ReconciliationTransactionService.reconcileOrderBatch (@Transactional)
        │         └─ SQL SUM(ASSET_ACQUIRING_CLEARING) mismatch -> quarantine + metric increment
        ├─ Sweep 2 (ledger -> payment):
        │    Keyset load clearing sums asOf -> POST /internal/v1/payments/settled-orders/lookup
        │    └─ Detect orphan/phantom ledger clearing entries -> quarantine + metric increment
        └─ Sweep 3 (double-entry audit):
             Keyset load journal_entries -> verify SUM(DEBIT) == SUM(CREDIT)
```

---

## 3. Database Schema & Liquibase Migrations

- **Master Changelog:** [`db.changelog-master.yaml`](src/main/resources/db/changelog/db.changelog-master.yaml)
- **Migrations:**
  - [`001-init-ledger-schema.sql`](src/main/resources/db/changelog/changes/001-init-ledger-schema.sql)
  - [`002-r4-ledger-hardening.sql`](src/main/resources/db/changelog/changes/002-r4-ledger-hardening.sql)
- **PostgreSQL Roles:** Runtime app uses `ledger_app`; Liquibase schema owner uses `ledger_migrator`.

| Table (`ledger_schema`) | Key Columns | Constraints & Indexes |
| --- | --- | --- |
| `ledger_accounts` | `id`, `code`, `type` | `PK (id)`, `UNIQUE (code)`. Seeded: `ASSET_RECEIVABLES`, `LIABILITY_MERCHANT_PAYABLE`, `REVENUE_MDR_FEE`, `ASSET_ACQUIRING_CLEARING` |
| `journal_entries` | `id`, `reference_id`, `event_type`, `status`, `reversed_entry_id`, `currency` (`DEFAULT 'RUB'`), `created_at` | `PK (id)`, `UNIQUE FK (reversed_entry_id)`, `CHECK (char_length(currency) = 3)`, `idx_journal_entries_posted` (`WHERE status = 'POSTED'`), `idx_journal_entries_ref_created`; immutable triggers |
| `ledger_lines` | `id`, `journal_entry_id`, `account_id`, `direction`, `amount` (`NUMERIC(19,2)`) | `PK (id)`, `FK (journal_entry_id)`, `FK (account_id)`, `CHECK (amount > 0)`, `CHECK (direction IN ('DEBIT','CREDIT'))`, covering index `idx_ledger_lines_account_entry`; immutable triggers |
| `reconciliation_quarantine` | `id`, `order_id`, `expected_amount`, `actual_amount`, `reason`, `status`, `resolved_by`, `resolution_notes`, `resolved_at`, `version`, `created_at` | `PK (id)`, `idx_quarantine_status_order`, keyset index `idx_quarantine_cursor (status, created_at DESC, id DESC)` |
| `processed_events` | `event_id`, `processed_at` | `PK (event_id)` (inbox deduplication) |

---

## 4. Security & Access Control

Configured in [`LedgerSecurityConfig.java`](src/main/java/com/bnpl/ledger/config/LedgerSecurityConfig.java) using `BnplSecurityFilterFactory`:

| Path Pattern | Required Role / Access |
| --- | --- |
| `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info` | `permitAll` |
| `/v1/ledger/**` | `ROLE_INTERNAL_SERVICE` or `ROLE_ADMIN` |
| Any other route | `authenticated()` |

**Outbound Service Auth (`RestClientConfig`):** `paymentReconciliationRestClient` registers `BnplSecurityClientHttpSupport.serviceAuthInterceptor("ledger-service", ...)` to send short-lived HMAC-SHA256 JWTs (`ROLE_INTERNAL_SERVICE`) when querying `payment-service` `/internal/v1/payments/settled-orders*`.

---

## 5. REST API Reference

Controller: [`LedgerController.java`](src/main/java/com/bnpl/ledger/controller/LedgerController.java) · Exception handler: [`LedgerExceptionHandler.java`](src/main/java/com/bnpl/ledger/controller/LedgerExceptionHandler.java)

All `/v1/ledger/**` routes require an `INTERNAL_SERVICE` or `ADMIN` JWT.

| Method & Path | Query / Body | Response / Status |
| --- | --- | --- |
| `GET /v1/ledger/entries/{orderId}` | Path `orderId` (UUID) | `200 OK` -> `List<JournalEntryResponse>` |
| `GET /v1/ledger/accounts` | — | `200 OK` -> `List<AccountBalanceResponse>` (`code`, `type`, `totalDebit`, `totalCredit`) |
| `GET /v1/ledger/quarantine` | `status=OPEN`, `lastCreatedAt`, `lastId`, `limit=50` (`1..500`) | `200 OK` -> `List<QuarantineItemResponse>` (keyset paginated) |
| `PATCH /v1/ledger/quarantine/{id}/resolve` | `ResolveQuarantineRequest(resolvedBy, notes)` (`@Valid`) | `200 OK` -> `QuarantineItemResponse` |
| `POST /v1/ledger/reconciliation/run` | — | `202 Accepted` `{ "status": "ACCEPTED", "message": "..." }` (runs async on `reconciliationExecutor`) |
| `POST /v1/ledger/entries/{entryId}/reverse` | Path `entryId` (UUID) | `200 OK` -> compensating `REVERSED` `JournalEntryResponse` |

### Error Codes (`ProblemDetail` / `ApiErrorResponse`)

| Exception | HTTP Status | `errorCode` |
| --- | --- | --- |
| `MethodArgumentNotValidException` | `400 Bad Request` | `VALIDATION_ERROR` |
| `ConstraintViolationException` | `400 Bad Request` | `CONSTRAINT_VIOLATION` |
| `IllegalArgumentException` | `400 Bad Request` | `BAD_REQUEST` |
| `QuarantineNotFoundException` | `404 Not Found` | `QUARANTINE_NOT_FOUND` |
| `DuplicateReversalException` / `ImmutableLedgerException` | `409 Conflict` | `DUPLICATE_REVERSAL` / `IMMUTABLE_LEDGER` |
| `UnbalancedJournalEntryException` | `422 Unprocessable Entity` | `UNBALANCED_JOURNAL_ENTRY` |
| Unhandled `Exception` | `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` |

### Quick `curl` Examples
```bash
# View journal entries for an order
curl -s http://localhost:8084/v1/ledger/entries/<ORDER_UUID> \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT"

# View trial balance by GL account
curl -s http://localhost:8084/v1/ledger/accounts \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT"

# Trigger async reconciliation run & inspect open quarantines
curl -i -X POST http://localhost:8084/v1/ledger/reconciliation/run \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT"
curl -s "http://localhost:8084/v1/ledger/quarantine?status=OPEN&limit=50" \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT"
```

---

## 6. Kafka Integration & Scheduled Jobs

### Consumers (`LedgerKafkaConfig` + `BnplKafkaErrorHandling`)
- **`LedgerOrderEventListener`:** Consumes `bnpl.orders.events` (`groupId = "ledger-service-orders-group"`), processes `EventTypes.ORDER_AUTHORIZED`.
- **`LedgerPaymentEventListener`:** Consumes `bnpl.payments.results` (`groupId = "ledger-service-payments-group"`), processes `EventTypes.PAYMENT_SETTLED` (ignores `PAYMENT_FAILED`).
- **Retries & DLQ:** Exponential backoff (`bnpl.kafka.retry.*`: `1000ms`, `x4.0`, max `16000ms`, `3` retries) routing exhausted failures to `bnpl.dlq`.

### Scheduled Reconciliation (`LedgerSchedulingConfig` + `ShedLockConfig`)
- **Cron:** `ReconciliationJob.executeReconciliation()` runs on `${bnpl.ledger.reconciliation-cron:0 30 2 * * ?}` under Redis ShedLock key `bnpl:shedlock` / `nightlyReconciliationLock` (`lockAtMostFor = 10m`, `lockAtLeastFor = 10s`), toggled by `bnpl.scheduling.enabled`.

---

## 7. Configuration Reference

Defined in [`application.yml`](src/main/resources/application.yml) and [`LedgerProperties.java`](src/main/java/com/bnpl/ledger/config/LedgerProperties.java):

| Property | Env / Default | Purpose |
| --- | --- | --- |
| `server.port` | `8084` | HTTP server port |
| `spring.datasource.*` | `ledger_app` / `LedgerAppPass2026!` | Runtime PostgreSQL pool (`open-in-view: false`, `statement_timeout=5000ms`) |
| `spring.liquibase.*` | `ledger_migrator` / `LedgerMigratorPass2026!` | Liquibase migration credentials (`default-schema: ledger_schema`) |
| `spring.data.redis.*` | `localhost:6379` / `2000ms` | Redis ShedLock backend |
| `bnpl.ledger.mdr-rate` | `0.04` | Merchant Discount Rate fee share (`0.00..1.00`) |
| `bnpl.ledger.payment-service-url` | `http://localhost:8082` | Base URL for Payment reconciliation endpoints |
| `bnpl.ledger.reconciliation-cron` | `0 30 2 * * ?` | Nightly reconciliation schedule |
| `bnpl.ledger.reconciliation-batch-size` | `50` | Keyset page size across reconciliation sweeps |
| `bnpl.ledger.timeout-ms` | `5000` | HTTP connect/read timeout for `payment-service` calls |
| `resilience4j.circuitbreaker.instances.paymentService` | `slidingWindowSize=10`, `failureRateThreshold=50%`, `waitDuration=15s` | Circuit breaker guarding Payment reconciliation calls |
| `bnpl.kafka.retry.*` | `1000ms`, `4.0`, `16000ms`, `3` | Kafka consumer retry backoff before `bnpl.dlq` |
| `bnpl.security.internal-auth-secret` | `INTERNAL_AUTH_SECRET` | Shared HMAC secret for internal service/admin JWTs |

---

## 8. Observability & Testing

- **Health & Metrics Endpoints:** `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`, `/actuator/info`.
- **Custom Business Metrics (`ReconciliationTransactionService`):**
  - `bnpl.reconciliation.quarantined` (Counter, tags: `direction`, `reason`)
- **Running Locally & Tests:**
  ```bash
  # Build & run ledger-service unit + Testcontainers suite (10 tests)
  mvn test -pl common-contracts,ledger-service -am -B

  # Run service locally (requires infra from root docker-compose.yml)
  mvn spring-boot:run -pl ledger-service
  ```
- **Test Suites (`10` tests):**
  - `DoubleEntryLedgerServiceTest`
  - `ReconciliationJobTest`
  - `LedgerIntegrationTest` (Testcontainers PostgreSQL)
  - `LedgerHardeningIntegrationTest` (Testcontainers PostgreSQL — DB immutability triggers, reversals, quarantine cursor)
  - `LedgerKafkaDlqIntegrationTest` (Testcontainers PostgreSQL + Kafka)
