# Schedule Service (`schedule-service`)

Port **`8083`** · PostgreSQL schema **`schedule_schema`** · Microservice managing 4-installment BNPL repayment schedules, ShedLock-coordinated nightly billing, keyset cursor batching, dunning grace periods, and settlement reconciliation.

---

## 1. Responsibilities & Core Invariants

- **Repayment Plan Generation:** Consumes `ORDER_AUTHORIZED` events and generates a `PaymentScheduleEntity` paired with 4 `InstallmentEntity` rows (`installment_number` `1..4`) using `InstallmentPlanCalculator.calculate(totalAmount)`.
  - Share #1 (`dueDate = today`) is created in `PAID` status because Checkout collects the first 25% synchronously.
  - Shares #2, #3, and #4 (`dueDate = +14d`, `+28d`, `+42d`) are created in `PENDING` status; share #4 absorbs penny rounding (`totalAmount - (share1 + share2 + share3)`).
- **Consumer Idempotency (Inbox):** `ScheduleCreationService` claims `(event_id, "schedule-creation")` in `schedule_schema.processed_events` inside the creation transaction so duplicate Kafka deliveries are safely skipped.
- **Distributed Nightly Billing (ShedLock + Redis):** `NightlyBillingScheduler` runs under Redis lock `bnpl:shedlock` / `nightlyBillingLock` (`lockAtMostFor = 10m`, `lockAtLeastFor = 10s`), processing due `PENDING` installments, expired `GRACE_PERIOD` retries, and stale `PROCESSING` recoveries without cross-pod duplication.
- **Composite Keyset Cursor Pagination:** All batch queries use `(due_date, id)`, `(next_retry_at, id)`, or `(processing_started_at, id)` keysets—never `OFFSET`/`LIMIT`.
- **Optimistic Locking & Idempotent Charge Commands:** Both `PaymentScheduleEntity` and `InstallmentEntity` carry JPA `@Version`. `InstallmentStateService.markAsProcessing` derives `idempotencyKey = "billing-" + installmentId + "-v" + version` and stores a `PROCESS_PAYMENT` outbox command in the same local transaction.
- **Dunning & Overdue Lifecycle:** Failed payments increment `retry_count` and transition non-`PAID` installments through `GRACE_PERIOD` (`+1d` on retry 1, `+3d` on retry 2, `+7d` fallback) until `retry_count >= max_retries` (`3` by default), when the installment and schedule become `OVERDUE`. `PAID` installments ignore late failure callbacks.

---

## 2. Architecture & Transaction Boundaries

```
Kafka: bnpl.orders.events (ORDER_AUTHORIZED)
  └─► OrderAuthorizedListener
        └─► ScheduleCreationService.createSchedule (@Transactional)
              ├─ Claim processed_events (inbox PK event_id)
              └─ Save PaymentScheduleEntity (1) + InstallmentEntity (4) via Persistable

ShedLock Cron (nightlyBillingLock) OR POST /v1/schedules/billing/run (202 Accepted)
  └─► NightlyBillingScheduler.runNightlyBilling()   [NO outer DB @Transactional]
        ├─ Phase 1: Keyset loop over stuck PROCESSING (> 30m)
        │    └─ InstallmentStateService.recoverStuckProcessing(@Transactional) -> GRACE_PERIOD
        ├─ Phase 2: Keyset loop over PENDING (due_date <= today)
        │    └─ InstallmentStateService.markAsProcessing(@Transactional)
        │         ├─ Installment -> PROCESSING (@Version bump)
        │         └─ Outbox insert: PROCESS_PAYMENT -> bnpl.payments.commands
        ├─ Phase 3: Keyset loop over GRACE_PERIOD (next_retry_at <= now)
        │    └─ InstallmentStateService.markAsProcessing(@Transactional)
        └─ OutboxPublisherService.publishPendingMessages()  [Kafka I/O outside DB Tx]

Kafka: bnpl.payments.results (PAYMENT_SETTLED / PAYMENT_FAILED)
  └─► PaymentSettledListener
        └─► InstallmentSettlementService (@Transactional)
              ├─ PAYMENT_SETTLED -> Installment PAID, reduce remaining_debt,
              │    schedule OVERDUE->ACTIVE (if no other OVERDUE) or COMPLETED;
              │    Outbox: INSTALLMENT_PAID (+ CONTRACT_CLOSED) -> bnpl.contracts.events
              └─ PAYMENT_FAILED  -> recordPaymentFailure (+1d/+3d/+7d or OVERDUE);
                   Outbox (if OVERDUE): INSTALLMENT_OVERDUE -> bnpl.contracts.events
```

**Fetch & Transaction Discipline:** `spring.jpa.open-in-view=false`, `hibernate.default_batch_fetch_size=20`, `@ManyToOne(fetch = FetchType.LAZY)`, and explicit `JOIN FETCH` queries in `PaymentScheduleRepository` and `InstallmentRepository`. Kafka message dispatch always occurs outside database transactions via the Transactional Outbox.

---

## 3. Database Schema & Liquibase Migrations

- **Master Changelog:** [`db.changelog-master.yaml`](src/main/resources/db/changelog/db.changelog-master.yaml)
- **Migrations:**
  - [`001-init-schedule-schema.sql`](src/main/resources/db/changelog/changes/001-init-schedule-schema.sql)
  - [`002-r2-schedule-outbox-and-inbox.sql`](src/main/resources/db/changelog/changes/002-r2-schedule-outbox-and-inbox.sql)
  - [`003-r3-schedule-hardening.sql`](src/main/resources/db/changelog/changes/003-r3-schedule-hardening.sql)
- **PostgreSQL Roles:** Runtime app uses `schedule_app`; Liquibase schema owner uses `schedule_migrator`.

| Table (`schedule_schema`) | Key Columns | Constraints & Indexes |
| --- | --- | --- |
| `payment_schedules` | `id`, `order_id`, `user_id`, `total_amount`, `remaining_debt`, `card_token`, `status`, `version`, `created_at` | `PK (id)`, `UNIQUE (order_id)`, `remaining_debt` `NUMERIC(19,2)`, optimistic `@Version` |
| `installments` | `id`, `schedule_id`, `installment_number`, `amount`, `due_date`, `status`, `processing_started_at`, `retry_count`, `next_retry_at`, `max_retries` (`DEFAULT 3`), `updated_at`, `version` | `PK (id)`, `FK (schedule_id -> payment_schedules.id)`, `UNIQUE (schedule_id, installment_number)`, `idx_installments_due_cursor`, partial keyset indexes `idx_installments_pending_due_id`, `idx_installments_grace_retry`, `idx_installments_processing_stuck` |
| `outbox_messages` | `id`, `aggregate_type`, `aggregate_id`, `topic`, `payload` (`JSONB`), `headers` (`JSONB`), `status`, `retry_count`, `next_retry_at`, `claimed_by`, `claimed_at`, `last_error`, `created_at` | `PK (id)`, `idx_schedule_outbox_pending (next_retry_at, created_at) WHERE status IN ('PENDING','RETRYING')`, `idx_schedule_outbox_claimed (claimed_at) WHERE status = 'PUBLISHING'` |
| `processed_events` | `event_id`, `consumer_name`, `processed_at` | `PK (event_id)` (inbox deduplication) |

*(Note: `003-r3-schedule-hardening.sql` drops the unused JDBC `shedlock` table because distributed locking runs on Redis via `RedisLockProvider`.)*

---

## 4. Security & Access Control

Configured in [`ScheduleSecurityConfig.java`](src/main/java/com/bnpl/schedule/config/ScheduleSecurityConfig.java) using shared `BnplSecurityFilterFactory` (stateless HMAC-SHA256 JWT validation):

| Path Pattern | Required Role / Access |
| --- | --- |
| `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info` | `permitAll` |
| `GET /v1/schedules/**` | `permitAll` |
| `POST /v1/schedules/billing/run` | `ROLE_INTERNAL_SERVICE` or `ROLE_ADMIN` |
| Any other route | `authenticated()` |

`CorrelationIdFilter` propagates `X-Correlation-Id` headers and MDC context on all HTTP requests.

---

## 5. REST API Reference

Controller: [`ScheduleController.java`](src/main/java/com/bnpl/schedule/controller/ScheduleController.java) · Exception handler: [`ScheduleExceptionHandler.java`](src/main/java/com/bnpl/schedule/controller/ScheduleExceptionHandler.java)

### `GET /v1/schedules/{orderId}`
Retrieves a `ScheduleResponse` with ordered `InstallmentResponse` items (`200 OK`, or `404 Not Found` if missing).

**Response (`ScheduleResponse` + `InstallmentResponse`):**
```json
{
  "id": "d290f1ee-6c54-4b01-90e6-d701748f0851",
  "orderId": "2e9e4c51-6b9e-4c63-9188-44d6321899a1",
  "userId": "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
  "totalAmount": 100.00,
  "remainingDebt": 75.00,
  "cardToken": "tok_4111_1111_abc",
  "status": "ACTIVE",
  "version": 0,
  "createdAt": "2026-12-02T10:15:30Z",
  "installments": [
    { "id": "...", "installmentNumber": 1, "amount": 25.00, "dueDate": "2026-12-02", "status": "PAID", "version": 0 },
    { "id": "...", "installmentNumber": 2, "amount": 25.00, "dueDate": "2026-12-16", "status": "PENDING", "version": 0 }
  ]
}
```

### `POST /v1/schedules/billing/run`
Asynchronously triggers `NightlyBillingScheduler.runNightlyBilling()` on `billingTriggerExecutor` (`core=1`, `max=2`, `queue=10`) and immediately returns **`202 Accepted`**:
```json
{
  "status": "ACCEPTED",
  "message": "Nightly billing job scheduled asynchronously"
}
```

### Error Codes (`ApiErrorResponse`)

| Exception | HTTP Status | `errorCode` |
| --- | --- | --- |
| `MethodArgumentNotValidException` / `ConstraintViolationException` | `400 Bad Request` | `VALIDATION_ERROR` |
| `IllegalArgumentException` | `400 Bad Request` | `BAD_REQUEST` |
| `IllegalStateException` | `409 Conflict` | `CONFLICT` |
| `ObjectOptimisticLockingFailureException` | `409 Conflict` | `CONFLICT` |
| Unhandled `Exception` | `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` |

### Quick `curl` Examples
```bash
# Inspect schedule by orderId (public)
curl -s http://localhost:8083/v1/schedules/<ORDER_UUID>

# Trigger nightly billing run (requires INTERNAL_SERVICE or ADMIN JWT)
curl -i -X POST http://localhost:8083/v1/schedules/billing/run \
  -H "Authorization: Bearer $BNPL_ADMIN_JWT"
```

---

## 6. Kafka Integration & Scheduled Jobs

### Consumers (`ScheduleKafkaConfig` + `BnplKafkaErrorHandling`)
- **`OrderAuthorizedListener`:** Consumes `bnpl.orders.events` (`groupId = "schedule-service-orders-group"`), handles `EventTypes.ORDER_AUTHORIZED`.
- **`PaymentSettledListener`:** Consumes `bnpl.payments.results` (`groupId = "schedule-service-payments-group"`), handles `EventTypes.PAYMENT_SETTLED` and `EventTypes.PAYMENT_FAILED`.
- **Retries & DLQ:** Configured via `BnplKafkaErrorHandling` using `bnpl.kafka.retry.*` exponential backoff (`1000ms`, `x4.0`, max `16000ms`, `3` retries) before forwarding failed records to `bnpl.dlq`.

### Outbox Producers (`OutboxPublisherService`, `@Scheduled(fixedDelay = 1000)`)
- **`bnpl.payments.commands`:** `PROCESS_PAYMENT` (`ProcessPaymentCommand`) emitted when an installment enters `PROCESSING`.
- **`bnpl.contracts.events`:** `INSTALLMENT_PAID`, `CONTRACT_CLOSED` (when `remaining_debt` reaches `0.00`), and `INSTALLMENT_OVERDUE` (when `retry_count >= max_retries`).

### Scheduled Jobs (`ScheduleSchedulingConfig`)
Controlled by `bnpl.scheduling.enabled` (default `true`):
1. `NightlyBillingScheduler.runNightlyBilling` — cron `${bnpl.billing.cron:0 0 1 * * ?}`, Redis ShedLock (`bnpl:shedlock:nightlyBillingLock`).
2. `OutboxPublisherService.publishPendingMessages` — every `1000ms`, dispatches pending rows from `schedule_schema.outbox_messages`.

---

## 7. Configuration Reference

Defined in [`application.yml`](src/main/resources/application.yml):

| Property | Env / Default | Purpose |
| --- | --- | --- |
| `server.port` | `8083` | HTTP server port |
| `spring.datasource.*` | `schedule_app` / `ScheduleAppPass2026!` | Runtime PostgreSQL pool (`max=10, min=2, statement_timeout=5000ms, lock_timeout=2000ms, leak-detection=5000ms`) |
| `spring.liquibase.*` | `schedule_migrator` / `ScheduleMigratorPass2026!` | Liquibase migration credentials (`default-schema: schedule_schema`) |
| `spring.data.redis.*` | `localhost:6379` / `2000ms` | Redis ShedLock backend (`bnpl:shedlock`) |
| `spring.kafka.bootstrap-servers` | `localhost:9092` | Kafka cluster |
| `bnpl.billing.cron` | `0 0 1 * * ?` | Nightly billing cron expression |
| `bnpl.billing.batch-size` | `50` | Keyset cursor page size |
| `bnpl.scheduling.enabled` | `true` | Enables/disables `@Scheduled` tasks |
| `bnpl.kafka.retry.*` | `1000ms`, `4.0`, `16000ms`, `3` | Kafka consumer retry backoff before `bnpl.dlq` |
| `bnpl.security.internal-auth-secret` | `INTERNAL_AUTH_SECRET` | Shared HMAC secret for internal service/admin JWT verification |

---

## 8. Observability & Testing

- **Health & Metrics Endpoints:**
  - `GET /actuator/health/liveness`
  - `GET /actuator/health/readiness`
  - `GET /actuator/prometheus` (Micrometer + Hikari + Kafka + Outbox dispatcher metrics)
  - `GET /actuator/info`
- **Correlation Tracking:** Incoming HTTP `X-Correlation-Id` headers and Kafka `CorrelationConstants.CORRELATION_ID_HEADER` are bound to SLF4J MDC via `CorrelationIdFilter` and `BnplKafkaEventSupport.withCorrelationMdc`.
- **Running Locally & Tests:**
  ```bash
  # Build & run schedule-service unit + Testcontainers suite (10 tests)
  mvn test -pl common-contracts,schedule-service -am -B

  # Run service locally (requires infra from root docker-compose.yml)
  mvn spring-boot:run -pl schedule-service
  ```
- **Test Suites (`10` tests):**
  - `ScheduleCreationServiceTest`
  - `NightlyBillingSchedulerTest`
  - `PaymentSettledListenerTest`
  - `ScheduleOptimisticLockingIntegrationTest` (Testcontainers PostgreSQL)
  - `ScheduleOutboxKafkaIntegrationTest` (Testcontainers PostgreSQL + Kafka)
