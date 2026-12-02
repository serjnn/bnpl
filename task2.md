# AGENTS_PHASE2.md — BNPL Platform Extended Services & Production Fintech Spec

## 1. Context & Continuation Scope
Phases 1–6 (`common-contracts`, `payment-service`, `checkout-service`, `schedule-service`) are completed and verified (see `PROGRESS.md`).
Your goal is to extend the existing multi-module Maven project (`bnpl-parent`) with the remaining core fintech services, bringing the platform to a production-grade BNPL architecture.

### New Microservices to Build (5 Modules)
1. **`ledger-service` (Port 8084):** Double-entry bookkeeping General Ledger (`Append-Only`), merchant MDR commission calculation, nightly **Reconciliation Job** (comparing settled payments vs. ledger entries with soft-quarantine for penny mismatches).
2. **`customer-profile-service` (Port 8085):** Isolated **PII Vault** (152-FZ compliant). Stores passports, SNILS, INN encrypted via **AES-256-GCM Envelope Encryption** with **HMAC-SHA256 Blind Indexing** for O(1) lookups without decryption. Includes strict audit logging on every decryption.
3. **`bki-gateway-service` (Port 8086):** Credit Bureau integration gateway (218-FZ). Provides a mocked BKI endpoint (simulating credit reports & PDN obligations), consumes `CONTRACT_CLOSED` / `INSTALLMENT_OVERDUE` events from Kafka, fetches PII via internal REST, and runs a nightly batch export (mocked GOST-signed XML/JSON packages).
4. **`risk-scoring-service` (Port 8087):** Real-time underwriting & anti-fraud engine. Implements **Fast Track (< 50,000 RUB)** (internal rules, velocity checks, card blind-hash stop-list) vs. **Heavy Track (>= 50,000 RUB)** (mandatory PDN calculation via `bki-gateway-service` + cached credit reports in Redis).
5. **`notification-service` (Port 8088):** Idempotent consumer of domain events (`ORDER_AUTHORIZED`, `PAYMENT_SETTLED`, `INSTALLMENT_OVERDUE`, `CONTRACT_CLOSED`) dispatching mocked SMS/Push notifications with deduplication.

---

## 2. Infrastructure Updates (`docker-compose.yml` & `init.sql`)
Reuse the existing PostgreSQL 16 (`bnpl_db`, user: `bnpl_admin`, pass: `BnplSuperSecretDbPass2026!`), Redis 7 (`BnplRedisSecretPass2026!`), and Apache Kafka (KRaft) instances.

### New PostgreSQL Schemas (Add to `init.sql`)
* `ledger_schema` (used by `ledger-service`)
* `pii_schema` (used by `customer-profile-service`)
* `bki_schema` (used by `bki-gateway-service`)
* `scoring_schema` (used by `risk-scoring-service`)
* `notification_schema` (used by `notification-service`)

### New Kafka Topics
* `bnpl.contracts.events` (`CONTRACT_CLOSED`, `INSTALLMENT_OVERDUE`, `INSTALLMENT_PAID`)
* `bnpl.notifications.commands` (optional direct triggers)

### New Shared Secrets (Local Dev)
* `PII_MASTER_KEK_BASE64`: `MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=` (32-byte AES-256 mock KMS Master Key)
* `PII_BLIND_INDEX_PEPPER`: `pii_pep_9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d`

---

## 3. Mandatory Coding Standards & Strict Fintech Production Rules

### Core Codebase Rules (Zero Tolerance)
1. **Java 21 & Spring Boot 3.2.x / 3.3.x**, Maven multi-module.
2. **NO LOMBOK:** Never add Lombok. Use Java `record`s or explicit constructors/getters.
3. **Java Records Everywhere:** All REST Request/Response DTOs, Kafka events, and `@ConfigurationProperties` classes MUST be `record`s.
4. **Jakarta Validation:** Every incoming REST Request `record` MUST be annotated with `jakarta.validation.constraints.*` and validated via `@Valid` in controllers.
5. **Hibernate 6 & Liquibase:**
   * Separate Liquibase changelog per service targeting its own `default-schema` AND `liquibase-schema`.
   * All JPA relationships default to `FetchType.LAZY`. Prevent N+1 queries using `JOIN FETCH` or `@EntityGraph`.
   * Use `@Version` for Optimistic Locking on mutable state entities.
6. **Strict Transaction Boundaries:** NEVER execute external HTTP calls (`RestClient`), Kafka publishing, or heavy crypto I/O inside `@Transactional` blocks. Keep DB transactions short (< 5ms) using dedicated `*TransactionService` beans to avoid Spring AOP self-invocation bypass.
7. **Pagination:** NEVER use `OFFSET` / `LIMIT` in batch jobs or large tables. Strictly use **Keyset / Cursor Pagination** (`WHERE id > :lastSeenId ORDER BY id ASC LIMIT :batchSize`).
8. **Financial Math:** Always use `BigDecimal` (`NUMERIC(19, 2)`), `RoundingMode.HALF_UP`, and explicit penny-balancing invariants.

### Production Fintech Safeguards & Mandatory Code Comments
For every critical fintech mechanism listed below, you MUST write **production-grade logic** AND include explicit inline comments prefixed with `// FINTECH-CRITICAL:` explaining *why* the safeguard exists and what production failure it prevents:
* **Double-Entry Invariant (`ledger-service`):** Before persisting any `JournalEntry`, assert `sum(DEBIT) == sum(CREDIT)` and `sum > 0`. Reject unbalanced entries with a domain exception. `journal_entries` and `ledger_lines` MUST be **Append-Only** (no `UPDATE`/`DELETE`; corrections happen strictly via compensating `REVERSED` entries).
* **Reconciliation Soft-Quarantine (`ledger-service`):** If the nightly reconciliation job detects a mismatch between `payment_intents` and `ledger_lines` (e.g., 1-kopek rounding drift or missing event), NEVER halt the entire settlement batch. Move only the discrepant `order_id` into `reconciliation_quarantine` for manual review and continue processing the rest.
* **Envelope Encryption & Memory Hygiene (`customer-profile-service`):** Generate a unique per-record DEK (Data Encryption Key), encrypt PII fields with `AES-256-GCM` (random 12-byte IV), wrap the DEK with the Master KEK, and zero out raw key byte arrays (`Arrays.fill(dekBytes, (byte) 0)`) in a `finally` block after encryption/decryption. NEVER log raw PII.
* **Paid API Protection (`risk-scoring-service`):** Cache BKI credit reports in Redis/DB (e.g., TTL 24h) so repeated checkout clicks never trigger duplicate paid BKI calls. Enforce PDN calculation (`totalMonthlyObligations / monthlyIncome`) strictly for orders `>= 50,000.00 RUB`.
* **Inbox / Idempotent Consumption (`ledger-service`, `notification-service`, `bki-gateway-service`):** Track processed `eventId`s in a local `processed_events` table (unique PK) inside the same transaction as business state updates to guarantee `exactly-once` business effects over Kafka's `at-least-once` delivery.

---

## 4. Database Schemas & Domain Details

### `ledger_schema` (`ledger-service`)
* `ledger_accounts`: `id (UUID PK)`, `code (VARCHAR UNIQUE: e.g., ASSET_RECEIVABLES, LIABILITY_MERCHANT_PAYABLE, REVENUE_MDR_FEE, ASSET_ACQUIRING_CLEARING)`, `type (ASSET, LIABILITY, REVENUE, EXPENSE)`.
* `journal_entries`: `id (UUID PK)`, `reference_id (UUID)`, `event_type (VARCHAR)`, `status (POSTED, REVERSED)`, `created_at (TIMESTAMPTZ)`. (Append-Only; add partial index `WHERE status = 'POSTED'`).
* `ledger_lines`: `id (UUID PK)`, `journal_entry_id (UUID FK)`, `account_id (UUID FK)`, `direction (DEBIT, CREDIT)`, `amount (NUMERIC(19,2))`.
* `reconciliation_quarantine`: `id (UUID PK)`, `order_id (UUID)`, `expected_amount (NUMERIC(19,2))`, `actual_amount (NUMERIC(19,2))`, `reason (VARCHAR)`, `status (OPEN, RESOLVED)`, `created_at (TIMESTAMPTZ)`.
* `processed_events`: `event_id (UUID PK)`, `processed_at (TIMESTAMPTZ)`.

### `pii_schema` (`customer-profile-service`)
* `customer_profiles`: `user_id (UUID PK)`, `phone_masked (VARCHAR)`, `passport_blind_hash (VARCHAR(64) UNIQUE INDEX)`, `snils_blind_hash (VARCHAR(64) UNIQUE INDEX)`, `encrypted_pii_blob (BYTEA)`, `encrypted_dek (BYTEA)`, `iv (BYTEA)`, `created_at (TIMESTAMPTZ)`.
* `pii_audit_logs`: `id (UUID PK)`, `user_id (UUID)`, `accessor_service (VARCHAR)`, `reason (VARCHAR)`, `accessed_at (TIMESTAMPTZ)`.

### `bki_schema` (`bki-gateway-service`)
* `bki_export_queue`: `id (UUID PK)`, `contract_id (UUID)`, `user_id (UUID)`, `event_type (CONTRACT_ISSUED, INSTALLMENT_PAID, OVERDUE, CONTRACT_CLOSED)`, `payload (JSONB)`, `status (PENDING, EXPORTED, FAILED)`, `created_at (TIMESTAMPTZ)`. (Cursor index on `(status, id)`).
* `processed_events`: `event_id (UUID PK)`, `processed_at (TIMESTAMPTZ)`.

### `scoring_schema` (`risk-scoring-service`)
* `scoring_decisions`: `id (UUID PK)`, `order_id (UUID UNIQUE)`, `user_id (UUID)`, `order_amount (NUMERIC(19,2))`, `track (FAST_TRACK, HEAVY_TRACK)`, `pdn_ratio (NUMERIC(5,2) NULL)`, `score (INT)`, `decision (APPROVED, REJECTED)`, `rejection_reason (VARCHAR NULL)`, `created_at (TIMESTAMPTZ)`.

### `notification_schema` (`notification-service`)
* `notifications`: `id (UUID PK)`, `event_id (UUID UNIQUE)`, `user_id (UUID)`, `channel (SMS, PUSH)`, `template (VARCHAR)`, `status (SENT, FAILED)`, `created_at (TIMESTAMPTZ)`.

---

## 5. Phased Execution Plan & Git Commit Protocol
Execute one phase at a time. Run `mvn test -pl <module> -am` and ensure all tests pass before committing. Update `PROGRESS.md` after each phase.

* **Phase 7: `ledger-service` & Reconciliation**
  * Update `init.sql` and `common-contracts` (add `ContractClosedEvent`, `InstallmentOverdueEvent`).
  * Implement Append-Only Double-Entry Ledger consuming `ORDER_AUTHORIZED` (records receivable + merchant payable + 4% MDR fee) and `PAYMENT_SETTLED` (clears receivable).
  * Implement `ReconciliationJob` (ShedLock + Keyset pagination + Soft-Quarantine).
  * Unit tests (unbalanced entry rejection, penny-exact MDR) + Testcontainers integration test.
  * *Commit:* `feat(ledger): implement append-only double-entry ledger and soft-quarantine reconciliation`
* **Phase 8: `customer-profile-service` (PII Vault)**
  * Implement AES-256-GCM Envelope Encryption, memory zeroing, HMAC-SHA256 Blind Index lookup, and mandatory `pii_audit_logs`.
  * REST API: `POST /internal/v1/profiles`, `GET /internal/v1/profiles/{userId}/pii` (requires `X-Caller-Service` header for audit), `GET /internal/v1/profiles/lookup?passport=...`.
  * Unit + Testcontainers tests verifying ciphertext randomness (different IVs) and O(1) Blind Index lookup.
  * *Commit:* `feat(pii-vault): implement envelope encryption, blind indexing, and pii audit logging`
* **Phase 9: `bki-gateway-service`**
  * Implement Mock BKI Credit Report endpoint (`POST /internal/v1/bki/credit-report` returning deterministic monthly obligations based on passport suffix for testing PDN).
  * Implement Kafka consumer for `bnpl.contracts.events` (`CONTRACT_CLOSED`, `OVERDUE`) saving to `bki_export_queue`.
  * Implement ShedLock nightly batch exporter using Keyset pagination, calling `customer-profile-service` for PII, generating mocked GOST-signed XML payload.
  * *Commit:* `feat(bki): implement bki gateway, mock credit reports, and nightly 218-fz batch exporter`
* **Phase 10: `risk-scoring-service` & Checkout Integration**
  * Implement `POST /v1/scoring/evaluate`: Fast Track (`< 50,000 RUB`) vs. Heavy Track (`>= 50,000 RUB` calling `bki-gateway-service` with Redis caching and PDN > 50% rejection rule).
  * Wire `checkout-service` to call `risk-scoring-service` synchronously (outside `@Transactional`) before charging the 1st share.
  * *Commit:* `feat(scoring): implement fast/heavy track underwriting, pdn calculation, and redis bki cache`
* **Phase 11: `notification-service` & Final E2E Documentation**
  * Implement idempotent Kafka consumers logging mocked SMS/Push dispatches.
  * Update `README.md` with full 8-service architecture diagram and `curl` E2E scenarios (including > 50,000 RUB PDN rejection, PII Blind Index lookup, and Ledger balance check).
  * *Commit:* `feat(notification): implement idempotent notifications and finalize e2e docs`

---

## 6. Agent Context Management Rules
1. **One Module per Session:** Never implement two services in one turn. Focus strictly on the current Phase.
2. **Audit Before Commit:** Before every commit, verify: (a) zero Lombok, (b) all DTOs/Properties are `record`s, (c) zero `@Transactional` around HTTP/Kafka I/O, (d) `// FINTECH-CRITICAL:` comments are present in critical paths.
3. **Update `PROGRESS.md`:** Append completed phase details (endpoints, tables, topics) to `PROGRESS.md` at the end of every phase.