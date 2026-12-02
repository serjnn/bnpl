# BNPL (Buy Now, Pay Later) Production Fintech Platform

Production-grade, fault-tolerant **Buy Now, Pay Later (BNPL)** microservices platform built with **Java 21**, **Spring Boot 3.3.x**, **PostgreSQL 16** (isolated schemas, least-privilege `*_migrator`/`*_app` roles, PgBouncer, Liquibase), **Redis 7** (atomic Lua idempotency & sliding-window velocity, single-flight BKI cache, ShedLock), **Apache Kafka (KRaft)** (Transactional Outbox `SKIP LOCKED` + `bnpl.dlq`), **HS256 internal service JWTs**, and **Micrometer Prometheus observability**.

---

## 8-Service Architecture Overview

Purchases are split into **4 installments (25% every 2 weeks)** using `RoundingMode.DOWN` for shares `1..3` and placing remainder kopeks on share `4`:
* **Real-time Underwriting (`risk-scoring-service`):** Evaluates cumulative active BNPL exposure (`activeExposure + orderAmount >= 50,000 RUB` via replicated Kafka events) to block split-order structuring. Routes `< 50,000 RUB` through **Fast Track** (stop-list + atomic Redis Lua sliding velocity, fail-closed `503` on Redis outage) and `>= 50,000 RUB` through **Heavy Track** (authoritative PII Vault KYC/income + single-flight Redis BKI cache + regulatory `PDN <= 50%` including external + BNPL obligations).
* **1st Installment (25%):** Charged synchronously via `payment-service` during checkout (strictly outside `@Transactional`), transitioning timeouts cleanly to `PAYMENT_UNKNOWN` (`202 Accepted`) for async reconciliation/voiding without ghost charges.
* **Installments 2, 3, 4 (25% each):** Scheduled at `+14`, `+28`, `+42` days with the **Penny-Balancing Invariant**, billed asynchronously via Redis ShedLock + composite `(due_date, id)` keyset pagination, `+1d/+3d/+7d` `GRACE_PERIOD` dunning before `OVERDUE`, and `@Version` optimistic locking.
* **Double-Entry General Ledger & 218-FZ / 152-FZ Compliance:** Database-enforced append-only ledger (`forbid_ledger_mutation` triggers + `REVOKE UPDATE, DELETE` + `UNIQUE(reversed_entry_id)`), nightly SQL `SUM` bidirectional reconciliation with Soft-Quarantine resolution workflow, AES-256-GCM PII Vault with `userId` AAD binding & multi-KEK rotation, PCI-free BKI batch export with exponential retry backoff, and single-transaction crash-safe notification inbox + `SKIP LOCKED` retries.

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
  [Bearer JWT, No @Tx]   |                    |  [Bearer JWT, No @Tx]
                         v                    v
      +------------------+--+              +--+--------------------+
      | risk-scoring-service|              |    payment-service    |
      | (8087 / scoring_db) |              |  (8082 / payment_db)  |
      +---+--------------+--+              +-----------+-----------+
          |              |                             |
          | Redis BKI    | Heavy Track (>=50k RUB)     | Mock Bank + HMAC Webhook
          | SingleFlight v                             | Outbox -> PAYMENT_SETTLED
          |    +---------+---------+                   |
          +--->|bki-gateway-service|<-----+            |
               | (8086 / bki_schema)      |            |
               +---------+---------+      |            |
                         |                |            |
         PII + Income    |   218-FZ Batch |            |
         [Bearer JWT]    v                |            |
               +---------+---------+      |            |
               | customer-profile  |      |            |
               | (8085 / pii_schema|      |            |
               | AES-GCM AAD+Audit)|      |            |
               +-------------------+      |            |
                                          |            |
  ======================= Apache Kafka (KRaft) =======================
   Topics:
    - bnpl.orders.events        (ORDER_AUTHORIZED)
    - bnpl.payments.commands    (ProcessPaymentCommand)
    - bnpl.payments.results     (PAYMENT_SETTLED / PaymentResultEvent)
    - bnpl.contracts.events     (CONTRACT_CLOSED / OVERDUE / PAID)
    - bnpl.notifications.commands
    - bnpl.dlq                  (Dead Letter Queue for poison pills)
  ====================================================================
      |                    |                     |
      v                    v                     v
+-----+--------+   +-------+--------+   +--------+-------------+
|schedule-svc  |   | ledger-service |   | notification-service |
|(8083)        |   | (8084)         |   | (8088)               |
|4-Share+Cron  |   | Append-Only GL |   | Atomic Inbox + Retry |
+--------------+   | Soft-Quarantine|   +----------------------+
                   +----------------+
```

---

## Microservices Directory

| Service | Port | PostgreSQL Schema | Key Responsibilities |
| :--- | :--- | :--- | :--- |
| **`checkout-service`** | `8081` | `checkout_schema` | Atomic `INSERT ON CONFLICT` order claim, sync scoring & 1st-share payment (`PAYMENT_UNKNOWN` recovery + void), `SKIP LOCKED` Outbox (`ORDER_AUTHORIZED`). |
| **`payment-service`** | `8082` | `payment_schema` | Payment tokens (`/v1/payments/tokenize`), atomic Lua Redis idempotency + payload hash check (`422`), Mock Bank (`4500ms` timeout -> `UNKNOWN`), HMAC webhook state machine, `SKIP LOCKED` Outbox, keyset settled lookup. |
| **`schedule-service`** | `8083` | `schedule_schema` | 4-share penny-balanced schedules, Redis ShedLock + partial keyset billing cron, `+1d/+3d/+7d` dunning retries, `@Version` optimistic locking, transactional Outbox. |
| **`ledger-service`** | `8084` | `ledger_schema` | PostgreSQL trigger-protected append-only General Ledger, `UNIQUE` reversal guard (`409`), 4% MDR, SQL `SUM` bidirectional reconciliation + Soft-Quarantine resolve API. |
| **`customer-profile-service`** | `8085` | `pii_schema` | 152-FZ PII Vault: AES-256-GCM envelope encryption with `userId` AAD + KEK rotation (`kekRing`), `POST /lookup` blind index, verified-JWT `pii_audit_logs`, GDPR/152-FZ erasure (`DELETE`). |
| **`bki-gateway-service`** | `8086` | `bki_schema` | 218-FZ Credit Bureau gateway: mock credit reports, PCI-free contract queue, ShedLock deduplicated `batch-pii` GOST-signed XML export with exponential backoff & `202` async trigger. |
| **`risk-scoring-service`** | `8087` | `scoring_schema` | Cumulative exposure tracking via Kafka, authoritative PII Vault PDN (`NUMERIC(9,4)` external + BNPL burden), fail-closed Redis Lua sliding velocity, single-flight BKI cache, stop-list CRUD. |
| **`notification-service`** | `8088` | `notification_schema` | Single-Tx `processed_events` + `PENDING` inbox, external dispatch + backoff (`RETRYING`/`FAILED`), `FOR UPDATE SKIP LOCKED` retry job, keyset-paginated notification history. |

---

## Mandatory Engineering Standards Enforced

1. **Zero Lombok:** Pure Java 21 `record`s for DTOs, Kafka payloads, and `@ConfigurationProperties`; explicit constructors/getters + `Persistable<UUID>` on JPA entities.
2. **Strict Transaction Boundaries & PgBouncer Readiness:** `spring.jpa.open-in-view: false`, Hikari `statement_timeout`/`lock_timeout`/`leak-detection-threshold`, and zero HTTP, Kafka, Redis, or AES-GCM calls inside `@Transactional`.
3. **Zero H2 & Least-Privilege Schemas:** All tests run against PostgreSQL 16 + Liquibase Testcontainers using `*_migrator` for schema DDL and `*_app` for runtime DML.
4. **Zero `OFFSET / LIMIT`:** Keyset cursor pagination across all batch pollers and listing APIs (`schedule`, `ledger`, `payment`, `customer-profile`, `bki-gateway`, `risk-scoring`, `notification`).
5. **Security & Observability:** HS256 service JWTs (`BNPL_INTERNAL_AUTH_SECRET`) enforce `401`/`403` RFC 7807 `ProblemDetail` responses on `/internal/**` and operational/admin endpoints; Prometheus metrics (`/actuator/prometheus`), liveness/readiness probes (`/actuator/health/readiness`), and MDC `correlationId`/`traceId`/`orderId` are enabled across all 8 services.

---

## Local Infrastructure & Running All 8 Services

### 1. Start Infrastructure (PostgreSQL 16, PgBouncer, Redis 7, Kafka KRaft, Kafka UI)
```bash
docker-compose up -d
```
* **PostgreSQL 16:** `localhost:5432` (**PgBouncer:** `localhost:6432`, DB: `bnpl_db`, Admin: `bnpl_admin` / `BnplSuperSecretDbPass2026!`)
* **Redis 7:** `localhost:6379` (`BnplRedisSecretPass2026!`)
* **Kafka (KRaft):** `localhost:9092` | **Kafka UI:** `http://localhost:8080`
* **Internal Service JWT Secret (`BNPL_INTERNAL_AUTH_SECRET`):** defaults locally to `bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c`.

### 2. Build & Run Full Test Suite
```bash
mvn test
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

### 4. Mint an Internal Service/Admin JWT for Local `curl` Admin Calls
```bash
export SERVICE_JWT=$(python3 - <<'PY'
import base64, hashlib, hmac, json, time
b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b'=').decode()
hdr = b64(b'{"alg":"HS256","typ":"JWT"}')
now = int(time.time())
pay = b64(json.dumps({"sub":"ops-admin-cli","roles":["ROLE_INTERNAL_SERVICE","ROLE_ADMIN"],"iat":now,"exp":now+3600}, separators=(',',':')).encode())
sig = b64(hmac.new(b"bnpl_internal_auth_secret_dev_2026_9f8e7d6c5b4a3f2e1d0c", f"{hdr}.{pay}".encode(), hashlib.sha256).digest())
print(f"{hdr}.{pay}.{sig}")
PY
)
```

---

## Observability & Business KPIs

Every service exposes unauthenticated ops endpoints and RFC 7807 ProblemDetail error responses:
* **Liveness & Readiness:** `GET /actuator/health/liveness`, `GET /actuator/health/readiness`
* **Prometheus Scrape Endpoint:** `GET /actuator/prometheus`
* **Custom Fintech KPIs:**
  * `bnpl.checkout.outcomes` (`outcome` tag: `AUTHORIZED`, `REJECTED`, `PAYMENT_UNKNOWN`)
  * `bnpl.outbox.dispatched` / `bnpl.outbox.failed` (`service`, `topic`, `terminal` tags)
  * `bnpl.reconciliation.quarantined` (`direction`, `reason` tags)
  * `bnpl.bki.cache.requests` (`result=hit|miss`), `bnpl.scoring.decisions` (`track`, `decision`)

---

## End-to-End Verification Scenarios (`curl` + SQL)

### Scenario 1: Store Encrypted PII, `POST` Blind Index Lookup & Audited Read (`customer-profile-service`)
Create an encrypted customer profile (`USER_1` with clean passport `4510123456`, `USER_2` with high-debt passport `45109999`):
```bash
curl -X POST http://localhost:8085/internal/v1/profiles \
  -H "Authorization: Bearer $SERVICE_JWT" \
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
  -H "Authorization: Bearer $SERVICE_JWT" \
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

Perform an **O(1) Blind Index lookup** via JSON body (no plaintext PII in query URLs, no audit log created):
```bash
curl -X POST http://localhost:8085/internal/v1/profiles/lookup \
  -H "Authorization: Bearer $SERVICE_JWT" \
  -H "Content-Type: application/json" \
  -d '{"passportNumber": "4510123456"}'
```

Read decrypted PII (`accessor_service` is recorded from the verified JWT `sub` principal) and inspect keyset-paginated audit logs:
```bash
curl http://localhost:8085/internal/v1/profiles/11111111-1111-1111-1111-111111111111/pii \
  -H "Authorization: Bearer $SERVICE_JWT" \
  -H "X-Access-Reason: E2E_VERIFICATION"

curl "http://localhost:8085/internal/v1/profiles/11111111-1111-1111-1111-111111111111/audit-logs?limit=20" \
  -H "Authorization: Bearer $SERVICE_JWT"
```

---

### Scenario 2: Card Tokenization & Fast Track Checkout (`< 50,000 RUB`)
```bash
# Tokenize PAN into SAQ-A safe card_token
TOKEN_RESP=$(curl -s -X POST http://localhost:8082/v1/payments/tokenize \
  -H "Content-Type: application/json" \
  -d '{"userId": "11111111-1111-1111-1111-111111111111", "pan": "4111222233334444"}')
echo "$TOKEN_RESP"

curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-FAST-001",
    "totalAmount": 100.00,
    "currency": "RUB",
    "pan": "4111222233334444"
  }'
```

---

### Scenario 3: Heavy Track (`>= 50,000 RUB`) — Approval & PDN > 50% Rejection (`risk-scoring-service`)
**Case A (Approved Heavy Track — `USER_1`, external BKI `15,000` + new BNPL `60,000 / 2 = 30,000` -> `45,000 / 100,000 = 0.4500 <= 0.50`):**
```bash
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-HEAVY-OK-001",
    "totalAmount": 60000.00,
    "currency": "RUB",
    "pan": "4111222233334444"
  }'
```

**Case B (Rejected Heavy Track — `USER_2` passport `4510 9999`, `PDN > 0.50` / delinquency):**
```bash
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "22222222-2222-2222-2222-222222222222",
    "merchantOrderId": "ORDER-HEAVY-PDN-REJECT",
    "totalAmount": 75000.00,
    "currency": "RUB",
    "pan": "4111222233334444"
  }'
```
*(Returns `"status": "REJECTED"` without charging `payment-service`.)*

Verify direct scoring (requires `Bearer $SERVICE_JWT`, fetches authoritative KYC/income from PII Vault) & Redis single-flight BKI cache hit (`bkiCacheHit: true` on 2nd call):
```bash
curl -X POST http://localhost:8087/v1/scoring/evaluate \
  -H "Authorization: Bearer $SERVICE_JWT" \
  -H "Content-Type: application/json" \
  -d '{
    "orderId": "33333333-3333-3333-3333-333333333333",
    "userId": "22222222-2222-2222-2222-222222222222",
    "orderAmount": 75000.00,
    "cardBlindHash": "sample_hash_001"
  }'
```

---

### Scenario 4: Idempotency, Parameter Mismatch (`422`), & Deterministic Bank Failure
```bash
# Duplicate merchantOrderId returns existing order without charging again
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-FAST-001",
    "totalAmount": 100.00,
    "currency": "RUB",
    "pan": "4111222233334444"
  }'

# Card ending in 0000 triggers Mock Bank INSUFFICIENT_FUNDS
curl -X POST http://localhost:8081/v1/orders/checkout \
  -H "Content-Type: application/json" \
  -d '{
    "userId": "11111111-1111-1111-1111-111111111111",
    "merchantOrderId": "ORDER-FAIL-001",
    "totalAmount": 50.00,
    "currency": "RUB",
    "pan": "4111222233330000"
  }'
```

---

### Scenario 5: Append-Only Double-Entry Ledger & Reconciliation (`ledger-service`)
```bash
curl -H "Authorization: Bearer $SERVICE_JWT" http://localhost:8084/v1/ledger/accounts
curl -H "Authorization: Bearer $SERVICE_JWT" http://localhost:8084/v1/ledger/entries/<ORDER_ID>
# Async HTTP 202 trigger for bidirectional SQL SUM reconciliation
curl -H "Authorization: Bearer $SERVICE_JWT" -X POST http://localhost:8084/v1/ledger/reconciliation/run
curl -H "Authorization: Bearer $SERVICE_JWT" "http://localhost:8084/v1/ledger/quarantine?status=OPEN&limit=50"
```

---

### Scenario 6: Repayment Schedule, Billing Cron, BKI Export & Notifications
```bash
# Inspect 4-share penny-balanced schedule
curl http://localhost:8083/v1/schedules/<ORDER_ID>

# Trigger nightly ShedLock keyset billing cron (202 Accepted)
curl -H "Authorization: Bearer $SERVICE_JWT" -X POST http://localhost:8083/v1/schedules/billing/run

# Trigger 218-FZ BKI GOST-signed XML batch export (202 Accepted) & keyset queue listing
curl -H "Authorization: Bearer $SERVICE_JWT" -X POST http://localhost:8086/v1/bki/export/run
curl -H "Authorization: Bearer $SERVICE_JWT" "http://localhost:8086/v1/bki/queue?limit=50"

# Inspect idempotent keyset-paginated customer notifications
curl "http://localhost:8088/v1/notifications/user/11111111-1111-1111-1111-111111111111?limit=50"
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

-- PII Vault & Verified-Principal 152-FZ Audit Logs
SELECT user_id, phone_masked, kek_version, passport_blind_hash, length(encrypted_pii_blob) FROM pii_schema.customer_profiles;
SELECT user_id, accessor_service, reason, outcome, accessed_at FROM pii_schema.pii_audit_logs;

-- BKI Queue, Risk Scoring & Exposure, Notifications
SELECT contract_id, event_type, status, retry_count, export_batch_id, gost_digest FROM bki_schema.bki_export_queue;
SELECT order_id, track, pdn_ratio, score, decision, rejection_reason FROM scoring_schema.scoring_decisions;
SELECT user_id, active_exposure, updated_at FROM scoring_schema.customer_exposure;
SELECT event_id, user_id, channel, template, status, retry_count FROM notification_schema.notifications;
```
