# BNPL (Buy Now, Pay Later) Production Fintech Platform

Production-grade, fault-tolerant **Buy Now, Pay Later (BNPL)** microservices platform built with **Java 21**, **Spring Boot 3.3.x**, **PostgreSQL 16** (isolated schemas + Liquibase), **Redis 7** (idempotency, velocity, BKI cache, ShedLock), and **Apache Kafka (KRaft)**.

---

## 8-Service Architecture Overview

Purchases are split into **4 installments (25% every 2 weeks)**:
* **Real-time Underwriting (`risk-scoring-service`):** Routes `< 50,000 RUB` through **Fast Track** (stop-list + Redis velocity) and `>= 50,000 RUB` through **Heavy Track** (PII Vault + Redis-cached BKI credit report + regulatory `PDN <= 50%` enforcement).
* **1st Installment (25%):** Charged synchronously via `payment-service` during checkout (outside `@Transactional`).
* **Installments 2, 3, 4 (25% each):** Scheduled at `+14`, `+28`, `+42` days with the **Penny-Balancing Invariant** (`Share_4 = Total - (Share_1 + Share_2 + Share_3)`), billed asynchronously via distributed ShedLock + Keyset/Cursor pagination.
* **Double-Entry General Ledger & 218-FZ / 152-FZ Compliance:** Append-only accounting with 4% MDR calculation, nightly Soft-Quarantine reconciliation, AES-256-GCM PII Vault with blind indexing, BKI batch export, and idempotent customer notifications.

```
                         +--------------------+
                         |   Client / Web     |
                         +---------+----------+
                                   |
                1. POST /v1/orders/checkout
                                   v
                      +------------+-------------+
                      |     checkout-service     | (Port 8081 / checkout_schema)
                      +--+--------------------+--+
                         |                    |
  2a. Sync Risk Check    |                    |  2b. Sync 1st Share Charge (25%)
  [Outside @Transactional]                    |  [Outside @Transactional]
                         v                    v
      +------------------+--+              +--+--------------------+
      | risk-scoring-service|              |    payment-service    |
      | (8087 / scoring_db) |              |  (8082 / payment_db)  |
      +---+--------------+--+              +-----------+-----------+
          |              |                             |
          | Redis BKI    | Heavy Track (>=50k RUB)     | Mock Bank + HMAC Webhook
          | Cache (24h)  v                             | Outbox -> PAYMENT_SETTLED
          |    +---------+---------+                   |
          +--->|bki-gateway-service|<-----+            |
               | (8086 / bki_schema)      |            |
               +---------+---------+      |            |
                         |                |            |
         PII + Income    |   218-FZ Export|            |
         (X-Caller-Svc)  v                |            |
               +---------+---------+      |            |
               | customer-profile  |      |            |
               | (8085 / pii_schema|      |            |
               | AES-256-GCM+Audit)|      |            |
               +-------------------+      |            |
                                          |            |
  ======================= Apache Kafka (KRaft) =======================
   Topics:
    - bnpl.orders.events        (ORDER_AUTHORIZED)
    - bnpl.payments.commands    (ProcessPaymentCommand)
    - bnpl.payments.results     (PAYMENT_SETTLED / PaymentResultEvent)
    - bnpl.contracts.events     (CONTRACT_CLOSED / OVERDUE / PAID)
    - bnpl.notifications.commands
  ====================================================================
      |                    |                     |
      v                    v                     v
+-----+--------+   +-------+--------+   +--------+-------------+
|schedule-svc  |   | ledger-service |   | notification-service |
|(8083)        |   | (8084)         |   | (8088)               |
|4-Share+Cron  |   | Double-Entry   |   | Idempotent SMS/Push  |
+--------------+   | Soft-Quarantine|   +----------------------+
                   +----------------+
```

---

## Microservices Directory

| Service | Port | PostgreSQL Schema | Key Responsibilities |
| :--- | :--- | :--- | :--- |
| **`checkout-service`** | `8081` | `checkout_schema` | Order lifecycle, sync risk-scoring & 1st-share payment orchestration outside `@Transactional`, Transactional Outbox (`ORDER_AUTHORIZED`). |
| **`payment-service`** | `8082` | `payment_schema` | Payment intents, Redis idempotency, Mock Acquiring Bank, HMAC-SHA256 webhooks, Outbox (`PAYMENT_SETTLED`), keyset settled-orders export. |
| **`schedule-service`** | `8083` | `schedule_schema` | 4-share penny-balanced schedules, Redis ShedLock + Keyset billing cron, `@Version` optimistic locking, contract event emission. |
| **`ledger-service`** | `8084` | `ledger_schema` | Append-only double-entry General Ledger (`sum(DEBIT) == sum(CREDIT)`), 4% MDR, ShedLock reconciliation with Soft-Quarantine. |
| **`customer-profile-service`** | `8085` | `pii_schema` | 152-FZ PII Vault: AES-256-GCM envelope encryption (per-record DEK + key zeroing), HMAC-SHA256 blind index lookup, mandatory `pii_audit_logs`. |
| **`bki-gateway-service`** | `8086` | `bki_schema` | 218-FZ Credit Bureau gateway: deterministic mock credit reports, idempotent contract event queue, ShedLock GOST-signed XML batch export. |
| **`risk-scoring-service`** | `8087` | `scoring_schema` | Real-time underwriting: Fast Track (`< 50,000 RUB`) vs Heavy Track (`>= 50,000 RUB`) with Redis 24h BKI cache, stop-list, velocity, `PDN <= 50%`. |
| **`notification-service`** | `8088` | `notification_schema` | Idempotent Kafka consumer (`processed_events`) dispatching mocked SMS/Push notifications without duplicate sends. |

---

## Mandatory Engineering Standards Enforced

1. **Zero Lombok:** Pure Java 21 `record`s for DTOs, Kafka payloads, and `@ConfigurationProperties`; explicit constructors/getters on JPA entities.
2. **Strict Transaction Boundaries:** Zero HTTP (`RestClient`), Kafka publishing, Redis I/O, or AES-GCM crypto inside `@Transactional` blocks; short transactions live in dedicated `*TransactionService` beans.
3. **Keyset / Cursor Pagination:** Zero `OFFSET / LIMIT` in batch jobs (`schedule-service`, `ledger-service`, `bki-gateway-service`, `payment-service`).
4. **Financial Precision & Double-Entry:** `BigDecimal` (`NUMERIC(19,2)`), `RoundingMode.HALF_UP`, penny-balanced 4th installment, append-only ledger (`@PreUpdate`/`@PreRemove` guards + `REVERSED` compensating entries).
5. **PCI DSS SAQ-A & 152-FZ PII Security:** Never store raw PAN/CVV or log raw PII; AES-256-GCM envelope encryption with memory wiping (`Arrays.fill(..., 0)`) and blind indexing.

---

## Local Infrastructure & Running All 8 Services

### 1. Start Infrastructure (PostgreSQL 16, Redis 7, Kafka KRaft, Kafka UI)
```bash
docker-compose up -d
```
* **PostgreSQL 16:** `localhost:5432` (`bnpl_db` / `bnpl_admin` / `BnplSuperSecretDbPass2026!`)
* **Redis 7:** `localhost:6379` (`BnplRedisSecretPass2026!`)
* **Kafka (KRaft):** `localhost:9092` | **Kafka UI:** `http://localhost:8080`

### 2. Build & Run Full Test Suite
```bash
mvn clean test
```

### 3. Start Microservices (separate terminals)
```bash
mvn spring-boot:run -pl customer-profile-service
mvn spring-boot:run -pl bki-gateway-service
mvn spring-boot:run -pl risk-scoring-service
mvn spring-boot:run -pl payment-service
mvn spring-boot:run -pl checkout-service
mvn spring-boot:run -pl schedule-service
mvn spring-boot:run -pl ledger-service
mvn spring-boot:run -pl notification-service
```

---

## End-to-End Verification Scenarios (`curl` + SQL)

### Scenario 1: Store Encrypted PII & O(1) Blind Index Lookup (`customer-profile-service`)
Create an encrypted customer profile (`USER_1` with clean passport `4510123456`, `USER_2` with high-debt passport `45109999`):
```bash
curl -X POST http://localhost:8085/internal/v1/profiles \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "fullName": "Ivan Petrov",
    "passportNumber": "4510 123456",
    "snils": "123-456-789 01",
    "inn": "770123456789",
    "phone": "+79991234567",
    "birthDate": "1990-05-15",
    "registrationAddress": "Moscow, Tverskaya 1",
    "monthlyIncome": 100000.00
  }'

curl -X POST http://localhost:8085/internal/v1/profiles \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "22222222-2222-2222-2222-222222222222",
    "fullName": "Alexey Volkov",
    "passportNumber": "4510 9999",
    "snils": "987-654-321 09",
    "inn": "770999888777",
    "phone": "+79997654321",
    "birthDate": "1988-02-10",
    "registrationAddress": "Moscow, Lenina 5",
    "monthlyIncome": 100000.00
  }'
```

Perform an **O(1) Blind Index lookup** (no decryption, no audit log created):
```bash
curl "http://localhost:8085/internal/v1/profiles/lookup?passport=4510123456"
```

Read decrypted PII (requires `X-Caller-Service` header and writes a 152-FZ audit log):
```bash
curl http://localhost:8085/internal/v1/profiles/11111111-1111-1111-1111-111111111111/pii \
  -H "X-Caller-Service: admin-audit-cli" \
  -H "X-Access-Reason: E2E_VERIFICATION"

curl http://localhost:8085/internal/v1/profiles/11111111-1111-1111-1111-111111111111/audit-logs
```

---

### Scenario 2: Fast Track Checkout (`< 50,000 RUB`, $100.00 / 100.00 RUB)
```bash
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-FAST-001",
    "totalAmount": 100.00,
    "pan": "4111222233334444"
  }'
```

---

### Scenario 3: Heavy Track (`>= 50,000 RUB`) — Approval & PDN > 50% Rejection (`risk-scoring-service`)
**Case A (Approved Heavy Track — `USER_1`, BKI obligations `15,000 / 100,000 = 0.15` PDN):**
```bash
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-HEAVY-OK-001",
    "totalAmount": 60000.00,
    "pan": "4111222233334444"
  }'
```

**Case B (Rejected Heavy Track — `USER_2` passport `4510 9999`, BKI obligations `90,000 / 100,000 = 0.90 > 0.50` PDN):**
```bash
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "22222222-2222-2222-2222-222222222222",
    "merchantOrderId": "ORDER-HEAVY-PDN-REJECT",
    "totalAmount": 75000.00,
    "pan": "4111222233334444"
  }'
```
*(Returns `"status": "REJECTED"` without charging `payment-service`.)*

Verify direct scoring & 24h Redis BKI cache hit (`bkiCacheHit: true` on 2nd call):
```bash
curl -X POST http://localhost:8087/v1/scoring/evaluate \
  -H "Content-Type: application/json" \
  -d '{
    "orderId": "33333333-3333-3333-3333-333333333333",
    "userId": "22222222-2222-2222-2222-222222222222",
    "orderAmount": 75000.00,
    "cardBlindHash": "sample_hash_001",
    "passportNumber": "45109999",
    "monthlyIncome": 100000.00
  }'
```

---

### Scenario 4: Idempotency & Deterministic Bank Failure
```bash
# Duplicate merchantOrderId returns existing order without charging again
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-FAST-001",
    "totalAmount": 100.00,
    "pan": "4111222233334444"
  }'

# Card ending in 0000 triggers Mock Bank INSUFFICIENT_FUNDS
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-FAIL-001",
    "totalAmount": 50.00,
    "pan": "4111222233330000"
  }'
```

---

### Scenario 5: Double-Entry Ledger Balance & Reconciliation (`ledger-service`)
Check General Ledger trial balance (`sum(DEBIT) == sum(CREDIT)`, 4% MDR fee) and order journal entries:
```bash
curl http://localhost:8084/v1/ledger/accounts
curl http://localhost:8084/v1/ledger/entries/<ORDER_ID>
curl -X POST http://localhost:8084/v1/ledger/reconciliation/run
curl http://localhost:8084/v1/ledger/quarantine
```

---

### Scenario 6: Repayment Schedule, Billing Cron, BKI Export & Notifications
```bash
# Inspect 4-share penny-balanced schedule
curl http://localhost:8083/v1/schedules/<ORDER_ID>

# Trigger nightly ShedLock keyset billing cron
curl -X POST http://localhost:8083/v1/schedules/billing/run

# Trigger 218-FZ BKI GOST-signed XML batch export
curl -X POST http://localhost:8086/v1/bki/export/run
curl http://localhost:8086/v1/bki/queue

# Inspect idempotent customer notifications
curl http://localhost:8088/v1/notifications/user/11111111-1111-1111-1111-111111111111
```

---

### Scenario 7: PostgreSQL Verification Across All 8 Schemas
```bash
docker exec -it bnpl-postgres psql -U bnpl_admin -d bnpl_db
```
```sql
SELECT id, merchant_order_id, total_amount, status FROM checkout_schema.bnpl_orders;
SELECT id, order_id, amount, card_mask, card_token, status FROM payment_schema.payment_intents;
SELECT id, order_id, total_amount, remaining_debt, status FROM schedule_schema.payment_schedules;

-- Double-entry General Ledger trial balance (must equal 0 difference)
SELECT direction, SUM(amount) FROM ledger_schema.ledger_lines GROUP BY direction;
SELECT order_id, expected_amount, actual_amount, reason, status FROM ledger_schema.reconciliation_quarantine;

-- PII Vault & 152-FZ Audit Logs
SELECT user_id, phone_masked, passport_blind_hash, length(encrypted_pii_blob) FROM pii_schema.customer_profiles;
SELECT user_id, accessor_service, reason, accessed_at FROM pii_schema.pii_audit_logs;

-- BKI Queue, Risk Scoring, Notifications
SELECT contract_id, event_type, status FROM bki_schema.bki_export_queue;
SELECT order_id, track, pdn_ratio, score, decision, rejection_reason FROM scoring_schema.scoring_decisions;
SELECT event_id, user_id, channel, template, status FROM notification_schema.notifications;
```
