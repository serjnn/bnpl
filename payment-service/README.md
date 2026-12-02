# `payment-service`

Payment intent processing, card tokenization, fail-closed Redis Lua idempotency, mocked acquiring bank gateway, HMAC-SHA256 webhook ingress, settled-order reconciliation exports, and Transactional Outbox publishing (`Port 8082` / `payment_schema`).

---

## 1. Responsibilities & Core Invariants

* **PCI DSS SAQ-A Card Tokenization:** Never stores raw PAN or CVV in PostgreSQL. Stores only `card_mask`, tokenized `card_token`, and HMAC-SHA256 `card_blind_hash` (`payment_methods`).
* **Fail-Closed Atomic Idempotency:** Acquires per-key Redis distributed locks with unique owner tokens and atomic Lua compare-and-delete unlock (`IdempotencyService`), returning `503 IDEMPOTENCY_UNAVAILABLE` if Redis is down, `422 IDEMPOTENCY_PARAMETER_MISMATCH` if request hash differs, and `409 PAYMENT_IN_PROGRESS` for concurrent duplicate attempts. Non-terminal states (`PROCESSING`, `UNKNOWN`) are **never** cached in Redis.
* **Strict Transaction Boundaries:** Acquiring bank HTTP calls execute **outside** `@Transactional`. Short DB transactions create `PROCESSING`, enforce conditional state-machine updates (`PROCESSING -> SUCCEEDED|FAILED|UNKNOWN`, `UNKNOWN -> SUCCEEDED|FAILED`), and atomically enqueue `PAYMENT_SETTLED` / `PAYMENT_FAILED` outbox rows.
* **Replay-Protected Webhooks:** Enforces constant-time `X-Signature-SHA256` verification, Jakarta Validation, `+-5 minute` timestamp replay window, and `webhook_dedup` deduplication.

---

## 2. Payment Processing Architecture

```
POST /v1/payments/charge (or Kafka ProcessPaymentCommand)
   │
   ├─ Outside @Tx (IdempotencyService):
   │     1. Check Redis terminal cache ("idempotency:response:<key>")
   │        └─ Mismatching SHA-256 requestHash -> 422 IDEMPOTENCY_PARAMETER_MISMATCH
   │     2. SETNX Redis lock ("idempotency:lock:<key>", 5m TTL) [Fail-closed 503]
   │
   ├─ Tx 1 (PaymentTransactionService): INSERT payment_intents (status = PROCESSING)
   │
   ├─ Outside @Tx (AcquiringBankClient [@CircuitBreaker + @RateLimiter]):
   │     POST /mock-bank/v1/charge (3000ms read timeout)
   │     - 9999 mask (4500ms delay) -> Read timed out -> PaymentStatus.UNKNOWN (HTTP 202)
   │     - 0000 mask                -> INSUFFICIENT_FUNDS  -> PaymentStatus.FAILED
   │     - Valid card               -> tx_bank_<uuid>      -> PaymentStatus.SUCCEEDED
   │
   └─ Tx 2 (PaymentTransactionService):
         Conditional update -> persist status + outbox_messages (PAYMENT_SETTLED / PAYMENT_FAILED)
         Cache SUCCEEDED / FAILED in Redis; release owner-matched Redis lock via Lua script.
```

---

## 3. Database Schema & Liquibase Migrations

* **PostgreSQL Schema:** `payment_schema`
* **Roles:** `payment_migrator` (Liquibase DDL), `payment_app` (runtime DML)
* **Master Changelog:** [db.changelog-master.yaml](src/main/resources/db/changelog/db.changelog-master.yaml) (`001`..`004`)

| Table | Key Columns | Constraints / Indexes |
| :--- | :--- | :--- |
| `payment_intents` | `id (UUID PK)`, `idempotency_key`, `order_id`, `user_id`, `installment_id`, `installment_number`, `amount NUMERIC(19,2)`, `currency VARCHAR(3)`, `card_mask`, `card_token`, `card_blind_hash`, `request_hash`, `status`, `external_tx_id`, `failure_code`, `failure_reason`, `settled_at`, `updated_at`, `created_at`, `version` | `UNIQUE (idempotency_key)`, covering `idx_payment_intents_settled_reconcile (order_id) INCLUDE (amount) WHERE status = 'SUCCEEDED'`, `idx_payment_intents_settled_asof` |
| `payment_methods` | `card_token VARCHAR(128) PK`, `user_id`, `card_mask`, `card_blind_hash`, `created_at` | `idx_payment_methods_user_id` |
| `webhook_dedup` | `dedup_key VARCHAR(128) PK`, `payment_intent_id`, `processed_at` | Primary key prevents duplicate webhook side effects |
| `outbox_messages` | Standard `BnplOutboxSqlSupport` JSONB schema (`PENDING`, `IN_FLIGHT`, `SENT`, `FAILED`) | Partial indexes `idx_payment_outbox_pending_ready`, `idx_payment_outbox_inflight_claimed` |

---

## 4. Security & Access Control

Configured in [PaymentSecurityConfig.java](src/main/java/com/bnpl/payment/config/PaymentSecurityConfig.java):
* **Permitted Routes:**
  * `POST /v1/payments/tokenize`, `GET /v1/payments/tokens/**`
  * `POST /v1/payments/webhook` (authenticated via HMAC `X-Signature-SHA256` + timestamp skew check)
  * `/mock-bank/**`
  * `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info`
* **Protected Routes (`ROLE_INTERNAL_SERVICE` or `ROLE_ADMIN` Bearer JWT):**
  * `/internal/**` (`/internal/v1/payments/settled-orders`, `/settled-orders/lookup`)
  * `POST /v1/payments/charge`, `GET /v1/payments/{id}`, `GET /v1/payments/by-idempotency-key/{key}`, `POST /v1/payments/{id}/void`

---

## 5. REST API Reference

### Tokenization & Charging (`PaymentController`)
| Method & Path | Auth | Request / Params | Response & Status Codes |
| :--- | :--- | :--- | :--- |
| `POST /v1/payments/tokenize` | Public | `TokenizeCardRequest(userId, pan)` | `201 Created` `TokenizeCardResponse(cardToken, userId, cardMask, cardBlindHash)` |
| `GET /v1/payments/tokens/{cardToken}` | Public | Path `cardToken` | `200 OK` or `404 Not Found` |
| `POST /v1/payments/charge` | JWT | `ChargeRequest(orderId, userId, installmentId, installmentNumber, amount, currency, pan, cardToken, idempotencyKey)` | `200 OK` (`SUCCEEDED`/`FAILED`), `202 Accepted` (`UNKNOWN`), `409`, `422`, `503` |
| `GET /v1/payments/{id}` | JWT | Path `UUID id` | `200 OK` `ChargeResponse` or `404` |
| `GET /v1/payments/by-idempotency-key/{key}` | JWT | Path `idempotencyKey` | `200 OK` `ChargeResponse` or `404` |
| `POST /v1/payments/{id}/void` | JWT | Path `UUID id`, `?reason=CHECKOUT_TIMEOUT_RECOVERY` | `200 OK` `ChargeResponse` or `404` / `409` |

### Acquiring Bank Webhooks (`WebhookController`)
* `POST /v1/payments/webhook`: Requires header `X-Signature-SHA256` (lowercase hex HMAC-SHA256 of raw JSON body using `bnpl.security.webhook-secret`) and body `WebhookRequest(paymentIntentId, externalTxId, status, timestamp)` with timestamp within `+-5m`. Returns `200 OK`, `400 Bad Request`, `401 Unauthorized`, or `409 INVALID_PAYMENT_STATE_TRANSITION`.

### Internal Reconciliation Exports (`InternalPaymentController`)
* `GET /internal/v1/payments/settled-orders?lastSeenOrderId=...&limit=50&asOf=...`: Keyset cursor batch of `SettledOrderSummary(orderId, totalSettledAmount, paymentCount)` (`limit` 1..500).
* `POST /internal/v1/payments/settled-orders/lookup?asOf=...`: Body `List<UUID> orderIds`, returning `List<SettledOrderSummary>` for reverse ledger sweep.

### Mock Acquiring Bank (`MockBankController`)
* `POST /mock-bank/v1/charge`: Deterministic simulation — mask ending `0000` -> `INSUFFICIENT_FUNDS`, ending `9999` -> sleeps `4500ms` (exceeding `3000ms` client timeout).
* `POST /mock-bank/v1/void`: Mock transaction void (`void_bank_<uuid>`).

---

## 6. Kafka Integration

* **Consumer (`PaymentCommandListener`):** Consumes `PROCESS_PAYMENT` (`ProcessPaymentCommand`) on `bnpl.payments.commands` (`groupId = payment-service-group`). Unexpected/malformed events route via `DefaultErrorHandler` (`PaymentKafkaConfig`) to `bnpl.dlq`.
* **Outbox Producer (`OutboxPublisherService`):** Uses `BnplOutboxDispatcher` (`SKIP LOCKED`) to emit `PAYMENT_SETTLED` (`PaymentSettledEvent` with `userId`) and `PAYMENT_FAILED` (`PaymentResultEvent`) to `bnpl.payments.results`.

---

## 7. Configuration Reference

| Property | Env Var | Default |
| :--- | :--- | :--- |
| `server.port` | — | `8082` |
| `spring.datasource.url` | `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/bnpl_db?currentSchema=payment_schema` |
| `spring.liquibase.user` | `SPRING_LIQUIBASE_USER` | `payment_migrator` |
| `bnpl.security.internal-auth-secret` | `BNPL_INTERNAL_AUTH_SECRET` | `bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c` |
| `bnpl.security.webhook-secret` | `HMAC_WEBHOOK_SECRET` | `whsec_9f8e7d6c5b4a3f2e1d0c9b8a7f6e5d4c` |
| `bnpl.security.blind-index-pepper` | `CARD_BLIND_INDEX_PEPPER` | `pep_1a2b3c4d5e6f7g8h9i0j1k2l3m4n5o6p` |
| `bnpl.acquiring.gateway-url` | `ACQUIRING_GATEWAY_URL` | `http://localhost:8082/mock-bank/v1/charge` |
| `bnpl.acquiring.timeout-ms` | — | `3000` |
| `bnpl.mock-bank.timeout-delay-ms` | — | `4500` |

* **Resilience4j (`acquiringBank`):** CircuitBreaker (`sliding-window-size: 10`, `failure-rate-threshold: 50%`, `wait-duration-in-open-state: 10s`), RateLimiter (`100` calls / `1s`, `timeout-duration: 200ms`).

---

## 8. Observability & Testing

* **Actuator Endpoints:** `GET /actuator/health/liveness`, `GET /actuator/health/readiness`, `GET /actuator/prometheus`, `GET /actuator/metrics`.
* **Metrics:** `bnpl.outbox.dispatched`, `bnpl.outbox.failed` (`service = payment-service`).

```bash
mvn spring-boot:run -pl payment-service
mvn test -pl common-contracts,payment-service -am
```
* Test classes (`17` tests): `MockBankControllerTest`, `WebhookControllerTest`, `PaymentServiceTest`, `PaymentServiceIntegrationTest`, `PaymentHardeningIntegrationTest`, `PaymentKafkaDlqIntegrationTest`.
