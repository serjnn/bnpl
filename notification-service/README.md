# Notification Service (`notification-service`)

Port **`8088`** · PostgreSQL schema **`notification_schema`** · Crash-safe multi-channel notification dispatcher handling Kafka domain events, atomic inbox deduplication, keyset history retrieval, and lease-guarded retry recovery across `SMS` and `PUSH` channels.

---

## 1. Responsibilities & Core Invariants

- **Crash-Safe Atomic Inbox (`NotificationTransactionService.claimAndPersistPending`):** Claims `event_id` in `notification_schema.processed_events` AND persists the initial `PENDING` row in `notification_schema.notifications` (`UNIQUE(event_id)`) within a single local DB transaction. Even if the pod crashes before calling the gateway, `NotificationRetryJob` recovers the `PENDING` row.
- **Strict Transaction Boundaries:** External notification dispatch (`MockNotificationGateway`: `MOCK_SMS_GATEWAY`, `MOCK_FCM_GATEWAY`) executes *strictly outside* `@Transactional`. Delivery success marks the row `SENT`; failures schedule exponential backoff (`RETRYING`, or terminal `FAILED` once `retryCount >= maxRetries`).
- **Lease-Guarded Background Retries (`NotificationRetryJob`):** Polls due `PENDING`/`RETRYING` rows via `claimDueNotifications(now, leaseUntil = now + 60s, batchSize)`, advancing `next_attempt_at` to prevent concurrent pods from dispatching duplicate SMS/Push messages.
- **Multi-Topic Domain Fan-In:** Listens to order authorizations, payment settlements, contract milestones/overdues, and explicit notification commands.

---

## 2. Architecture & Transaction Boundaries

```
Kafka Events (orders.events, payments.results, contracts.events, notifications.commands)
  OR POST /v1/notifications/send (INTERNAL_SERVICE / ADMIN JWT)
  └─► NotificationService.sendIdempotently(eventId, userId, channel, template)
        ├─ 1. Tx: claim processed_events(eventId) + insert notifications(status=PENDING)
        ├─ 2. No Tx: MockNotificationGateway.dispatch(userId, channel, template)
        └─ 3. Short Tx: markSent -> SENT, or recordDispatchFailure -> RETRYING / FAILED

Fixed-Delay Job (bnpl.notification.retry-poll-ms = 30000ms)
  └─► NotificationRetryJob.retryPendingAndFailedNotifications()
        ├─ Claim due PENDING/RETRYING batch with 60s lease
        └─ Dispatch outside Tx -> markSent / backoff
```

---

## 3. Database Schema & Liquibase Migrations

- **Migrations:**
  - [`001-init-notification-schema.sql`](src/main/resources/db/changelog/changes/001-init-notification-schema.sql)
  - [`002-r5-notification-hardening.sql`](src/main/resources/db/changelog/changes/002-r5-notification-hardening.sql)
- **PostgreSQL Roles:** Runtime app uses `notification_app`; Liquibase schema owner uses `notification_migrator`.

| Table (`notification_schema`) | Key Columns | Constraints & Indexes |
| --- | --- | --- |
| `notifications` | `id`, `event_id`, `user_id`, `channel` (`SMS`/`PUSH`), `template`, `status` (`PENDING`, `RETRYING`, `SENT`, `FAILED`), `retry_count`, `next_attempt_at`, `last_error`, `created_at`, `updated_at` | `PK (id)`, `UNIQUE (event_id)`, partial retry index `idx_notifications_retry_cursor (next_attempt_at, id) WHERE status IN ('PENDING','RETRYING')`, user history cursor `idx_notifications_user_cursor (user_id, created_at DESC, id DESC)` |
| `processed_events` | `event_id`, `processed_at` | `PK (event_id)` (inbox deduplication) |

---

## 4. Security & Access Control

Configured in [`NotificationSecurityConfig.java`](src/main/java/com/bnpl/notification/config/NotificationSecurityConfig.java) using `BnplSecurityFilterFactory`:

| Path Pattern | Required Role / Access |
| --- | --- |
| `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info` | `permitAll` |
| `GET /v1/notifications/user/**` | `permitAll` |
| `POST /v1/notifications/send` | `ROLE_INTERNAL_SERVICE` or `ROLE_ADMIN` |
| Any other route | `authenticated()` |

---

## 5. REST API Reference

Controller: [`NotificationController.java`](src/main/java/com/bnpl/notification/controller/NotificationController.java) · Exception handler: [`NotificationExceptionHandler.java`](src/main/java/com/bnpl/notification/controller/NotificationExceptionHandler.java)

| Method & Path | Request / Query | Response / Status | Auth |
| --- | --- | --- | --- |
| `GET /v1/notifications/user/{userId}` | `lastCreatedAt`, `lastId`, `limit=50` (`1..200`) | `200 OK` -> `List<NotificationResponse>` (keyset paginated) | Public |
| `POST /v1/notifications/send` | `@Valid SendNotificationRequest(eventId, userId, channel [SMS\|PUSH], template)` | `200 OK` (`NotificationResponse`) or `204 No Content` | `INTERNAL_SERVICE` or `ADMIN` |

### Error Codes (`ProblemDetail` / `ApiErrorResponse`)

| Exception | HTTP Status | `errorCode` |
| --- | --- | --- |
| `MethodArgumentNotValidException` | `400 Bad Request` | `VALIDATION_ERROR` |
| `IllegalArgumentException` / `ConstraintViolationException` | `400 Bad Request` | `BAD_REQUEST` |
| Unhandled `Exception` | `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` |

### Quick `curl` Examples
```bash
# View user notification history (public)
curl -s "http://localhost:8088/v1/notifications/user/<USER_UUID>?limit=20"

# Send an idempotent notification via internal endpoint
curl -i -X POST http://localhost:8088/v1/notifications/send \
  -H "Authorization: Bearer $BNPL_INTERNAL_JWT" \
  -H "Content-Type: application/json" \
  -d '{
    "eventId":"c1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
    "userId":"a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
    "channel":"PUSH",
    "template":"PROMO_WELCOME"
  }'
```

---

## 6. Kafka Integration & Scheduled Jobs

Consumed by [`NotificationEventListener.java`](src/main/java/com/bnpl/notification/listener/NotificationEventListener.java) (`NotificationKafkaConfig` + `BnplKafkaErrorHandling`):

| Kafka Topic | Consumer Group | Event Type | Channel & Template |
| --- | --- | --- | --- |
| `bnpl.orders.events` | `notification-orders-group` | `ORDER_AUTHORIZED` | `PUSH` -> `ORDER_AUTHORIZED_WELCOME` |
| `bnpl.payments.results` | `notification-payments-group` | `PAYMENT_SETTLED` (ignores `PAYMENT_FAILED`) | `PUSH` -> `PAYMENT_SETTLED_RECEIPT` |
| `bnpl.contracts.events` | `notification-contracts-group` | `CONTRACT_CLOSED` | `PUSH` -> `CONTRACT_CLOSED_THANKS` |
| `bnpl.contracts.events` | `notification-contracts-group` | `INSTALLMENT_OVERDUE` | `SMS` -> `INSTALLMENT_OVERDUE_ALERT` |
| `bnpl.contracts.events` | `notification-contracts-group` | `INSTALLMENT_PAID` | `PUSH` -> `INSTALLMENT_PAID_CONFIRMATION` |
| `bnpl.notifications.commands` | `notification-commands-group` | `SEND_NOTIFICATION` | Uses `SendNotificationRequest` channel & template |

- **Retries & DLQ:** Consumer exceptions retry with `bnpl.kafka.retry.*` (`1000ms`, `x4.0`, max `16000ms`, `3` retries) before forwarding to `bnpl.dlq`.
- **Retry Scheduler (`NotificationSchedulingConfig`):** `NotificationRetryJob` runs on `${bnpl.notification.retry-poll-ms:30000}`, controlled by `bnpl.scheduling.enabled`.

---

## 7. Configuration Reference

Defined in [`application.yml`](src/main/resources/application.yml) and [`NotificationProperties.java`](src/main/java/com/bnpl/notification/config/NotificationProperties.java):

| Property | Env / Default | Purpose |
| --- | --- | --- |
| `server.port` | `8088` | HTTP server port |
| `spring.datasource.*` | `notification_app` / `NotificationAppPass2026!` | Runtime PostgreSQL pool (`open-in-view: false`) |
| `spring.liquibase.*` | `notification_migrator` / `NotificationMigratorPass2026!` | Liquibase migration credentials (`default-schema: notification_schema`) |
| `bnpl.notification.sms-provider-name` | `MOCK_SMS_GATEWAY` | Mock SMS provider label |
| `bnpl.notification.push-provider-name` | `MOCK_FCM_GATEWAY` | Mock Push provider label |
| `bnpl.notification.max-retries` / `retry-base-seconds` | `5` / `30` | Exponential backoff ceiling and base interval |
| `bnpl.notification.retry-batch-size` / `retry-poll-ms` | `50` / `30000` | Retry job batch size and poll interval |
| `bnpl.scheduling.enabled` | `true` | Enables/disables `@Scheduled` retry polling |
| `bnpl.security.internal-auth-secret` | `INTERNAL_AUTH_SECRET` | Shared HMAC secret for internal service/admin JWTs |

---

## 8. Observability & Testing

- **Health & Metrics Endpoints:** `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`, `/actuator/info`.
- **Running Locally & Tests:**
  ```bash
  # Build & run notification-service unit + Testcontainers suite (4 tests)
  mvn test -pl common-contracts,notification-service -am -B

  # Run service locally (requires infra from root docker-compose.yml)
  mvn spring-boot:run -pl notification-service
  ```
- **Test Suites (`4` tests):**
  - `NotificationServiceTest`
  - `NotificationIntegrationTest` (Testcontainers PostgreSQL)
  - `NotificationKafkaDlqIntegrationTest` (Testcontainers PostgreSQL + Kafka)
