# BNPL Platform Implementation Progress

## Completed Phases

### Phase 1: Skeleton & Infrastructure
- [x] Multi-module Maven setup: `bnpl-parent` (`common-contracts`, `payment-service`, `checkout-service`, `schedule-service`).
- [x] Docker Compose setup:
  - PostgreSQL 16 on port `5432` (db: `bnpl_db`, user: `bnpl_admin`) with `init.sql` isolating `checkout_schema`, `payment_schema`, and `schedule_schema`.
  - Redis 7 on port `6379`.
  - Apache Kafka in KRaft mode on port `9092` with topics: `bnpl.orders.events`, `bnpl.payments.commands`, `bnpl.payments.results`, `bnpl.dlq`.
  - Kafka UI on port `8080`.
- [x] `common-contracts`:
  - Enums: `OrderStatus`, `PaymentStatus`, `InstallmentStatus`, `ScheduleStatus`, `OutboxStatus`.
  - Kafka topics: `KafkaTopics`.
  - Event and Command records: `OrderAuthorizedEvent`, `PaymentSettledEvent`, `ProcessPaymentCommand`, `PaymentResultEvent`.
  - Cryptography & PCI DSS SAQ-A utilities: `HmacUtils` (HMAC-SHA256, constant-time verification) and `CardUtils` (masking, blind indexing via HMAC-SHA256 with pepper, card token generation).
  - Unit tests verifying HMAC and card masking/hashing (11 tests passed).

### Phase 2: `payment-service` + Mock Bank
- [x] Liquibase migration for `payment_schema` (`payment_intents`, `outbox_messages`).
- [x] JPA Entities (`PaymentIntentEntity` with `@Version`, `OutboxMessageEntity`).
- [x] Redis idempotency mechanism (`IdempotencyService`).
- [x] Mock Bank endpoint (`/mock-bank/v1/charge`) with deterministic failure triggers:
  - Card mask ending in `0000` -> `INSUFFICIENT_FUNDS`
  - Card mask ending in `9999` -> 3s timeout
- [x] Payment processing service (`PaymentService`):
  - PCI DSS SAQ-A compliance: raw PAN never stored, only mask, token, blind hash.
  - Strict transaction boundary: external HTTP call to Acquiring Bank is strictly outside `@Transactional` blocks!
- [x] Webhook ingress with HMAC-SHA256 verification (`POST /v1/payments/webhook`).
- [x] Transactional Outbox publisher for `PAYMENT_SETTLED` events.
- [x] Kafka command listener for `bnpl.payments.commands`.
- [x] Unit tests for `MockBankController`, `WebhookController`, and `PaymentService` (8 tests passed).

### Phase 3: `checkout-service`
- [x] Liquibase migration for `checkout_schema` (`bnpl_orders`, `outbox_messages`).
- [x] JPA Entities (`BnplOrderEntity` with `@Version`, `OutboxMessageEntity`).
- [x] Synchronous payment integration: `PaymentServiceClient` calling `payment-service` at `/v1/payments/charge`.
- [x] Checkout service (`CheckoutService`):
  - Strict transaction boundary: synchronous call to `payment-service` for 1st share (25%) occurs strictly outside `@Transactional` blocks.
  - Idempotent order processing based on `merchantOrderId`.
  - Penny-rounding calculation with `HALF_UP`.
  - Transactional Outbox publishing `OrderAuthorizedEvent` to `bnpl.orders.events`.
- [x] Outbox publisher poller (`OutboxPublisherService`).
- [x] REST endpoints: `POST /v1/orders/checkout`, `GET /v1/orders/{id}`.
- [x] Unit tests for `CheckoutService` (4 tests passed).

### Phase 4: `schedule-service` & Nightly Billing
- [x] Liquibase migration for `schedule_schema` (`payment_schedules`, `installments`, `shedlock`).
- [x] Composite cursor index: `CREATE INDEX idx_installments_due_cursor ON schedule_schema.installments (status, due_date, id);`.
- [x] JPA Entities: `PaymentScheduleEntity` and `InstallmentEntity` with `@Version` optimistic locking.
- [x] Kafka consumer for `ORDER_AUTHORIZED` (`OrderAuthorizedListener`):
  - Generates 4-installment schedule.
  - Installment 1: `PAID` (due today).
  - Installment 2: `PENDING` (due in 14 days).
  - Installment 3: `PENDING` (due in 28 days).
  - Installment 4: `PENDING` (due in 42 days) with penny-balancing invariant: `share4 = totalAmount - (share1 + share2 + share3)`.
- [x] Distributed nightly billing scheduler with ShedLock (`NightlyBillingScheduler`):
  - Strictly uses Keyset / Cursor pagination (`findDueInstallmentsWithSchedule`).
  - Updates installment status to `PROCESSING` with `@Version` optimistic locking.
  - Publishes `ProcessPaymentCommand` to Kafka `bnpl.payments.commands`.
- [x] Kafka consumer for `PAYMENT_SETTLED` (`PaymentSettledListener`):
  - Updates installment to `PAID` with `@Version` optimistic locking.
  - Reduces `remainingDebt` and marks schedule `COMPLETED` when fully repaid.
  - Handles payment failure by marking installment and schedule `OVERDUE`.
- [x] REST endpoints: `GET /v1/schedules/{orderId}`, `POST /v1/schedules/billing/run`.
- [x] Testcontainers integration tests on PostgreSQL 16 verifying keyset cursor pagination (zero N+1) and `@Version` optimistic locking (`ObjectOptimisticLockingFailureException`).

### Phase 5: End-to-End Verification & Documentation
- [x] `README.md` created with:
  - Architecture overview and ASCII flow diagram.
  - Microservices port map and isolated PostgreSQL schemas.
  - Mandatory engineering rules reference.
  - Docker Compose startup guide.
  - 7 actionable verification scenarios with `curl` and SQL inspection queries.

### Phase 6: Refactoring — Strict Transaction Boundaries & External I/O Isolation
- [x] Eliminating Spring AOP proxy self-invocation bypass:
  - `CheckoutTransactionService`: isolated short DB transactions for `createInitialOrder` and `finalizeOrder` (atomic order update + outbox write).
  - `PaymentTransactionService`: isolated short DB transactions for `createInitialPaymentIntent` and `finalizePaymentIntent` (atomic intent update + outbox write).
  - `InstallmentStateService`: isolated short DB transaction for advancing installment to `PROCESSING` with `@Version` optimistic locking check.
  - `InstallmentSettlementService`: isolated short DB transaction for settlement updates and schedule balance reductions.
- [x] External network I/O strictly outside `@Transactional` blocks:
  - `checkout-service`: Synchronous HTTP call to `payment-service` executes completely outside DB transactions.
  - `payment-service`: Synchronous HTTP call to Acquiring Bank executes completely outside DB transactions.
  - `schedule-service`: Kafka `ProcessPaymentCommand` dispatch executed only after optimistic lock commit, strictly outside DB transactions.
  - `OutboxPublisherService` (both checkout and payment services): Poller removed `@Transactional` from batch loop; Kafka publishing executed outside DB transactions with timeout; messages marked `SENT` in dedicated short transactions only after confirmed ACK.
- [x] Full test suite verified and passing across all modules.

### Phase 7: `ledger-service` & Reconciliation
- [x] Updated `docker/postgres/init.sql` with schemas: `ledger_schema`, `pii_schema`, `bki_schema`, `scoring_schema`, `notification_schema`.
- [x] Updated `common-contracts`:
  - `KafkaTopics`: added `bnpl.contracts.events` and `bnpl.notifications.commands`.
  - Event records: `ContractClosedEvent`, `InstallmentOverdueEvent`, `InstallmentPaidEvent`.
- [x] Updated `payment-service`: added keyset-paginated `GET /internal/v1/payments/settled-orders` (`SettledOrderSummary`) for reconciliation.
- [x] `ledger-service` (Port `8084`, schema `ledger_schema`):
  - Liquibase migration creating `ledger_accounts` (seeded with `ASSET_RECEIVABLES`, `LIABILITY_MERCHANT_PAYABLE`, `REVENUE_MDR_FEE`, `ASSET_ACQUIRING_CLEARING`), `journal_entries` (partial index `WHERE status = 'POSTED'`), `ledger_lines`, `reconciliation_quarantine`, and `processed_events`.
  - Append-only double-entry ledger (`DoubleEntryLedgerService`) with `@PreUpdate`/`@PreRemove` immutability guards, `Persistable<UUID>` persistence, `sum(DEBIT) == sum(CREDIT)` enforcement, 4% `HALF_UP` penny-exact MDR, and compensating `REVERSED` entries.
  - Idempotent Kafka listeners on `bnpl.orders.events` (`ORDER_AUTHORIZED`) and `bnpl.payments.results` (`PAYMENT_SETTLED`) backed by `processed_events` (`ON CONFLICT DO NOTHING`).
  - Distributed `ReconciliationJob` (Redis ShedLock + Keyset pagination + `PaymentReconciliationClient` outside `@Transactional` + Soft-Quarantine isolating discrepant `order_id`s without halting batches).
  - REST endpoints: `GET /v1/ledger/entries/{orderId}`, `GET /v1/ledger/accounts`, `GET /v1/ledger/quarantine`, `POST /v1/ledger/reconciliation/run`, `POST /v1/ledger/entries/{entryId}/reverse`.
  - Unit tests (`DoubleEntryLedgerServiceTest`, `ReconciliationJobTest`) + PostgreSQL 16 Testcontainers integration test (`LedgerIntegrationTest`) verifying Liquibase schema, zero N+1 query counts, and soft-quarantine (8 tests passed).

### Phase 8: `customer-profile-service` (PII Vault)
- [x] `customer-profile-service` (Port `8085`, schema `pii_schema`):
  - Liquibase migration creating `customer_profiles` (unique indexes on `passport_blind_hash` and `snils_blind_hash`) and `pii_audit_logs`.
  - AES-256-GCM Envelope Encryption (`EnvelopeEncryptionService`) generating per-record 256-bit DEKs and random 12-byte IVs, wrapping DEKs with Master KEK, zeroing sensitive key/plaintext byte arrays in `finally` blocks, and never logging raw PII.
  - HMAC-SHA256 Blind Indexing (`computePassportBlindHash`, `computeSnilsBlindHash`) for O(1) lookups without decryption.
  - Strict transaction boundary: crypto runs outside `@Transactional`; `CustomerProfileTransactionService` stores profiles and atomically records mandatory 152-FZ `pii_audit_logs` on every PII read.
  - REST endpoints: `POST /internal/v1/profiles`, `GET /internal/v1/profiles/{userId}/pii` (requires `X-Caller-Service` header), `GET /internal/v1/profiles/lookup?passport=...`, `GET /internal/v1/profiles/{userId}/audit-logs`.
  - Unit tests (`EnvelopeEncryptionServiceTest`) + PostgreSQL 16 Testcontainers integration test (`CustomerProfileIntegrationTest`) verifying ciphertext/IV randomness, DEK zeroing, tamper detection, blind-index lookup, and audit logging (5 tests passed).

### Phase 9: `bki-gateway-service`
- [x] `bki-gateway-service` (Port `8086`, schema `bki_schema`):
  - Liquibase migration creating `bki_export_queue` (cursor index `idx_bki_export_queue_cursor` on `(status, id)`, `JSONB` payload, `@Version`) and `processed_events`.
  - Mocked 218-FZ BKI Credit Report endpoint (`POST /internal/v1/bki/credit-report`) returning deterministic monthly obligations & delinquency counts based on passport suffix (`9999` -> `90000.00 RUB`, `8888` -> `60000.00 RUB`, `7777` -> `35000.00 RUB`, default -> `15000.00 RUB`).
  - Idempotent Kafka consumers (`BkiContractEventListener`) on `bnpl.contracts.events` (`CONTRACT_CLOSED`, `OVERDUE`, `INSTALLMENT_PAID`) and `bnpl.orders.events` (`CONTRACT_ISSUED`) backed by `processed_events`.
  - Updated `schedule-service` (`InstallmentSettlementService` + `PaymentSettledListener`) to emit `InstallmentPaidEvent`, `ContractClosedEvent`, and `InstallmentOverdueEvent` onto `bnpl.contracts.events` strictly outside `@Transactional`.
  - Distributed `BkiBatchExportJob` (Redis ShedLock + keyset pagination + `CustomerProfileClient` outside `@Transactional` + `GostXmlExportBuilder` generating mocked GOST R 34.10-2012 signed 218-FZ XML packages without logging raw PII).
  - REST endpoints: `POST /internal/v1/bki/credit-report`, `POST /v1/bki/export/run`, `GET /v1/bki/queue`.
  - Unit tests (`MockBkiCreditReportServiceTest`, `BkiBatchExportJobTest`) + PostgreSQL 16 Testcontainers integration test (`BkiGatewayIntegrationTest`) (3 tests passed).

### Phase 10: `risk-scoring-service` & Checkout Integration
- [x] `risk-scoring-service` (Port `8087`, schema `scoring_schema`):
  - Liquibase migration creating `scoring_decisions` (`order_id UNIQUE`, `track`, `pdn_ratio NUMERIC(5,2)`, `decision`) and `card_stop_list` (`card_blind_hash PK`).
  - Dual-track underwriting (`RiskScoringService`):
    - **Fast Track (`< 50,000.00 RUB`):** card blind-hash stop-list check, Redis velocity counters (`VelocityCheckService`), and internal risk scoring without calling BKI.
    - **Heavy Track (`>= 50,000.00 RUB`):** fetches KYC/income from `customer-profile-service` when needed, checks Redis 24h BKI report cache (`BkiReportCacheService`) to prevent duplicate paid BKI API calls, calls `bki-gateway-service`, and rejects if `pdnRatio > 0.50` or `overdueCount > 0`.
  - Strict transaction boundaries: all HTTP/Redis I/O executes strictly outside `@Transactional`.
  - REST endpoints: `POST /v1/scoring/evaluate`, `POST /v1/scoring/stop-list`.
  - Unit tests (`RiskScoringServiceTest`) + PostgreSQL 16 & Redis 7 Testcontainers integration test (`RiskScoringIntegrationTest`) (5 tests passed).
- [x] `checkout-service`:
  - Added `RiskScoringClient` calling `POST /v1/scoring/evaluate` synchronously outside `@Transactional` with PCI-safe `cardBlindHash` before calling `payment-service`.
  - Updated `CheckoutService` & `CheckoutServiceTest` (5 tests passed).

### Phase 11: `notification-service` & Final E2E Documentation
- [x] `notification-service` (Port `8088`, schema `notification_schema`):
  - Liquibase migration creating `notifications` (`event_id UUID UNIQUE`, `channel`, `template`, `status`) and `processed_events`.
  - Idempotent Kafka listeners (`NotificationEventListener`) on `bnpl.orders.events`, `bnpl.payments.results`, `bnpl.contracts.events`, and `bnpl.notifications.commands` backed by atomic `processed_events` (`ON CONFLICT DO NOTHING`) deduplication.
  - Strict transaction boundary: `MockNotificationGateway` SMS/Push dispatch runs strictly outside `@Transactional`.
  - REST endpoints: `GET /v1/notifications/user/{userId}`, `POST /v1/notifications/send`.
  - Unit tests (`NotificationServiceTest`) + PostgreSQL 16 Testcontainers integration test (`NotificationIntegrationTest`) verifying duplicate Kafka event deduplication (2 tests passed).
- [x] Updated `README.md` with the 8-service architecture diagram, engineering standards, startup commands, and E2E verification scenarios (`curl` + SQL across all 8 schemas).


### Phase R1: Foundations & Infra Hardening
- [x] Provisioned least-privilege per-service PostgreSQL roles (`*_migrator` for Liquibase DDL, `*_app` for runtime) with hardened `public` schema in `docker/postgres/init.sql`, PgBouncer connection pooling (`6432`) in `docker-compose.yml` + `docker/pgbouncer/`, and per-service `init-test.sql`.
- [x] Hardened all 8 `application.yml` configs: `spring.jpa.open-in-view: false`, `spring.mvc.problemdetails.enabled: true`, Hikari `leak-detection-threshold: 5000`, `statement_timeout`/`lock_timeout`/`idle_in_transaction_session_timeout`, and aligned downstream HTTP timeouts + Resilience4j circuit breakers / rate limiter.
- [x] Removed `com.h2database:h2` from `payment-service`, `checkout-service`, and `schedule-service`; verified PostgreSQL 16 Testcontainers + Liquibase across all modules.
- [x] Implemented `Persistable<UUID>` on Phase 1–4 entities (`BnplOrderEntity`, `checkout/OutboxMessageEntity`, `PaymentIntentEntity`, `payment/OutboxMessageEntity`, `PaymentScheduleEntity`, `InstallmentEntity`) and verified zero pre-`INSERT` `SELECT` statements via Hibernate Statistics.
- [x] Upgraded `common-contracts`: added `EventEnvelope<T>`, enriched `OrderAuthorizedEvent`, `PaymentSettledEvent`, `PaymentResultEvent`, and `ProcessPaymentCommand` (`eventId`, `userId`, `installmentNumber`, `currency`), added shared `InstallmentPlanCalculator` (`RoundingMode.DOWN` + minimum `4.00 RUB`), validated PAN digits + Luhn helper in `CardUtils`, and added shared `CorrelationIdFilter`, pooled Apache HttpClient 5 `BnplRestClientFactory`, and RFC 7807 `BnplProblemDetailSupport`.
- [x] Injected UTC `Clock` across services and replaced all 8 `*ExceptionHandler`s (including new `ScheduleExceptionHandler`) with `ProblemDetail` handlers that hide internal 5xx details behind opaque `errorId`s.

### Phase R2: Kafka & Outbox Reliability
- [x] Eliminated double-serialized JSON across Kafka producers/consumers: switched all services to `StringSerializer` / `StringDeserializer`, storing clean `JSONB` payloads + CloudEvents/correlation headers (`ce_id`, `ce_type`, `ce_specversion`, `ce_source`, `ce_time`, `X-Correlation-Id`) via shared `BnplKafkaEventSupport` and `BnplKafkaHeaders`.
- [x] Upgraded `checkout-service` and `payment-service` outbox tables (`002-r2-outbox-skip-locked.sql`, `003-r2-outbox-skip-locked.sql`) and added `schedule_schema.outbox_messages` + `schedule_schema.processed_events` (`002-r2-schedule-outbox-and-inbox.sql`) with `OutboxStatus` (`PENDING`, `IN_FLIGHT`, `SENT`, `FAILED`) and partial indexes.
- [x] Implemented `BnplOutboxDispatcher` + `BnplOutboxSqlSupport` using PostgreSQL `FOR UPDATE SKIP LOCKED` claim batches, stale-claim lease recovery, external Kafka dispatch, and exponential backoff (`OutboxBackoffPolicy`) transitioning exhausted messages to `FAILED`.
- [x] Fixed `LazyInitializationException` in `schedule-service` `NightlyBillingScheduler` + `InstallmentStateService` (returns immutable `ProcessingInstallmentCommandData` record and writes `ProcessPaymentCommand` to outbox; also fixed ShedLock primitive `int` return type -> `Integer`), and routed `InstallmentSettlementService` contract events through `schedule_schema.outbox_messages`.
- [x] Wired `BnplKafkaErrorHandling` (`DefaultErrorHandler` with exponential backoff -> `DeadLetterPublishingRecoverer` to `bnpl.dlq`) and explicit `eventType`-based routing (removing swallowed exceptions and JSON property sniffing) across `payment-service`, `schedule-service`, `ledger-service`, `bki-gateway-service`, and `notification-service`.
- [x] Verified full reactor `mvn test` (`74` tests across all 10 modules, including PostgreSQL 16 + Redis 7 + Apache Kafka Testcontainers DLQ & `SKIP LOCKED` concurrency tests).

### Phase R3: Payment, Checkout & Schedule Correctness
- [x] `common-contracts`: added `OrderStatus.PAYMENT_UNKNOWN` and `PaymentStatus.UNKNOWN` for ambiguous transport/timeout recovery without ghost charges.
- [x] `payment-service` (`004-r3-payment-hardening.sql`):
  - Added `payment_methods` tokenization (`POST /v1/payments/tokenize`, `GET /v1/payments/tokens/{cardToken}`) resolving real `card_mask` & `card_blind_hash` on token charges, plus `webhook_dedup`, `request_hash`, `failure_code`, `failure_reason`, `settled_at`, and covering reconciliation indexes.
  - Hardened `IdempotencyService` with owned-token Redis Lua unlock, fail-closed `503` on Redis outage, `422 IDEMPOTENCY_PARAMETER_MISMATCH` hash checks, `409 PAYMENT_IN_PROGRESS`, and strict exclusion of non-terminal states (`PROCESSING`, `UNKNOWN`) from Redis cache.
  - Fixed `*9999` MockBank delay (`4500ms > 3000ms` timeout) -> `AcquiringBankClient` marks timeouts `UNKNOWN`; added `/v1/payments/by-idempotency-key/{key}`, `/v1/payments/{id}/void`, `asOf` watermark on `/internal/v1/payments/settled-orders`, and webhook `@Valid` + `+-5m` replay window + strict state machine + cache eviction (`17` tests passed).
- [x] `checkout-service` (`003-r3-checkout-hardening.sql`):
  - Eliminated `merchantOrderId` TOCTOU race using atomic PostgreSQL `INSERT ... ON CONFLICT (merchant_order_id) DO NOTHING`, returning `409 CHECKOUT_IN_PROGRESS` or `422 IDEMPOTENCY_PARAMETER_MISMATCH`.
  - Added `paymentMethodToken` support, `@DecimalMin("4.00")` / `@Digits` / `RUB` validation, full persisted fields on `GET /v1/orders/{id}`, `PAYMENT_UNKNOWN` (`202 Accepted`) on ambiguous payment outcomes, `CheckoutPaymentRecoveryService` (keyset inquiry + ghost-charge voiding), and `CheckoutPaymentResultListener` -> `bnpl.dlq` (`11` tests passed).
- [x] `schedule-service` (`003-r3-schedule-hardening.sql`):
  - Replaced broken `(status, due_date, id)` index with partial composite keyset indexes `(due_date, id)`, `(next_retry_at, id)`, and `(processing_started_at, id)` and removed dead JDBC `shedlock` dependency/table.
  - Implemented `+1d` / `+3d` / `+7d` `GRACE_PERIOD` dunning before `OVERDUE`, `PAID` guard against delayed failure corruption, `OVERDUE -> ACTIVE` schedule restoration, stuck `PROCESSING` recovery, and async `202 Accepted` `POST /v1/schedules/billing/run` (`10` tests passed).

### Phase R4: Ledger, PII Vault & BKI Gateway Hardening
- [x] `ledger-service` + `payment-service` (`002-r4-ledger-hardening.sql`):
  - Enforced PostgreSQL append-only ledger immutability via `forbid_ledger_mutation` triggers and `REVOKE UPDATE, DELETE` from `ledger_app`, added `reversed_entry_id UUID UNIQUE` double-reversal guard (`409 DUPLICATE_REVERSAL`), `CHECK (amount > 0)`, `CHECK (direction IN ('DEBIT','CREDIT'))`, `currency` check, and covering indexes.
  - Added `POST /internal/v1/payments/settled-orders/lookup` batch endpoint on `payment-service` and upgraded `ReconciliationJob` to SQL `SUM` ledger aggregation + 60s `asOf` lag + bidirectional sweep + `PATCH /v1/ledger/quarantine/{id}/resolve` + keyset-paginated `GET /v1/ledger/quarantine` + async `202 Accepted` `POST /v1/ledger/reconciliation/run` (`10` tests passed).
- [x] `customer-profile-service` (`002-r4-pii-hardening.sql`):
  - Dropped duplicate blind-index B-tree indexes, bound `userId` UTF-8 bytes as AES-256-GCM AAD on both DEK-encrypted data and KEK-wrapped DEK, and implemented multi-version Master KEK rotation (`activeKekVersion` + `kekRing`).
  - Switched blind-index lookup to `POST /internal/v1/profiles/lookup`, added `PUT /internal/v1/profiles/{userId}`, `DELETE /internal/v1/profiles/{userId}` (`ERASED` audit log), `POST /internal/v1/profiles/batch-pii`, `REQUIRES_NEW` `NOT_FOUND` audit logging, keyset-paginated `GET /internal/v1/profiles/{userId}/audit-logs`, and distinct `409` codes (`PROFILE_ALREADY_EXISTS` vs `DUPLICATE_IDENTITY_DOCUMENT`) (`8` tests passed).
- [x] `bki-gateway-service` (`002-r4-bki-hardening.sql`):
  - Projected `ORDER_AUTHORIZED` to PCI-free `BkiContractIssuedPayload` (stripping `cardToken`), deduplicated `userId`s per batch via `/internal/v1/profiles/batch-pii`, persisted `export_batch_id` + `gost_digest` + `exported_at`, added exponential retry backoff (`retry_count`, `next_attempt_at`), keyset-paginated `GET /v1/bki/queue`, and async `202 Accepted` `POST /v1/bki/export/run` (`5` tests passed).

### Phase R5: Risk Scoring & Notification Fixes
- [x] `risk-scoring-service` (`002-r5-scoring-hardening.sql`):
  - Widened `pdn_ratio` to `NUMERIC(9, 4)` with safe clamp, removed client-supplied `passportNumber`/`monthlyIncome` from `ScoringEvaluateRequest` so Heavy Track always reads authoritative PII Vault records, and added active + new BNPL monthly obligations into regulatory PDN calculation.
  - Added `customer_exposure` + `processed_events` replicated via Kafka `ScoringExposureListener` (`bnpl.orders.events`, `bnpl.contracts.events` + `bnpl.dlq`) to escalate split-order smurfing (`activeExposure + orderAmount >= 50,000 RUB`) to `HEAVY_TRACK`.
  - Replaced non-atomic Redis velocity counter with an atomic Lua sorted-set sliding window failing closed (`503 VELOCITY_CHECK_UNAVAILABLE`) on Redis outage, added passport-hash-keyed Redis BKI cache with 5s `SETNX` single-flight lock, and added soft-delete `DELETE /v1/scoring/stop-list/{hash}` + keyset-paginated `GET /v1/scoring/stop-list` (`9` tests passed).
- [x] `notification-service` (`002-r5-notification-hardening.sql`):
  - Replaced split-transaction inbox with single-transaction `processed_events` claim + `PENDING` notification persistence, external gateway dispatch outside `@Transactional`, exponential retry backoff (`RETRYING` -> `FAILED`), and `NotificationRetryJob` using PostgreSQL `FOR UPDATE SKIP LOCKED`.
  - Added keyset cursor pagination `(created_at, id)` on `GET /v1/notifications/user/{userId}` and verified `PaymentSettledEvent` recipient mapping under `event.userId()` (`4` tests passed).

### Phase R6: Security, Observability & End-to-End Verification
- [x] `common-contracts`: implemented HS256 JWT service authentication (`BnplServiceTokenCodec`, `BnplServiceAuthFilter`, `BnplSecurityFilterFactory`, `BnplSecurityRoles`), outgoing JWT + `X-Order-Id` interceptor in `BnplRestClientFactory`, `X-Order-Id` MDC propagation in `CorrelationIdFilter`, and optional `MeterRegistry` metrics (`bnpl.outbox.dispatched`, `bnpl.outbox.failed`) in `BnplOutboxDispatcher` (`24` tests passed).
- [x] All 8 microservices (`payment`, `checkout`, `schedule`, `ledger`, `customer-profile`, `bki-gateway`, `risk-scoring`, `notification`):
  - Added `spring-boot-starter-security` filter chains protecting `/internal/**` and admin/operational endpoints (`401`/`403` RFC 7807 `ProblemDetail`) while exposing `/actuator/health/readiness`, `/actuator/health/liveness`, and `/actuator/prometheus`.
  - Wired `BnplRestClientFactory.serviceAuthInterceptor(...)` across all internal `RestClient` callers (`checkout`, `ledger`, `bki-gateway`, `risk-scoring`), and derived `accessor_service` in `customer-profile-service` strictly from the verified JWT principal (preventing `X-Caller-Service` spoofing).
  - Added `micrometer-registry-prometheus` + domain KPIs (`bnpl.checkout.outcomes`, `bnpl.reconciliation.quarantined`, `bnpl.bki.cache.requests`, `bnpl.scoring.decisions`) and updated `README.md`.
- [x] Full reactor verification (`mvn clean verify -B`): `98` tests across all `10` Maven modules (`24 + 17 + 11 + 10 + 10 + 8 + 5 + 9 + 4`), `0` failures, `0` errors (`BUILD SUCCESS`).
