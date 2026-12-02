# BNPL Platform — Production Fintech Refactoring Plan & Architecture Audit

> **Status:** Audit & Design Blueprint (No code modified yet)  
> **Scope:** All 8 microservices (`checkout-service`, `payment-service`, `schedule-service`, `ledger-service`, `customer-profile-service`, `bki-gateway-service`, `risk-scoring-service`, `notification-service`), `common-contracts`, and local infrastructure (`docker-compose.yml`, PostgreSQL schemas/Liquibase, Redis, Kafka).  
> **Target Standard:** Tier-1 Fintech Production Readiness (PCI DSS SAQ-A, 152-FZ, 218-FZ, zero-loss eventing, deterministic double-entry accounting, multi-pod concurrency safety), preserving all codebase rules in `AGENTS.md` (Java 21, Spring Boot 3.3.x, zero Lombok, Java `record` DTOs/events/properties, Jakarta Validation, `BigDecimal` `HALF_UP`, keyset pagination, isolated transactions).

---

## Executive Summary & Risk Matrix

Phase 6 already eliminated direct `@Transactional` wrapping of synchronous HTTP calls via dedicated `*TransactionService` beans. However, a deep code, SQL, and distributed-systems audit reveals **severe production bugs** across transaction boundaries, Hibernate entity lifecycles, Kafka serialization/error handling, SQL indexing, financial edge cases, and security boundaries:

| Severity | Category | Concrete Finding in Current Codebase | Production Impact |
| :--- | :--- | :--- | :--- |
| **P0** | Hibernate / Runtime Crash | `NightlyBillingScheduler` passes detached `InstallmentEntity` returned by `InstallmentStateService.markAsProcessing()` (where `findById` leaves lazy `schedule` uninitialized) to `dispatchPaymentCommand()` outside `@Transactional` | **`LazyInitializationException` on every scheduled installment** in production (masked by Mockito in `NightlyBillingSchedulerTest`) |
| **P0** | Data Integrity / Domain | `NotificationEventListener.onPaymentResult()` passes `event.orderId()` as `userId` into `notificationService.sendIdempotently(...)` | Payment receipts stored/dispatched against wrong UUID (`orderId` instead of customer `userId`) |
| **P0** | Financial / Accounting | `DoubleEntryLedgerService.reverseJournalEntry()` only checks `original.status != REVERSED`, never whether a reversal already exists | Calling `POST /v1/ledger/entries/{id}/reverse` twice creates **two compensating entries**, corrupting General Ledger balances |
| **P0** | Dual-Write / Event Loss | `schedule-service` (`NightlyBillingScheduler`, `PaymentSettledListener`) has no outbox; all 7 `@KafkaListener` classes swallow exceptions and commit offsets; `bnpl.dlq` is unused | Silent permanent loss of payment commands, schedules, ledger entries, and BKI submissions on transient failures |
| **P0** | Checkout Split-Brain | `CheckoutService` catches HTTP timeout from `payment-service` as `PaymentStatus.FAILED` and rejects order (`4000ms` bank timeout + `3000ms` bank sleep vs `5000ms` checkout timeout) | **Ghost charges**: card debited in `payment-service` while order is `REJECTED` in `checkout-service`, with no void/refund or reconciliation |
| **P0** | Idempotency / Concurrency | `IdempotencyService` fails **open** on Redis outage, caches in-flight `PROCESSING` for 24h, deletes lock without owner token, and never checks payload hash | Duplicate card charges on Redis hiccup or slow requests; stale `PROCESSING` cached for 24h |
| **P0** | Underwriting / Regulatory | `RiskScoringService` checks single `orderAmount >= 50,000` (not cumulative debt), omits new BNPL burden from PDN, and accepts client-supplied `passportNumber`/`monthlyIncome` | Smurfing bypass (`4 x 49,999 RUB`), under-reported PDN, and KYC vault bypass |
| **P0** | Privacy / 152-FZ | `CustomerProfileController.lookupProfile()` sends raw `passport`/`snils` in URL query parameters (`GET ?passport=...`) | Raw passport/SNILS leaked into Nginx/Envoy/Tomcat access logs and APM traces |
| **P1** | Outbox / Multi-Pod Race | `OutboxPublisherService` (checkout & payment) uses `OFFSET 0 LIMIT 50` without `FOR UPDATE SKIP LOCKED`, retry counter, or backoff | Duplicate Kafka events across replicas; head-of-line poison-pill freeze of entire outbox |
| **P1** | Kafka Wire Format | Producers use `JsonSerializer` with `KafkaTemplate<String, String>` on already-serialized JSON strings | Double-escaped JSON string literals (`"{\"orderId\":...}"`) on Kafka wire; breaks non-Spring consumers |
| **P1** | Bad SQL / Index Scans | Range predicate `due_date <= :today` + `ORDER BY id` on `(status, due_date, id)`; `:lastSeenId IS NULL OR ...`; missing covering indexes; N+1 reconciliation queries; missing `Persistable<UUID>` in Phase 1–4 entities | Unnecessary `SELECT` before every `INSERT`, full-range sorts during nightly billing, 50 TXs per batch in reconciliation |
| **P1** | Security / Isolation | Single Postgres superuser `bnpl_admin` across all 8 schemas; zero auth on `/internal/v1/**`; spoofable `X-Caller-Service`; raw `ex.getMessage()` in 500 responses | Lateral DB access to PII/Ledger from any pod; forged audit logs; leaked internal stack details |
| **P2** | Resilience / Observability | Dead Resilience4j YAML in `payment-service`; unpooled `SimpleClientHttpRequestFactory`; `open-in-view` enabled globally; `LocalDate.now()` without UTC `Clock`; H2-masked tests | Thread/socket exhaustion, silent timezone billing drift, untested Liquibase/Postgres SQL paths |

---

## Part 1: Cross-Cutting Architecture, Transaction, Kafka & Persistence Flaws

### 1.1 Transaction Boundaries, Hibernate `open-in-view`, `Persistable<UUID>`, and Connection Pooling

#### 1. `spring.jpa.open-in-view` Defaults to `true` in All 8 Services
- **Current State:** None of the 8 `application.yml` files set `spring.jpa.open-in-view: false`.
- **Why It Hurts Production:** `OpenEntityManagerInViewInterceptor` binds a Hibernate `Session` for the entire HTTP request lifecycle—including external HTTP calls (`CheckoutService.checkout()` calling `risk-scoring-service` and `payment-service`, `RiskScoringService.evaluate()` calling `customer-profile-service` and `bki-gateway-service`). It keeps first-level caches pinned across network I/O and masks lazy-loading bugs in controllers (`ScheduleController`, `CheckoutController`) while background jobs (`NightlyBillingScheduler`) crash at runtime.
- **Target Fix:** Explicitly set `spring.jpa.open-in-view: false` across all 8 services.

#### 2. Missing `Persistable<UUID>` in Phase 1–4 Entities Causes `SELECT` Before Every `INSERT`
- **Current State:** Phase 7–11 entities (`JournalEntryEntity`, `CustomerProfileEntity`, `BkiExportQueueEntity`, etc.) implement `Persistable<UUID>`, whereas Phase 1–4 entities do not:
  - `checkout-service`: `BnplOrderEntity` (`version = 0L`), `OutboxMessageEntity`
  - `payment-service`: `PaymentIntentEntity` (`version = 0L`), `OutboxMessageEntity`
  - `schedule-service`: `PaymentScheduleEntity` (`version = 0L`), `InstallmentEntity` (`version = 0L`)
- **Why It Hurts Production:** Assigning `UUID.randomUUID()` and initializing `@Version` to `0L` makes Spring Data JPA's `SimpleJpaRepository.save()` evaluate `isNew() == false`, routing inserts through `entityManager.merge()`. Hibernate executes an extra `SELECT ... WHERE id = ?` before every `INSERT` (5 extra `SELECT`s when creating a single 4-installment schedule).
- **Target Fix:** Implement `Persistable<UUID>` with `@Transient private boolean newEntity = true;` + `@PostPersist` / `@PostLoad` callbacks (and leave `@Version` `null` until persisted or pair with `Persistable`) on every entity with client-generated UUIDs. Verify `stats.getPrepareStatementCount()` in Testcontainers tests.

#### 3. Database Connection Pool Sizing & Superuser Sharing
- **Current State:**
  - `docker/postgres/init.sql` grants `ALL` on all 8 schemas to a single role `bnpl_admin` and sets `ALTER USER bnpl_admin SET search_path TO public, checkout_schema, payment_schema, ...`.
  - Every service uses `hikari.maximum-pool-size: 10`, `minimum-idle: 2` (80 connections for 1 replica each; 240 connections at 3 replicas, exceeding Postgres default `max_connections = 100`).
  - No `statement_timeout`, `lock_timeout`, `idle_in_transaction_session_timeout`, or Hikari `leak-detection-threshold`.
- **Target Fix:**
  - Provision **8 least-privilege PostgreSQL roles** (`checkout_app`, `payment_app`, `schedule_app`, `ledger_app`, `pii_app`, `bki_app`, `scoring_app`, `notification_app`), each restricted strictly to its own schema (`REVOKE ALL ON SCHEMA public FROM PUBLIC`). Separate Liquibase migration role (`*_migrator`) from runtime app role (`*_app`).
  - Configure Hikari guardrails on every service: `leak-detection-threshold: 5000`, `connection-init-sql` / connection properties `options=-c statement_timeout=5000 -c lock_timeout=2000 -c idle_in_transaction_session_timeout=10000`.
  - Route local/prod traffic through PgBouncer (`transaction` pooling or right-sized pools per service workload) and size Postgres `max_connections` explicitly.

#### 4. Unpooled `SimpleClientHttpRequestFactory` & Timeout Cascades
- **Current State:** Every `RestClientConfig` (`checkout`, `payment`, `ledger`, `bki`, `scoring`) instantiates `SimpleClientHttpRequestFactory` (`java.net.HttpURLConnection` without HTTP connection pooling) and shares a single `RestClient` timeout across different downstream SLAs.
- **Target Fix:**
  - Replace with Apache HttpClient 5 (`HttpComponentsClientHttpRequestFactory` + `PoolingHttpClientConnectionManager` with `maxConnTotal`, `maxConnPerRoute`, connection TTL, idle eviction) or JDK `HttpClient` (`JdkClientHttpRequestFactory`) with bounded pools.
  - Use **per-client timeouts** respecting the call chain budget:
    - `checkout -> scoring` (`2500ms`) > `scoring -> bki` (`1200ms`) + `scoring -> pii` (`800ms`)
    - `checkout -> payment` (`5000ms`) > `payment -> bank` (`3000ms`)
  - Propagate `X-Correlation-Id` / W3C `traceparent` via a shared `ClientHttpRequestInterceptor`.

---

### 1.2 Event-Driven Architecture & Kafka Flaws

#### 1. Double-Serialized JSON on Kafka Wire
- **Current State:** `application.yml` across producer services sets `spring.kafka.producer.value-serializer: JsonSerializer`, while `OutboxPublisherService`, `NightlyBillingScheduler`, and `PaymentSettledListener` inject `KafkaTemplate<String, String>` and pass pre-serialized JSON strings (`objectMapper.writeValueAsString(...)`). `JsonSerializer` wraps the already-encoded JSON string inside another JSON string literal (`"{\"orderId\":...}"`), relying on `__TypeId__=java.lang.String` on the consumer `JsonDeserializer`.
- **Target Fix:** Standardize on one canonical serialization strategy:
  - **Outbox / Event Envelope:** Store `JSONB` in `outbox_messages`, publish raw UTF-8 JSON bytes/string using `StringSerializer` (no double-encoding), and attach explicit Kafka headers (`ce_id`, `ce_type`, `ce_specversion`, `ce_source`, `ce_time`, `X-Correlation-Id`).
  - **Consumers:** Configure `StringDeserializer` (or `ErrorHandlingDeserializer` wrapping `JsonDeserializer` with `spring.json.use.type.headers=false`) and deserialize via explicit `eventType` header/envelope field—never JSON property sniffing (`root.has("settledAt")`, `root.has("closedAt")`).

#### 2. Missing Canonical `EventEnvelope` & `eventId` in Phase 1 Events
- **Current State:** `OrderAuthorizedEvent`, `PaymentSettledEvent`, `PaymentResultEvent`, and `ProcessPaymentCommand` lack `eventId`, `eventType`, `occurredAt`, and `correlationId`. Consumers (`LedgerOrderEventListener`, `LedgerPaymentEventListener`, `BkiContractEventListener`, `NotificationEventListener`) synthesize deterministic UUIDs (`UUID.nameUUIDFromBytes(...)`), and `PaymentSettledEvent` omits `userId` (causing the `NotificationEventListener` bug).
- **Target Fix:** Introduce a typed `EventEnvelope<T>` (Java `record`) or mandatory header + base metadata in `common-contracts`:
  - `UUID eventId`, `String eventType`, `int schemaVersion`, `Instant occurredAt`, `String correlationId`, `T payload`.
  - Add `userId` and `installmentNumber` (nullable for initial checkout) to `PaymentSettledEvent` and `PaymentResultEvent`.

#### 3. Swallowed Exceptions & Unused Dead-Letter Queue (`bnpl.dlq`)
- **Current State:** Every `@KafkaListener` catches `Exception`, logs, and returns normally—committing Kafka offsets even on transient Postgres/network errors. `KafkaTopics.DLQ` (`bnpl.dlq`) has zero producers/consumers.
- **Target Fix:**
  - Remove outer `try/catch` swallowing in all listeners; let exceptions propagate to Spring Kafka.
  - Configure a shared `DefaultErrorHandler` with exponential backoff (`FixedBackOff` / `ExponentialBackOffWithMaxRetries`, e.g., 3 retries: `1s -> 4s -> 16s`, skipping non-retryable `DeserializationException` / `IllegalArgumentException`) backed by `DeadLetterPublishingRecoverer` routing exhausted records to `bnpl.dlq` (preserving original topic/partition/offset/exception headers).
  - Add consumer lag & DLQ message alerts + a replay endpoint/CLI runbook.

#### 4. Outbox Poller Race, Head-of-Line Poison Pill, & Missing Outbox in `schedule-service`
- **Current State:**
  - `checkout-service` and `payment-service` `OutboxPublisherService` query `findByStatusOrderByCreatedAtAsc(PENDING, PageRequest.of(0, 50))` (`OFFSET 0`). Multiple replicas select and publish the same rows concurrently, and a single failing row freezes the head of the queue indefinitely (`OutboxMessageEntity.markFailed()` is never invoked).
  - `schedule-service` lacks an `outbox_messages` table altogether and performs non-atomic DB commit + Kafka send in `NightlyBillingScheduler` and `PaymentSettledListener`.
- **Target Fix:**
  - Upgrade all outbox tables (`checkout_schema`, `payment_schema`, `schedule_schema`) with:
    `payload JSONB NOT NULL`, `event_type VARCHAR(64) NOT NULL`, `event_key VARCHAR(128) NOT NULL`, `headers JSONB`, `retry_count INT NOT NULL DEFAULT 0`, `next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP`, `last_error TEXT`, `published_at TIMESTAMPTZ`.
  - Use **PostgreSQL `FOR UPDATE SKIP LOCKED`** (claim-and-lock or short `CLAIMED/PROCESSING` lease + `next_attempt_at <= now()`) OR transactional claim -> publish outside transaction -> mark `SENT` (or increment `retry_count` with exponential backoff -> `FAILED` / `bnpl.dlq` after `maxRetries`, e.g. 10).
  - Create partial index: `CREATE INDEX idx_outbox_pending_ready ON outbox_messages (next_attempt_at, created_at) WHERE status = 'PENDING';`.
  - *(Long-term evolution path)*: Note Debezium CDC via PostgreSQL logical replication slot as the zero-polling production target once schemas stabilize.

---

### 1.3 Resilience, Security, Validation & Observability Gaps

1. **Unwired Resilience4j:** `payment-service` declares `resilience4j` config for `acquiringBank` in `application.yml`, but `AcquiringBankClient` never applies `@CircuitBreaker`, `@RateLimiter`, `@Bulkhead`, or `@Retry` (note: only retry idempotent reads or idempotent-key-protected charges on network connect timeouts, **never** blind retry on read timeout without status inquiry). Add Resilience4j decorators across all 5 HTTP client services.
2. **Missing Service-to-Service Auth & Authorization:**
   - Protect `/internal/v1/**` (`customer-profile-service`, `payment-service`, `bki-gateway-service`) and operational endpoints (`/v1/schedules/billing/run`, `/v1/ledger/reconciliation/run`, `/v1/ledger/entries/*/reverse`, `/v1/bki/export/run`, `/v1/scoring/stop-list`) with Spring Security (mTLS or signed internal service JWT / HMAC service assertion).
   - Derive `accessor_service` in `customer-profile-service` from the verified security principal (`SecurityContextHolder`), **not** a client-spoofable `X-Caller-Service` header.
3. **Exception Message Hygiene:** Every `*ExceptionHandler` returns `ex.getMessage()` on `500 INTERNAL_SERVER_ERROR` (and `schedule-service` has no `@RestControllerAdvice`). Replace with RFC 7807 `ProblemDetail` (`spring.mvc.problemdetails.enabled=true`) returning opaque `errorId`/`traceId` on 5xx while logging full context server-side.
4. **UTC Clock Discipline:** Replace all `LocalDate.now()` / `Instant.now()` calls with an injected `java.time.Clock` (`Clock.systemUTC()`), ensuring deterministic due-date computation and testable time-travel integration tests.
5. **Observability & Metrics:** Add `micrometer-registry-prometheus` + `micrometer-tracing-bridge-otel` to `bnpl-parent`; expose `/actuator/health/readiness`, `/actuator/health/liveness`, `/actuator/prometheus`; emit business KPIs (`bnpl.checkout.outcomes`, `bnpl.outbox.lag`, `bnpl.reconciliation.quarantined`, `bnpl.bki.cache.hit_ratio`).
6. **Eliminate H2 Masking:** Remove `com.h2database:h2` from `checkout-service`, `payment-service`, and `schedule-service`; run all repository/integration tests against **PostgreSQL 16 + Liquibase + Redis + Kafka Testcontainers**.

---

## Part 2: Service-by-Service Deep Audit & Concrete Refactoring

### 2.1 `common-contracts`
- **Current Bugs:**
  - `OrderAuthorizedEvent`, `PaymentSettledEvent`, `PaymentResultEvent`, `ProcessPaymentCommand` omit `eventId`, `eventType`, `correlationId`, `schemaVersion`.
  - `PaymentSettledEvent` and `PaymentResultEvent` omit `userId` and `installmentNumber`.
  - `CardUtils.maskCard()` accepts arbitrary strings without digit validation; `CardUtils.calculateBlindHash()` runs `replaceAll` regex on hot paths without normalizing non-ASCII/formatting errors.
  - `KafkaTopics.DLQ` exists without standardized DLQ envelope or retry topic naming (`*.retry`, `bnpl.dlq`).
- **Refactoring Target:**
  - Add `EventEnvelope<T>` (Java `record`) and enrich `PaymentSettledEvent` / `PaymentResultEvent` with `userId`, `eventId`, `currency`.
  - Add `MoneyUtils` / `InstallmentPlanCalculator` in `common-contracts` so `checkout-service` and `schedule-service` share **one single source of truth** for 25% share calculation and minimum BNPL order amount invariants.
  - Validate PAN digits (length 13–19, Luhn check helper) in `CardUtils` without retaining raw PAN strings longer than required.

---

### 2.2 `checkout-service` (Port `8081` / `checkout_schema`)

#### Transaction & Concurrency Bugs
1. **Ghost-Charge Split Brain on `payment-service` Timeout (`CheckoutService.checkout` + `PaymentServiceClient.chargeFirstShare`):**
   - `CheckoutService` saves `PAYMENT_PROCESSING` -> calls `risk-scoring-service` -> calls `payment-service` (`timeout-ms: 5000`).
   - `PaymentServiceClient` catches **all** `Exception`s (including `ResourceAccessException` read timeout and 5xx) and returns `PaymentStatus.FAILED`. `CheckoutTransactionService.finalizeOrder()` then marks the order `REJECTED` even if `payment-service` actually charged the card at `4.9s`!
   - **Fix:** Introduce `OrderStatus.PAYMENT_UNKNOWN` (or `PENDING_CONFIRMATION`) when `payment-service` fails with ambiguous transport/5xx errors (`ResourceAccessException`, `502/503/504`). Never mark `REJECTED` unless `payment-service` explicitly returns a deterministic business decline (`FAILED`). Add a ShedLock reconciliation/recovery job in `checkout-service` that queries `GET /v1/payments/by-idempotency-key/{key}` (or awaits `bnpl.payments.results` event) to either finalize `AUTHORIZED` + emit `OrderAuthorizedEvent`, or trigger a compensating void/refund if the checkout window expired.
2. **TOCTOU Race on `merchantOrderId`:**
   - `orderRepository.findByMerchantOrderId(request.merchantOrderId())` executes outside transaction before `createInitialOrder()`. Two concurrent checkouts with the same `merchantOrderId` collide on `UNIQUE(merchant_order_id)` -> unhandled `DataIntegrityViolationException` -> HTTP `500`.
   - If a retry hits while the first request is in `PAYMENT_PROCESSING`, line 56 returns `PAYMENT_PROCESSING` with `null` `paymentExternalTxId` and `cardToken`.
   - **Fix:** Claim idempotency inside `CheckoutTransactionService.createOrGetOrder()` using PostgreSQL `INSERT ... ON CONFLICT (merchant_order_id) DO NOTHING` (or catch `DataIntegrityViolationException` in a new transaction), validate request payload fingerprint (`userId`, `totalAmount`) on conflict (`409 IDEMPOTENCY_MISMATCH`), and return `202 Accepted` / `409 CHECKOUT_IN_PROGRESS` (or poll short wait) if status is `PAYMENT_PROCESSING`.

#### Architecture & Domain Bugs
3. **PCI DSS SAQ-A Scope Leak:** `CheckoutRequest` accepts raw `pan` directly, forcing `checkout-service` into PCI cardholder-data scope (`checkout-service` also holds `CARD_BLIND_INDEX_PEPPER`).
   - **Fix:** Accept a short-lived single-use `paymentMethodToken` (tokenized at edge/PSP SDK or `payment-service` tokenization endpoint) OR isolate PAN handling strictly inside a dedicated PCI tokenization boundary; enforce `@Pattern` + `@Digits(integer = 17, fraction = 2)` + `@DecimalMin("4.00")` (or `1.00`) + `currency` (`RUB`, ISO-4217).
4. **Incomplete Read Endpoint & Dead Code:** `CheckoutController.getOrder()` calls `orderRepository` directly and hardcodes `null, null` for `paymentExternalTxId` and `cardToken`. Persist `paymentIntentId`, `paymentExternalTxId`, `cardToken`, `rejectionReason`, `currency`, `updatedAt` on `BnplOrderEntity`, and remove unused public pass-through methods `createInitialOrder`/`finalizeOrder` on `CheckoutService`.

#### Bad SQL & Hibernate Issues
5. **`BnplOrderEntity` & `OutboxMessageEntity` lack `Persistable<UUID>`** -> `SELECT` before every `INSERT`.
6. **`outbox_messages.payload` is `TEXT` instead of `JSONB`**, and `OutboxPublisherService` uses `PageRequest.of(0, 50)` (`OFFSET 0`) with no `FOR UPDATE SKIP LOCKED`, no `retry_count` / `next_attempt_at` / `FAILED` state transition.
7. **Bad Index:** `idx_checkout_outbox_status_created_at (status, created_at)` indexes `SENT` rows forever. Replace with partial index `WHERE status = 'PENDING'` and add outbox archival/retention cleanup (`SENT` older than 7 days).

---

### 2.3 `payment-service` (Port `8082` / `payment_schema`)

#### Transaction, Idempotency & Concurrency Bugs
1. **Fail-Open Distributed Lock & Unsafe Unlock (`IdempotencyService`):**
   - `acquireLock()` catches `Exception` and returns `true` -> Redis outage disables duplicate-charge protection.
   - `releaseLock()` executes raw `redisTemplate.delete(LOCK_PREFIX + key)` without verifying ownership. If Thread A pauses > `LOCK_TTL` (5m) and Thread B acquires the lock, Thread A deletes Thread B's lock!
   - **Fix:** Require a unique `lockToken = UUID.randomUUID().toString()`, release with atomic Redis Lua script (`if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end`), and **fail closed** (`503 SERVICE_UNAVAILABLE`) or fall back to PostgreSQL `INSERT ... ON CONFLICT (idempotency_key)` unique row lock when Redis is down!
2. **24-Hour Stale `PROCESSING` Cache Bug (`PaymentService.processCharge` lines 60–65):**
   - When `findByIdempotencyKey` finds an existing intent in `PROCESSING`, `processCharge()` calls `idempotencyService.saveResponse(idempotencyKey, response)`—caching `PROCESSING` in Redis for 24h and deleting the lock!
   - **Fix:** Never cache non-terminal states (`CREATED`, `PROCESSING`) in Redis! Return `409 PAYMENT_IN_PROGRESS` (or `202` depending on contract) if an intent is still `PROCESSING`. Also store and compare `requestHash` (`SHA-256` of `orderId|installmentId|amount|cardTokenOrBlindHash`) on `payment_intents` so reusing an `idempotencyKey` with a different amount returns `422 IDEMPOTENCY_PARAMETER_MISMATCH`.
3. **Webhook Race, State-Machine Corruption, & Replay Vulnerability (`WebhookController` + `PaymentTransactionService`):**
   - `finalizePaymentIntent()` unconditionally calls `intent.markSucceeded(...)` or `intent.markFailed(...)` without checking current state! A replayed or out-of-order `FAILED` webhook overwrites a `SUCCEEDED` payment and emits a conflicting `PaymentResultEvent(FAILED)` to Kafka!
   - `WebhookController` parses `WebhookRequest` via `objectMapper.readValue()` without `@Valid` / `Validator` (fields can be null), does not validate `WebhookRequest.timestamp()` freshness (e.g., `+/- 5 minutes` replay window), does not store webhook event IDs (`webhook_dedup`), and never evicts/updates Redis `idempotency:response:<key>` after webhook finalization.
   - **Fix:** Enforce strict state-machine transitions (`CREATED -> PROCESSING -> SUCCEEDED | FAILED`) with `@Version` + conditional DB update (`WHERE id = :id AND status = 'PROCESSING'`), validate `WebhookRequest` with Jakarta `Validator`, check timestamp skew, and refresh/evict Redis idempotency cache after terminal state commit.

#### Architecture & Domain Bugs
4. **Synthetic Garbage `cardMask` & `cardBlindHash` on Token Charges (`PaymentService` lines 86–90):**
   - When `pan` is null (recurring charges via `cardToken`), `PaymentService` constructs `cardMask = "tok_" + last4` and `cardBlindHash = "token_" + cardToken`. If the random UUID `cardToken` happens to end in `0000` or `9999`, `MockBankController` deterministically declines or sleeps! And `payment_intents.card_blind_hash` stores unusable garbage for fraud/stop-list analytics.
   - **Fix:** Persist a `payment_methods` / `card_tokens` table (or look up the original `payment_intents` row by `card_token` / `order_id`) to resolve the real `card_mask` and `card_blind_hash`.
5. **MockBank `9999` Timeout Config Contradiction & Dead Resilience4j:**
   - `MockBankController` sleeps `3000ms` for `*9999`, whereas `bnpl.acquiring.timeout-ms` is `4000ms`—so `*9999` **never** times out and instead returns `200 OK`! Change mock delay to `> 4500ms` (or configurable) and move simulation out of Tomcat request threads (or separate mock profile `@Profile("local","test")`).
   - Wire Resilience4j `@CircuitBreaker`, `@RateLimiter`, `@Bulkhead` onto `AcquiringBankClient` (matching `resilience4j` YAML), distinguish business declines (`4xx`/declined JSON) from transient network timeouts (`5xx`/`ResourceAccessException` -> `UNKNOWN` / `PROCESSING` awaiting webhook or inquiry), and stop storing error messages inside `external_tx_id VARCHAR(128)` (add dedicated `failure_code` / `failure_reason` columns).

#### Bad SQL & Hibernate Issues
6. **Suboptimal Aggregation Query & Temporal Skew in `InternalPaymentController` (`PaymentIntentRepository`):**
   - `findFirstSettledOrderBatch` / `findNextSettledOrderBatch` execute `WHERE p.status = 'SUCCEEDED' AND p.orderId > :lastSeenOrderId GROUP BY p.orderId ORDER BY p.orderId ASC` without a covering partial index and **without an `asOf` (`created_at <= :cutoff`) timestamp**! Concurrent settlements during nightly reconciliation cause reconciliation mismatches.
   - **Fix:** Add `settled_at TIMESTAMPTZ`, filter `WHERE status = 'SUCCEEDED' AND settled_at <= :asOf`, and create partial covering index:
     `CREATE INDEX idx_payment_intents_settled_reconcile ON payment_intents (order_id) INCLUDE (amount) WHERE status = 'SUCCEEDED';`
7. **`PaymentIntentEntity` & `OutboxMessageEntity` lack `Persistable<UUID>`**, `outbox_messages.payload` is `TEXT` instead of `JSONB`, and `OutboxPublisherService` lacks `FOR UPDATE SKIP LOCKED` + retry backoff.

---

### 2.4 `schedule-service` (Port `8083` / `schedule_schema`)

#### Transaction, Hibernate & Runtime Crash Bugs
1. **Guaranteed `LazyInitializationException` in `NightlyBillingScheduler.dispatchPaymentCommand()`:**
   - `executeBillingJob()` fetches `batch` with `JOIN FETCH i.schedule s`, then calls `installmentStateService.markAsProcessing(installment.getId())`.
   - `InstallmentStateService.markAsProcessing()` loads `installmentRepository.findById(installmentId)` (where `schedule` is `FetchType.LAZY` and NOT fetched), updates status to `PROCESSING`, commits, and returns the detached entity.
   - Back in `NightlyBillingScheduler` (running on `@Scheduled` thread with NO `OpenEntityManagerInView`), `dispatchPaymentCommand(updated)` accesses `installment.getSchedule().getOrderId()` and `getCardToken()` -> **throws `LazyInitializationException`**!
   - **Fix:** Either return a Java `record` projection (`ProcessingInstallmentCommandData(UUID installmentId, UUID orderId, BigDecimal amount, String cardToken, long version)`) mapped *inside* `InstallmentStateService.markAsProcessing()`, or use a `JOIN FETCH` repository method inside `markAsProcessing()`.
2. **Non-Atomic Dual-Writes (Lost Payment Commands & Lost Contract Events):**
   - `NightlyBillingScheduler` commits `PROCESSING` in DB, then sends `ProcessPaymentCommand` via `KafkaTemplate` and catches/logs failures -> installment stays `PROCESSING` forever with no charge sent!
   - `PaymentSettledListener` commits `PAID`/`OVERDUE` in `InstallmentSettlementService`, then publishes `InstallmentPaidEvent` / `ContractClosedEvent` / `InstallmentOverdueEvent` directly via `KafkaTemplate` and swallows failures!
   - **Fix:** Add `schedule_schema.outbox_messages`! Write `ProcessPaymentCommand` to `outbox_messages` inside `InstallmentStateService.markAsProcessing()`, and write `InstallmentPaidEvent` / `ContractClosedEvent` / `InstallmentOverdueEvent` to `outbox_messages` inside `InstallmentSettlementService.handlePaymentSettled()` / `handlePaymentFailed()`. Let `OutboxPublisherService` (`FOR UPDATE SKIP LOCKED`) publish outside `@Transactional`.
3. **Stuck `PROCESSING` Recovery & Missing Dunning / Retry Policy:**
   - No timeout recovery if an installment stays in `PROCESSING` (e.g., `payment-service` crashed) and `GRACE_PERIOD` in `InstallmentStatus` / `markGracePeriod()` is dead code.
   - **Fix:** Add `processing_started_at`, `retry_count`, `next_retry_at`, `max_retries` (e.g., dunning at +1d, +3d, +7d in `GRACE_PERIOD` before transitioning to `OVERDUE`).

#### Architecture & Domain Bugs
4. **Penny-Balancing Negative/Zero 4th Installment Bug (`ScheduleCreationService`):**
   - `standardShare = total.divide(4, 2, RoundingMode.HALF_UP)`.
   - For `totalAmount = 0.02`: `standardShare = 0.01`, `share4 = 0.02 - 0.03 = -0.01` (**negative installment!**). For `0.06`: `standardShare = 0.02`, `share4 = 0.00` (violates `@Positive` on `ProcessPaymentCommand` & `PaymentSettledEvent`).
   - **Fix:** Use `RoundingMode.DOWN` (floor to kopeks) for shares 1–3 so remainder `(0..3 kopeks)` is always non-negative on `share4` (`total - 3*share`), and enforce minimum order amount `>= 4.00` (or `>= 0.04`). Share the exact math helper between `checkout-service` and `schedule-service` in `common-contracts` so `firstShare` charged at checkout always equals `share1`!
5. **Broken State Machine in `InstallmentSettlementService`:**
   - `handlePaymentSettled()` does not reset `PaymentScheduleEntity.status` from `OVERDUE` back to `ACTIVE` if an overdue installment is later paid while other installments remain `PENDING`.
   - `handlePaymentFailed()` lacks a guard for `installment.getStatus() == InstallmentStatus.PAID`, allowing a delayed `FAILED` event to corrupt a `PAID` installment to `OVERDUE`.
   - `POST /v1/schedules/billing/run` executes the unbounded batch synchronously in the Tomcat HTTP thread (returns `200` only after scanning the whole DB -> timeout risk). Convert to async trigger (`202 Accepted`) or bounded single-batch trigger.
6. **UTC Date Drift & Missing `processed_events` Inbox:**
   - `LocalDate.now()` uses JVM timezone; switch to `LocalDate.now(clock)` (`ZoneOffset.UTC`).
   - Add `schedule_schema.processed_events` (keyed by `eventId`) so `OrderAuthorizedListener` and `PaymentSettledListener` achieve atomic idempotency (`INSERT ... ON CONFLICT DO NOTHING`), instead of only checking `findByOrderId` / `status == PAID`.

#### Bad SQL, Indexing & Dependency Waste
7. **Broken Composite Index Range + Sort (`InstallmentRepository.findDueInstallmentsWithSchedule`):**
   - Query: `WHERE i.status = :status AND i.dueDate <= :today AND (:lastSeenId IS NULL OR i.id > :lastSeenId) ORDER BY i.id ASC`
   - Index: `idx_installments_due_cursor ON installments (status, due_date, id)`.
   - **Why It Is Bad SQL:** Because `due_date <= :today` is a range predicate, PostgreSQL cannot use `id` (the 3rd index column) to satisfy `ORDER BY i.id ASC`! On large tables, Postgres must scan all matching `PENDING` due rows and perform an explicit `Sort` on every batch iteration. Additionally, `(:lastSeenId IS NULL OR ...)` causes suboptimal generic plan caching.
   - **Fix:** Split `findFirstDueBatch` / `findNextDueBatch` (without `OR` + `NULL`), and keyset paginate on the **true sort tuple** `(due_date, id)`:
     `WHERE i.status = :status AND i.due_date <= :today AND (i.due_date > :lastDueDate OR (i.due_date = :lastDueDate AND i.id > :lastId)) ORDER BY i.due_date ASC, i.id ASC` (or PostgreSQL row-value tuple comparison `(i.due_date, i.id) > (:lastDueDate, :lastId)` via native/Hibernate tuple), paired with partial index `CREATE INDEX idx_installments_pending_due_id ON installments (due_date, id) WHERE status = 'PENDING';`!
8. **Dead `shedlock` Table + `Persistable<UUID>`:** Remove unused `shedlock-provider-jdbc-template` and Postgres `shedlock` table (or choose one provider intentionally), add `Persistable<UUID>` to `PaymentScheduleEntity` & `InstallmentEntity`, and add `ScheduleExceptionHandler` (`@RestControllerAdvice`).

---

### 2.5 `ledger-service` (Port `8084` / `ledger_schema`)

#### Financial & Domain Integrity Bugs
1. **Double-Reversal Ledger Corruption (`DoubleEntryLedgerService.reverseJournalEntry`):**
   - `reverseJournalEntry(UUID originalEntryId)` checks `original.getStatus() == EntryStatus.REVERSED`, which prevents reversing a *reversal*, **but never prevents reversing the original `POSTED` entry multiple times**! Calling `POST /v1/ledger/entries/{entryId}/reverse` twice creates 2 reversal entries, inverting the accounting balance.
   - **Fix:** Add `reversed_entry_id UUID UNIQUE REFERENCES journal_entries(id)` on `journal_entries` (nullable; non-null only on reversal entries). Enforcing `UNIQUE (reversed_entry_id)` at PostgreSQL level guarantees **at most one compensating reversal per original entry** even under concurrent requests!
2. **JPA-Only Append-Only Guard (Bypassable via Native SQL):**
   - `@PreUpdate`/`@PreRemove` on `JournalEntryEntity` and `LedgerLineEntity` do not stop native SQL, `JdbcTemplate`, or direct DB updates.
   - **Fix:** Add PostgreSQL `BEFORE UPDATE OR DELETE` trigger raising an exception (`IMMUTABLE_LEDGER_VIOLATION`) on `journal_entries` and `ledger_lines`, and `REVOKE UPDATE, DELETE` from `ledger_app` DB role. Add SQL constraints: `CHECK (amount > 0)` and `CHECK (direction IN ('DEBIT', 'CREDIT'))`, plus `currency CHAR(3) NOT NULL DEFAULT 'RUB'`.
3. **Out-of-Order Checkout Events Drive `ASSET_RECEIVABLES` Temporarily Negative:**
   - `payment-service` emits `PAYMENT_SETTLED` (1st share) before `checkout-service` emits `ORDER_AUTHORIZED`. If `LedgerPaymentEventListener` consumes `PAYMENT_SETTLED` first, `ASSET_RECEIVABLES` goes negative (`-25.00`) until `ORDER_AUTHORIZED` arrives (`+100.00 -> +75.00`).
   - **Fix:** Track order-level accounting state or verify `ORDER_AUTHORIZED` presence; handle `ORDER_AUTHORIZED` + `PAYMENT_SETTLED` ordering explicitly in reconciliation (`ReconciliationJob` must also reconcile `checkout_schema.bnpl_orders` `AUTHORIZED` totals against `ASSET_RECEIVABLES` + `LIABILITY_MERCHANT_PAYABLE` + `REVENUE_MDR_FEE`, not only clearing!).

#### Reconciliation Architecture & Bad SQL
4. **N+1 Transactions & N+1 SQL Queries in `ReconciliationJob`:**
   - For each batch of 50 orders, `ReconciliationJob` loops and calls `transactionService.reconcileOrder()` 50 times -> **50 separate DB transactions and 50 separate `SUM(...)` queries per batch**.
   - **Fix:** Add a batch aggregation query in `LedgerLineRepository`:
     `SELECT je.referenceId, COALESCE(SUM(CASE WHEN l.direction = 'DEBIT' THEN l.amount ELSE -l.amount END), 0.00) FROM LedgerLineEntity l JOIN l.journalEntry je JOIN l.account a WHERE je.referenceId IN :orderIds AND a.code = :accountCode GROUP BY je.referenceId`
     and reconcile the entire batch of 50 orders in **1 single read query + 1 short write transaction** (only inserting quarantines for mismatched orders).
5. **Unidirectional & Sliding-Window Reconciliation Skew:**
   - Fetches only from `payment-service` (misses orphan/phantom ledger `ASSET_ACQUIRING_CLEARING` rows with no matching `SUCCEEDED` payment!) and uses no consistent `asOf` cutoff timestamp (in-flight settlements during the nightly run create false-positive quarantine rows).
   - **Fix:** Pass an `asOf` (`Instant` snapshot watermark, e.g., `now().minusSeconds(60)`) to both `payment-service` (`settled_at <= :asOf`) and `ledger_lines` (`je.created_at <= :asOf`), run **bidirectional** cursor sweeps (`payment -> ledger` AND `ledger -> payment`), and add `PATCH /v1/ledger/quarantine/{id}/resolve` with resolution notes/actor + keyset pagination on `GET /v1/ledger/quarantine`.
6. **Unused Partial Index & Full-Table Account Scan:**
   - `postJournalEntry()` executes `accountRepository.findAll()` on every single posting. Cache the chart of accounts (`@Cacheable` or `findByCodeIn(codes)`).
   - `idx_journal_entries_posted` (`WHERE status = 'POSTED'`) is unused by `sumNetBalanceByReferenceIdAndAccountCode` and audit queries. Add composite index on `ledger_lines (account_id, journal_entry_id) INCLUDE (direction, amount)` and covering index on `journal_entries (reference_id, created_at)`.
   - `LedgerController.triggerReconciliation()` runs unbounded sync job on Tomcat thread; make async/bounded (`202 Accepted`).

---

### 2.6 `customer-profile-service` (Port `8085` / `pii_schema`)

#### Security, 152-FZ Compliance & Crypto Bugs
1. **Raw PII in URL Query Parameters (`CustomerProfileController.lookupProfile`):**
   - `GET /internal/v1/profiles/lookup?passport=...&snils=...` puts raw passport numbers and SNILS into URL query strings—logged verbatim by reverse proxies, ingress controllers, Tomcat access logs, and APM agents.
   - **Fix:** Replace with `POST /internal/v1/profiles/lookup` accepting a JSON request body (or compute blind hash at authenticated API gateway), and ensure HTTP request logging explicitly excludes PII fields.
2. **Unauthenticated & Spoofable `X-Caller-Service` Audit Header:**
   - Any caller can pass `X-Caller-Service: risk-scoring-service` without authentication.
   - **Fix:** Authenticate internal callers via mTLS or signed service JWT; populate `accessor_service` from verified `Principal`, and extend `pii_audit_logs` with `outcome` (`GRANTED`/`NOT_FOUND`/`DENIED`), `trace_id`, and `client_ip`.
3. **AES-256-GCM Without AAD & No KEK Versioning (`EnvelopeEncryptionService`):**
   - `aesGcmEncrypt` / `aesGcmDecrypt` do not bind `userId` as AES-GCM Additional Authenticated Data (`cipher.updateAAD(userIdBytes)`), allowing an attacker with DB write access to swap `encrypted_pii_blob` + `encrypted_dek` + `iv` between two customer rows without detection.
   - `customer_profiles` has no `kek_version` / `key_id` column, blocking zero-downtime Master KEK rotation.
   - **Fix:** Pass `userId.toString().getBytes(UTF_8)` into `cipher.updateAAD(...)` for both data encryption and DEK wrapping, and add `kek_version VARCHAR(32) NOT NULL DEFAULT 'v1'` with multi-key ring support in `PiiCryptoProperties`.
4. **TOCTOU Profile Creation & Misleading `409` Error Message (`CustomerProfileService.createProfile`):**
   - `findById(userId)` runs outside transaction before `saveProfile()`, and `CustomerProfileExceptionHandler` maps all `DataIntegrityViolationException`s to `"Duplicate passport or SNILS blind index"` even when `user_id` PK collides. Also `CustomerProfileEntity` defines `@Version`, yet has no profile update / income refresh / 152-FZ erasure endpoint.

#### Bad SQL & Schema Issues
5. **Duplicate Unique Indexes in `001-init-pii-schema.sql`:**
   - Columns `passport_blind_hash` and `snils_blind_hash` already declare `UNIQUE`, and lines 16–17 create `idx_customer_profiles_passport_hash` and `idx_customer_profiles_snils_hash` on the exact same columns -> duplicate B-tree indexes maintained on every insert/update! Drop the redundant `CREATE UNIQUE INDEX` statements (or name the inline `CONSTRAINT`).
6. **Unbounded Audit Log Query:** `GET /internal/v1/profiles/{userId}/audit-logs` calls `findByUserIdOrderByAccessedAtDesc(userId)` with no limit or keyset cursor. Add keyset pagination (`(accessed_at, id)`).

---

### 2.7 `bki-gateway-service` (Port `8086` / `bki_schema`)

#### Transaction, Resilience & Architecture Bugs
1. **Permanent `FAILED` on First Transient Error (`BkiBatchExportJob`):**
   - Any transient failure calling `customer-profile-service` immediately calls `queueTransactionService.markFailed(item.getId())`, permanently stranding the regulatory 218-FZ submission with zero retry count, zero `next_attempt_at`, and zero replay endpoint.
2. **N Sequential PII Vault HTTP Calls & Unpersisted XML Output:**
   - `executeBatchExport()` invokes `customerProfileClient.fetchCustomerPii(item.getUserId())` once per queue item sequentially (duplicating HTTP calls and 152-FZ audit logs when multiple events in a batch belong to the same `userId`), signs XML in memory, and immediately discards `signedXml` without persisting a delivery receipt, batch ID, or S3/file archival reference!
   - **Fix:** Deduplicate `userId`s per batch (using a per-run in-memory map or bounded batch endpoint `/internal/v1/profiles/batch-pii` with explicit `218_FZ_BKI_BATCH_EXPORT` audit), persist `export_batch_id` + `gost_digest` + `exported_at`, add retry backoff (`PENDING` -> retry up to N times -> `FAILED`), and move `POST /v1/bki/export/run` to async execution (`202 Accepted`).
3. **PCI Token Leak Into BKI Schema:**
   - `BkiContractEventListener.onOrderAuthorized()` serializes the full `OrderAuthorizedEvent` (which contains `cardToken`!) into `bki_export_queue.payload` JSONB. Project only required 218-FZ credit contract attributes (`orderId`, `userId`, `totalAmount`, `createdAt`) before storing.
4. **Raw Passport Over HTTP:** `POST /internal/v1/bki/credit-report` accepts raw `passportNumber` in JSON body from `risk-scoring-service`; prefer passing `userId` + internal vault reference or masked/redacted HTTP logging guardrails.

#### Bad SQL & Listener Issues
5. **Unbounded Queue Listing:** `BkiController.getQueue()` calls `queueRepository.findAllByOrderByCreatedAtDesc()` without pagination. Replace with keyset cursor pagination + status filter.
6. **Swallowed Kafka Exceptions & Fragile Field Sniffing:** Both `@KafkaListener`s in `BkiContractEventListener` swallow errors and rely on `root.has("closedAt")` / `root.has("overdueAmount")` / `root.has("paidAt")`.

---

### 2.8 `risk-scoring-service` (Port `8087` / `scoring_schema`)

#### Underwriting, Anti-Fraud & Security Bugs
1. **Split-Order Structuring / Smurfing Bypass (`< 50,000 RUB`):**
   - `RiskScoringService` picks `FAST_TRACK` vs `HEAVY_TRACK` solely from single `request.orderAmount() >= 50000.00`. A customer can take 5 concurrent `49,999.00 RUB` loans (`249,995.00 RUB` total) without ever triggering Heavy Track, BKI, or PDN checks!
   - **Fix:** Include customer active BNPL exposure (`activeExposure + request.orderAmount() >= 50000.00` via cached/replicated exposure summary from `schedule-service` events) when routing to `HEAVY_TRACK`.
2. **Incomplete Regulatory PDN Calculation & Column Overflow:**
   - Line 133 calculates `pdnRatio = report.totalMonthlyObligations() / monthlyIncome`, ignoring the monthly debt burden of the **new BNPL purchase** (`orderAmount` amortized over the BNPL term)!
   - `pdn_ratio NUMERIC(5, 2)` in `001-init-scoring-schema.sql` overflows (`numeric field overflow`) whenever `obligations / income >= 1000.00` (e.g., high obligations + tiny declared income). Increase to `NUMERIC(9, 4)` (or cap/clamp `999.99` after comparison).
3. **KYC Bypass via Request Payload (`ScoringEvaluateRequest`):**
   - Accepting optional `passportNumber` and `monthlyIncome` directly in `POST /v1/scoring/evaluate` lets any direct caller bypass `customer-profile-service` KYC verification and fabricate high income or a clean passport.
   - **Fix:** Remove client-supplied `passportNumber` and `monthlyIncome` from the checkout scoring contract; always fetch authoritative KYC/income from `customer-profile-service` (or pass internal signed claims).
4. **Non-Atomic Redis Velocity Window & Fail-Open Fraud Bypass (`VelocityCheckService`):**
   - `increment(key)` followed by `if (count == 1L) expire(key, window)` is non-atomic: a process crash or timeout between `INCR` and `EXPIRE` leaves a key with **no TTL (`-1`)**, permanently banning the user/card!
   - Catching `Exception` returns `1L` (fail-open), disabling velocity anti-fraud during Redis blips. Fixed-window `INCR` also allows 2x burst across window boundaries.
   - **Fix:** Replace with atomic Redis Lua script implementing a sliding window (`ZREMRANGEBYSCORE` + `ZADD` + `ZCARD` + `PEXPIRE`) or atomic `INCR` + `EXPIRE` Lua script, fail closed (or degrade conservatively to Heavy Track / step-up verification) on Redis failure, and check/increment after idempotency verification.
5. **BKI Cache Stampede & Key Defect (`BkiReportCacheService`):**
   - Cache key `bki:credit-report:<userId>` ignores passport version/hash and lacks single-flight locking, allowing concurrent checkout clicks to trigger duplicate paid BKI calls.
   - **Fix:** Include passport hash suffix in key (`bki:credit-report:<userId>:<passportHashPrefix>`) and guard misses with a short Redis single-flight lock (`SETNX` 5s).
6. **Timeout Inversion vs `checkout-service`:**
   - `risk-scoring-service` `timeout-ms: 5000` equals `checkout-service` `timeout-ms: 5000`. If `customer-profile-service` + `bki-gateway-service` takes 4.8s, `checkout-service` times out and rejects the order while `risk-scoring-service` finishes and saves `APPROVED`. Align budgets (`scoring <= 2500ms` total) and wrap downstream calls with Resilience4j.
7. **Stop-List Management Gaps:** Add `DELETE /v1/scoring/stop-list/{cardBlindHash}` (or `active` flag + audit trail) and paginated listing.

---

### 2.9 `notification-service` (Port `8088` / `notification_schema`)

#### Critical Bugs
1. **Wrong Recipient UUID (`orderId` Passed as `userId` in `NotificationEventListener` lines 55–59):**
   - On `PaymentSettledEvent`, `NotificationEventListener.onPaymentResult()` invokes:
     `notificationService.sendIdempotently(eventId, event.orderId(), NotificationChannel.PUSH, "PAYMENT_SETTLED_RECEIPT");`
   - Because `PaymentSettledEvent` lacked `userId`, it stores `orderId` in `notifications.user_id`! `GET /v1/notifications/user/{userId}` never finds payment receipts and downstream push/SMS delivery targets a non-existent user.
   - **Fix:** Add `userId` to `PaymentSettledEvent` (and `PaymentResultEvent`) in `common-contracts`, and map `event.userId()` here.
2. **Broken Split-Transaction Inbox (`NotificationService.sendIdempotently`):**
   - `tryClaimEvent(eventId)` commits `processed_events` in Tx 1 *before* calling `MockNotificationGateway.dispatch(...)`.
   - `saveNotification(...)` saves `notifications` in Tx 2 *after* dispatch.
   - If the pod crashes between Tx 1 and Tx 2, `processed_events` blocks all Kafka retries even though no notification was dispatched or recorded! If `dispatch` throws a transient error, `saveNotification` records `FAILED` permanently and never retries.
   - **Fix:** Move notification persistence (`PENDING` row + `processed_events` claim) into **one single atomic inbox transaction** (`INSERT INTO processed_events ... ON CONFLICT DO NOTHING` + `INSERT INTO notifications (status = 'PENDING')`), dispatch outside `@Transactional` with bounded retries/backoff, and update status (`SENT` / `RETRYING` / `FAILED`) in a short Tx 2—plus a background retry job (`FOR UPDATE SKIP LOCKED`) for `RETRYING` notifications!
3. **Unbounded Query & Swallowed Kafka Exceptions:**
   - `GET /v1/notifications/user/{userId}` executes unbounded `findByUserIdOrderByCreatedAtDesc`. Add keyset cursor pagination `(created_at, id)` or bounded page size.
   - Remove exception swallowing in all 4 `@KafkaListener`s; wire `DefaultErrorHandler` -> `bnpl.dlq`.

---

## Part 3: Target Production Fintech Architecture

### 3.1 Hardened Checkout & Recovery Flow (Zero Ghost Charges)

```
Client ──POST /v1/orders/checkout──> checkout-service
                                         │
   1. Short Tx: INSERT bnpl_orders       │ (ON CONFLICT merchant_order_id -> idempotent check)
      (status = PAYMENT_PROCESSING)      │
                                         ▼
   2. Outside Tx: risk-scoring-service (timeout 2500ms, Resilience4j CB)
      ├─ FAST_TRACK (<50k active exposure): Lua sliding velocity + stop-list
      └─ HEAVY_TRACK (>=50k exposure): PII Vault (mTLS) -> Redis single-flight BKI cache -> PDN(existing + new BNPL)
                                         │
      If REJECTED ──> Short Tx: status = REJECTED (end)
                                         │
   3. Outside Tx: payment-service /v1/payments/charge (timeout 4500ms, idempotencyKey = checkout-<orderId>)
      ├─ Acquire Redis lock (atomic token) / DB unique fallback; reject if payload hash mismatches
      ├─ Short Tx: INSERT payment_intents (PROCESSING)
      ├─ Outside Tx: AcquiringBankClient (@CircuitBreaker + @RateLimiter, timeout 3000ms)
      └─ Short Tx: Conditional state transition (PROCESSING -> SUCCEEDED|FAILED) + JSONB Outbox
                                         │
      ├─ Explicit SUCCEEDED ──> Short Tx: AUTHORIZED + JSONB Outbox (OrderAuthorizedEvent w/ eventId)
      ├─ Explicit FAILED    ──> Short Tx: REJECTED
      └─ Timeout / 5xx      ──> Short Tx: PAYMENT_UNKNOWN
                                   └─ Async Recovery Job polls payment-service / consumes bnpl.payments.results
                                      -> Either finalize AUTHORIZED or issue compensating VOID/REFUND
```

### 3.2 Canonical Production Patterns (Aligned with `AGENTS.md`)

1. **`Persistable<UUID>` Base/Template for Client-Assigned UUID Entities:**
   - Every entity with `UUID.randomUUID()` ID implements `Persistable<UUID>` (`newEntity = true` on constructor, `false` in protected constructor / `@PostPersist` / `@PostLoad`) so `save()` issues direct `INSERT` without a pre-`SELECT`.
2. **PostgreSQL `FOR UPDATE SKIP LOCKED` Outbox Claim Pattern:**
   ```sql
   WITH next_batch AS (
       SELECT id
       FROM checkout_schema.outbox_messages
       WHERE status = 'PENDING'
         AND next_attempt_at <= NOW()
       ORDER BY created_at ASC, id ASC
       LIMIT :batchSize
       FOR UPDATE SKIP LOCKED
   )
   UPDATE checkout_schema.outbox_messages o
   SET status = 'IN_FLIGHT', claimed_at = NOW()
   FROM next_batch
   WHERE o.id = next_batch.id
   RETURNING o.*;
   ```
   *(Followed by Kafka publish outside `@Transactional` using `StringSerializer` + headers, then short Tx `SENT` or exponential-backoff retry -> `FAILED` + alert).*
3. **True Keyset Pagination on Composite Range+Sort Columns (`schedule-service`):**
   ```sql
   CREATE INDEX idx_installments_pending_due_id
       ON schedule_schema.installments (due_date, id)
       WHERE status = 'PENDING';

   SELECT i.*
   FROM schedule_schema.installments i
   WHERE i.status = 'PENDING'
     AND i.due_date <= :todayUtc
     AND (i.due_date > :lastDueDate OR (i.due_date = :lastDueDate AND i.id > :lastId))
   ORDER BY i.due_date ASC, i.id ASC
   LIMIT :batchSize;
   ```
4. **PostgreSQL Append-Only Ledger Guard (`ledger_schema`):**
   ```sql
   CREATE OR REPLACE FUNCTION ledger_schema.forbid_ledger_mutation()
   RETURNS TRIGGER AS $$
   BEGIN
       RAISE EXCEPTION 'IMMUTABLE_LEDGER_VIOLATION: % on % is forbidden', TG_OP, TG_TABLE_NAME;
   END;
   $$ LANGUAGE plpgsql;

   CREATE TRIGGER trg_journal_entries_immutable
       BEFORE UPDATE OR DELETE ON ledger_schema.journal_entries
       FOR EACH ROW EXECUTE FUNCTION ledger_schema.forbid_ledger_mutation();

   CREATE TRIGGER trg_ledger_lines_immutable
       BEFORE UPDATE OR DELETE ON ledger_schema.ledger_lines
       FOR EACH ROW EXECUTE FUNCTION ledger_schema.forbid_ledger_mutation();
   ```
5. **Atomic Redis Lua Unlock & Sliding-Window Velocity (`payment-service`, `risk-scoring-service`):**
   - Lock release compares unique lock token before `DEL`.
   - Velocity uses a single `EVAL` Lua script (`ZREMRANGEBYSCORE` + `ZCARD` + `ZADD` + `PEXPIRE`) so TTL can never be orphaned on crash.

---

## Part 4: Phased Implementation Roadmap & Verification Gates

| Phase | Scope | Concrete Deliverables | Verification Gate |
| :--- | :--- | :--- | :--- |
| **R1: Foundations & Infra Hardening** | `pom.xml`, `docker/postgres`, `common-contracts`, all `application.yml` | Per-service Postgres roles & permissions; `open-in-view: false`; Hikari `statement_timeout`/`leak-detection-threshold`; `Persistable<UUID>` on Phase 1–4 entities; UTC `Clock` bean; `EventEnvelope` + `userId` in `PaymentSettledEvent`/`PaymentResultEvent`; shared `InstallmentPlanCalculator`; pooled `RestClient` + Resilience4j + correlation interceptor; `ProblemDetail` handlers | `mvn test` with zero H2 (all modules on Postgres Testcontainers + Liquibase); Hibernate statistics assert **0 extra `SELECT`s on `INSERT`** |
| **R2: Kafka & Outbox Reliability** | `checkout-service`, `payment-service`, `schedule-service`, `ledger-service`, `bki-gateway-service`, `notification-service` | Fix double-serialized JSON (`StringSerializer` + clean `JSONB` payloads + headers); `FOR UPDATE SKIP LOCKED` outbox poller + retry backoff + `FAILED`; add `outbox_messages` & `processed_events` to `schedule-service`; fix `LazyInitializationException` in `NightlyBillingScheduler`; wire `DefaultErrorHandler` -> `bnpl.dlq` across all listeners | Kafka Testcontainers integration tests verifying multi-pod outbox non-duplication, poison-pill isolation, and `bnpl.dlq` routing |
| **R3: Payment, Checkout & Schedule Correctness** | `checkout-service`, `payment-service`, `schedule-service` | Checkout `PAYMENT_UNKNOWN` state + recovery/void reconciliation job; `INSERT ON CONFLICT` idempotent order claim; Redis Lua lock/unlock + fail-closed + payload hash check; no caching `PROCESSING` in Redis; webhook state machine + `@Valid` + timestamp replay window; fix `RoundingMode.DOWN` 4th installment invariant + `(due_date, id)` keyset index + `OVERDUE -> ACTIVE` transition + dunning retry | Chaos/timeout tests (`MockBank` > timeout, concurrent duplicate `merchantOrderId` / `idempotencyKey`, webhook replay) |
| **R4: Ledger, PII Vault & BKI Hardening** | `ledger-service`, `customer-profile-service`, `bki-gateway-service` | Ledger `UNIQUE(reversed_entry_id)` + DB immutability triggers + `CHECK` constraints; batch `SUM` reconciliation + `asOf` watermark + two-way recon (`checkout -> ledger` & `ledger <-> payment`) + quarantine resolve API; PII Vault `POST /lookup` + AES-GCM `userId` AAD + `kek_version` + drop redundant unique indexes + paginated audit logs; BKI batch PII fetch + retry backoff + strip `cardToken` from BKI payload | Testcontainers tests verifying double-reversal rejection (`409`), DB trigger enforcement, zero N+1 reconciliation query count, and cross-row ciphertext tamper rejection |
| **R5: Risk Scoring & Notification Fixes** | `risk-scoring-service`, `notification-service` | Cumulative active exposure Heavy Track routing; fix PDN formula (`existing + new BNPL burden`) + widen `pdn_ratio` column; remove client-supplied `passportNumber`/`monthlyIncome` bypass; atomic Lua sliding-window velocity + BKI single-flight cache lock; fix `NotificationEventListener` `event.userId()` bug + single-Tx inbox + async retry | Integration tests verifying smurfing rejection (`4 x 49k`), BKI single-flight under concurrency, and `PAYMENT_SETTLED_RECEIPT` stored under customer `userId` |
| **R6: Security, Observability & E2E Chaos Suite** | All 8 services + `README.md` | Service-to-service auth (JWT/mTLS) on `/internal/v1/**` & admin triggers; authenticated `X-Caller-Service` derivation; Micrometer Prometheus + OpenTelemetry tracing + MDC `traceId`/`orderId`; full 8-service Testcontainers / Compose E2E & load verification | Full `mvn verify` pass + zero N+1 assertions + end-to-end `docker-compose` smoke & failure-injection suite |
