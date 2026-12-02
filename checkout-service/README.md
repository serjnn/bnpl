# `checkout-service`

Order origination, synchronous 1st-share BNPL checkout orchestration, ambiguous payment recovery, and Transactional Outbox publishing (`Port 8081` / `checkout_schema`).

---

## 1. Responsibilities & Core Invariants

* **Atomic Order Claim (`INSERT ... ON CONFLICT`):** Claims `merchant_order_id` atomically in PostgreSQL before any external network call, returning existing orders idempotently (`200`), rejecting concurrent in-flight duplicates (`409 CHECKOUT_IN_PROGRESS`), and blocking altered payloads (`422 IDEMPOTENCY_PARAMETER_MISMATCH`).
* **Strict Non-Transactional Network I/O:** Zero database transactions remain open while calling `payment-service` (token resolution, charge, inquiry, void) or `risk-scoring-service`.
* **First-Share Financial Math:** Uses shared `InstallmentPlanCalculator.calculateFirstShare(totalAmount)` (`RoundingMode.DOWN` for shares `1..3`, remainder kopeks on share `4`, minimum `4.00 RUB`, `RUB` currency only).
* **Zero Ghost Charges (`PAYMENT_UNKNOWN` Recovery):** Payment timeouts/ambiguous 5xx responses transition orders to `PAYMENT_UNKNOWN` (`202 Accepted`) without publishing `ORDER_AUTHORIZED`; background recovery polling (`CheckoutPaymentRecoveryService`) and Kafka result events (`CheckoutPaymentResultListener`) resolve orders or void expired ghost charges cleanly.
* **PCI SAQ-A:** Resolves `paymentMethodToken` via `payment-service` or calculates SHA-256/HMAC blind hashes at the edge without storing raw PAN/CVV.

---

## 2. Checkout Flow & Transaction Boundaries

```
POST /v1/orders/checkout
   │
   ├─ Tx 1 (CheckoutTransactionService.claimOrGetOrder):
   │     INSERT INTO checkout_schema.bnpl_orders (status = PAYMENT_PROCESSING) ON CONFLICT DO NOTHING
   │     - If concurrent PAYMENT_PROCESSING -> 409 CHECKOUT_IN_PROGRESS
   │     - If requestHash differs           -> 422 IDEMPOTENCY_PARAMETER_MISMATCH
   │     - If already terminal              -> 200 idempotent replay
   │
   ├─ Outside @Transactional (CheckoutService):
   │     1. Resolve cardBlindHash (payment-service /tokens/{token} OR edge PAN blind hash)
   │     2. POST risk-scoring-service /v1/scoring/evaluate [Bearer checkout-service JWT, 2500ms timeout]
   │        └─ If != APPROVED -> Tx 2 finalizeOrder(REJECTED)
   │     3. POST payment-service /v1/payments/charge (key = "checkout-<orderId>", 1st share, 5000ms timeout)
   │
   └─ Tx 2 (CheckoutTransactionService.finalizeOrder):
         - Payment SUCCEEDED -> status = AUTHORIZED + INSERT ORDER_AUTHORIZED into checkout_schema.outbox_messages (200 OK)
         - Payment FAILED    -> status = REJECTED (200 OK)
         - Payment UNKNOWN   -> status = PAYMENT_UNKNOWN (202 Accepted; no outbox event emitted)
```

---

## 3. Database Schema & Liquibase Migrations

* **PostgreSQL Schema:** `checkout_schema`
* **Roles:** `checkout_migrator` (Liquibase DDL), `checkout_app` (runtime DML)
* **Master Changelog:** [db.changelog-master.yaml](src/main/resources/db/changelog/db.changelog-master.yaml)
  * `001-init-checkout-schema.sql` — `bnpl_orders`, `outbox_messages`
  * `002-r2-outbox-skip-locked.sql` — JSONB outbox payload/headers, retry columns, partial indexes
  * `003-r3-checkout-hardening.sql` — `currency`, `request_hash`, `payment_intent_id`, `payment_external_tx_id`, `card_token`, `rejection_reason`, `updated_at`, `idx_bnpl_orders_payment_unknown`

| Table | Key Columns | Constraints / Indexes |
| :--- | :--- | :--- |
| `bnpl_orders` | `id (UUID PK)`, `merchant_order_id`, `user_id`, `total_amount NUMERIC(19,2)`, `currency VARCHAR(3)`, `status`, `request_hash VARCHAR(64)`, `payment_intent_id`, `payment_external_tx_id`, `card_token`, `rejection_reason`, `version BIGINT`, `updated_at`, `created_at` | `UNIQUE (merchant_order_id)`, `idx_bnpl_orders_user_id`, `idx_bnpl_orders_status`, partial `idx_bnpl_orders_payment_unknown (created_at, id) WHERE status = 'PAYMENT_UNKNOWN'` |
| `outbox_messages` | `id (UUID PK)`, `aggregate_type`, `aggregate_id`, `topic`, `payload JSONB`, `headers JSONB`, `event_type`, `event_key`, `status`, `retry_count`, `next_attempt_at`, `claimed_at`, `last_error`, `published_at`, `created_at` | `idx_checkout_outbox_pending_ready (next_attempt_at, created_at, id) WHERE status = 'PENDING'`, `idx_checkout_outbox_inflight_claimed (claimed_at) WHERE status = 'IN_FLIGHT'` |

---

## 4. Security & Access Control

Configured in [CheckoutSecurityConfig.java](src/main/java/com/bnpl/checkout/config/CheckoutSecurityConfig.java) via `BnplSecurityFilterFactory`:
* **Public Endpoints (`permitAll`):** `POST /v1/orders/checkout`, `GET /v1/orders/**`, `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info`.
* **Protected Endpoints:** All other routes require authenticated JWT (`Authorization: Bearer <token>`).
* **Outbound Service Auth:** [RestClientConfig.java](src/main/java/com/bnpl/checkout/config/RestClientConfig.java) attaches `BnplRestClientFactory.serviceAuthInterceptor("checkout-service", ...)` (HS256 JWT + `X-Correlation-Id` + optional `X-Order-Id`) to both `paymentRestClient` and `scoringRestClient`.

---

## 5. REST API Reference

### `POST /v1/orders/checkout`
Creates/processes a BNPL order and charges the 1st 25% installment.

**Request Body (`CheckoutRequest`):**
* `userId` (`UUID`, `@NotNull`)
* `merchantOrderId` (`String`, `@NotBlank`, max 128 chars)
* `totalAmount` (`BigDecimal`, `@NotNull`, `@DecimalMin("4.00")`, `@Digits(17, 2)`)
* `currency` (`String`, `"RUB"` regex; defaults to `"RUB"`)
* `paymentMethodToken` (`String`, optional max 128 chars) / `pan` (`String`, optional — at least one required; Luhn-validated)

**Responses (`CheckoutResponse`):**
* `200 OK`: Order finalized (`AUTHORIZED` or `REJECTED`) or idempotent replay.
* `202 Accepted`: Payment outcome ambiguous (`status = PAYMENT_UNKNOWN`).
* `400 BAD_REQUEST` / `VALIDATION_ERROR`: Invalid payload, bad PAN, or unknown token.
* `409 CHECKOUT_IN_PROGRESS`: Concurrent checkout in `PAYMENT_PROCESSING` for same `merchantOrderId`.
* `422 IDEMPOTENCY_PARAMETER_MISMATCH`: `merchantOrderId` reused with different `(userId, totalAmount, currency)`.

```bash
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORD-1001",
    "totalAmount": 12000.00,
    "currency": "RUB",
    "pan": "4111222233334444"
  }'
```

### `GET /v1/orders/{id}`
Returns persisted order state (`CheckoutResponse`) or `404 Not Found`.

---

## 6. Kafka Integration & Scheduled Jobs

* **Outbox Publisher (`OutboxPublisherService`):** Polls every `1000ms` via shared `BnplOutboxDispatcher` using `FOR UPDATE SKIP LOCKED` claims, stale lease recovery (2 min), and exponential backoff -> `FAILED`. Publishes `ORDER_AUTHORIZED` to `bnpl.orders.events` with CloudEvents headers (`ce_id`, `ce_type`, `ce_specversion`, `ce_source`, `ce_time`, `X-Correlation-Id`).
* **Consumer (`CheckoutPaymentResultListener`):** Listens on `bnpl.payments.results` (`groupId = checkout-service-payments-group`). Ignores installment repayments (`installmentId != null`) and heals `PAYMENT_UNKNOWN` orders on `PAYMENT_SETTLED` (`AUTHORIZED`) or `PAYMENT_FAILED` (`REJECTED`). Routes unrecoverable/malformed records via `DefaultErrorHandler` (`CheckoutKafkaConfig`) to `bnpl.dlq`.
* **Unknown Payment Recovery (`CheckoutPaymentRecoveryService`):** Runs every `15000ms` (keyset paginated over `PAYMENT_UNKNOWN` orders); queries `payment-service /v1/payments/by-idempotency-key/checkout-{orderId}`, finalizing `AUTHORIZED` within the `900s` recovery window or calling `POST /v1/payments/{id}/void` (`CHECKOUT_RECOVERY_EXPIRED`) on stale ghost charges. Gated by `bnpl.scheduling.enabled`.

---

## 7. Configuration Reference

| Property (`application.yml`) | Env Var | Default | Purpose |
| :--- | :--- | :--- | :--- |
| `server.port` | — | `8081` | HTTP listen port |
| `spring.datasource.url` | `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/bnpl_db?currentSchema=checkout_schema` | App datasource (`open-in-view: false`, Hikari `5s` statement timeout) |
| `spring.liquibase.user` | `SPRING_LIQUIBASE_USER` | `checkout_migrator` | Liquibase DDL user |
| `spring.kafka.bootstrap-servers` | `SPRING_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka KRaft bootstrap servers |
| `bnpl.security.internal-auth-secret` | `BNPL_INTERNAL_AUTH_SECRET` | `bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c` | Outbound JWT HMAC signing secret |
| `bnpl.checkout.payment-service-url` | `PAYMENT_SERVICE_URL` | `http://localhost:8082/v1/payments/charge` | Target charge URL (base URL derived for token/inquiry/void) |
| `bnpl.checkout.risk-scoring-service-url` | `RISK_SCORING_SERVICE_URL` | `http://localhost:8087/v1/scoring/evaluate` | Risk scoring endpoint |
| `bnpl.checkout.blind-index-pepper` | `CARD_BLIND_INDEX_PEPPER` | `pep_1a2b3c4d5e6f7g8h9i0j1k2l3m4n5o6p` | Edge blind-hash pepper |
| `bnpl.checkout.payment-timeout-ms` | — | `5000` | Read timeout for `payment-service` (connect `1000ms`) |
| `bnpl.checkout.scoring-timeout-ms` | — | `2500` | Read timeout for `risk-scoring-service` (connect `800ms`) |
| `bnpl.checkout.recovery-window-seconds` | — | `900` | Max window to finalize `PAYMENT_UNKNOWN` before voiding |
| `bnpl.checkout.recovery-interval-ms` | — | `15000` | Recovery job polling cadence |
| `bnpl.scheduling.enabled` | — | `true` | Enables outbox & recovery schedulers |

* **Resilience4j Circuit Breakers:** `paymentService` and `riskScoringService` (`sliding-window-size: 10`, `failure-rate-threshold: 50%`, `wait-duration-in-open-state: 10s`).

---

## 8. Observability & Testing

* **Actuator Endpoints:** `GET /actuator/health/liveness`, `GET /actuator/health/readiness`, `GET /actuator/prometheus`, `GET /actuator/info`, `GET /actuator/metrics`.
* **Business Metrics:** `bnpl.checkout.outcomes` (`outcome` = `AUTHORIZED` | `REJECTED` | `PAYMENT_UNKNOWN`), plus `bnpl.outbox.dispatched` and `bnpl.outbox.failed`.
* **MDC Keys:** `correlationId`, `traceId`, `orderId`.

```bash
# Run locally (expects Docker Compose infra running)
mvn spring-boot:run -pl checkout-service

# Run unit + PostgreSQL/Kafka Testcontainers suite (11 tests)
mvn test -pl common-contracts,checkout-service -am
```
* Test classes: `CheckoutServiceTest`, `CheckoutServiceIntegrationTest`, `CheckoutHardeningIntegrationTest`, `CheckoutOutboxKafkaIntegrationTest`.
