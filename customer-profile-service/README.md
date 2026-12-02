# Customer Profile Service (`customer-profile-service`)

Port **`8085`** · PostgreSQL schema **`pii_schema`** · Zero-trust PII vault storing encrypted customer identity & income profiles using AES-256-GCM envelope encryption, KEK rotation support, HMAC-SHA256 blind indexes, crypto-shredding erasure, and tamper-evident `REQUIRES_NEW` audit logging.

---

## 1. Responsibilities & Core Invariants

- **Zero Plaintext PII Storage:** Customer `fullName`, `passportNumber`, `snils`, `inn`, `phone`, `birthDate`, `registrationAddress`, and `monthlyIncome` are serialized to JSON and encrypted with a fresh per-record 256-bit DEK (`AES/GCM/NoPadding`, `12`-byte IV, `128`-bit GCM tag).
- **Cross-Row Swapping Protection (AAD Binding):** Both `encrypted_pii_blob` (encrypted with DEK) and `encrypted_dek` (`wrapIv || wrappedDekCiphertext`, encrypted with the active 256-bit Master KEK) bind `userId.toString()` as GCM Additional Authenticated Data (`AAD`). Moving ciphertexts or DEKs between users fails GCM authentication.
- **Crypto-Memory Hygiene & Transaction Boundaries:** All `EnvelopeEncryptionService` encrypt/decrypt operations execute *outside* database transactions, with plaintext, DEK, and KEK byte buffers zero-wiped in `finally` blocks.
- **KEK Versioning (`kek_ring` + `active_kek_version`):** New profiles encrypt with `bnpl.pii.active-kek-version` (`v1` by default) while older KEKs remain in `bnpl.pii.kek-ring` for seamless key rotation.
- **Blind Index Deduplication & Lookup:** Normalized passport (upper-cased, stripped of whitespace/`-`) and SNILS values are hashed via HMAC-SHA256 with `bnpl.pii.blind-index-pepper` (`passport_blind_hash`, `snils_blind_hash`), supporting duplicate checks and lookup without decrypting records.
- **Guaranteed Independent Audit Trail (`PiiAuditWriter`):** Reads and erasures write immutable audit records to `pii_schema.pii_audit_logs` in `Propagation.REQUIRES_NEW` so audit logs persist even when caller operations fail or roll back (`outcome`: `GRANTED`, `NOT_FOUND`, etc.). Caller identity (`accessor_service`) is derived exclusively from verified JWT `Authentication.getName()`.
- **GDPR / 152-FZ Crypto-Shredding Erasure:** `DELETE /internal/v1/profiles/{userId}` wipes encrypted blobs/DEKs/blind indexes while leaving the audit trail intact.

---

## 2. Architecture & Transaction Boundaries

```
Authenticated Caller (INTERNAL_SERVICE / ADMIN JWT)
  └─► CustomerProfileController (/internal/v1/profiles/**)
        ├─ Create / Update:
        │    1. Compute HMAC blind hashes + mask phone outside DB Tx
        │    2. EnvelopeEncryptionService.encrypt(userId, payload) outside DB Tx
        │    3. CustomerProfileTransactionService (@Transactional) -> persist encrypted columns + kek_version
        ├─ Decrypt PII (/pii or /batch-pii):
        │    1. Load CustomerProfileEntity rows (@Transactional read)
        │    2. EnvelopeEncryptionService.decrypt(...) outside DB Tx (validates userId AAD)
        │    3. PiiAuditWriter.recordIndependentAudit(REQUIRES_NEW) logs accessor, reason, traceId, clientIp
        └─ Lookup (/lookup):
             Compute passport/snils HMAC blind hash -> query indexed hash -> return masked lookup DTO
```

---

## 3. Database Schema & Liquibase Migrations

- **Master Changelog:** [`db.changelog-master.yaml`](src/main/resources/db/changelog/db.changelog-master.yaml)
- **Migrations:**
  - [`001-init-pii-schema.sql`](src/main/resources/db/changelog/changes/001-init-pii-schema.sql)
  - [`002-r4-pii-hardening.sql`](src/main/resources/db/changelog/changes/002-r4-pii-hardening.sql)
- **PostgreSQL Roles:** Runtime app uses `pii_app`; Liquibase schema owner uses `pii_migrator`.

| Table (`pii_schema`) | Key Columns | Constraints & Indexes |
| --- | --- | --- |
| `customer_profiles` | `user_id`, `phone_masked`, `passport_blind_hash`, `snils_blind_hash`, `encrypted_pii_blob` (`BYTEA`), `encrypted_dek` (`BYTEA`), `iv` (`BYTEA`), `kek_version` (`DEFAULT 'v1'`), `version`, `created_at`, `updated_at` | `PK (user_id)`, `UNIQUE (passport_blind_hash)`, `UNIQUE (snils_blind_hash)`, optimistic `@Version` |
| `pii_audit_logs` | `id`, `user_id`, `accessor_service`, `reason`, `outcome` (`DEFAULT 'GRANTED'`), `trace_id`, `client_ip`, `accessed_at` | `PK (id)`, cursor index `idx_pii_audit_logs_user_cursor (user_id, accessed_at DESC, id DESC)` |

---

## 4. Security & Access Control

Configured in [`PiiSecurityConfig.java`](src/main/java/com/bnpl/pii/config/PiiSecurityConfig.java) using `BnplSecurityFilterFactory`:

| Path Pattern | Required Role / Access |
| --- | --- |
| `/actuator/health/**`, `/actuator/prometheus`, `/actuator/info` | `permitAll` |
| `/internal/**` | `ROLE_INTERNAL_SERVICE` or `ROLE_ADMIN` |
| Any other route | `authenticated()` |

`CustomerProfileController` strictly ignores spoofable identity headers—`accessor_service` in `pii_audit_logs` comes directly from `Authentication.getName()` inside the verified HMAC-SHA256 JWT.

---

## 5. REST API Reference

Controller: [`CustomerProfileController.java`](src/main/java/com/bnpl/pii/controller/CustomerProfileController.java) · Exception handler: [`CustomerProfileExceptionHandler.java`](src/main/java/com/bnpl/pii/controller/CustomerProfileExceptionHandler.java)

All `/internal/v1/profiles/**` endpoints require an `INTERNAL_SERVICE` or `ADMIN` JWT.

| Method & Path | Headers / Params / Body | Response / Status |
| --- | --- | --- |
| `POST /internal/v1/profiles` | `@Valid CreateProfileRequest` (`userId`, `fullName`, `passportNumber`, `snils`, optional `inn`, `phone`, `birthDate`, `registrationAddress`, `monthlyIncome > 0`) | `201 Created` -> `ProfileLookupResponse` (masked phone + blind hashes only) |
| `PUT /internal/v1/profiles/{userId}` | Path `userId`, `@Valid CreateProfileRequest` | `200 OK` -> updated `ProfileLookupResponse` |
| `DELETE /internal/v1/profiles/{userId}` | Optional `X-Access-Reason` header | `204 No Content` (crypto-shreds profile & writes audit log) |
| `GET /internal/v1/profiles/{userId}/pii` | Optional `X-Access-Reason` header | `200 OK` -> `DecryptedPiiResponse` (audits `GRANTED` or `NOT_FOUND`) |
| `POST /internal/v1/profiles/batch-pii` | `@Valid BatchPiiRequest` (`@NotEmpty @Size(max=50) List<UUID> userIds`), optional `X-Access-Reason` | `200 OK` -> `List<DecryptedPiiResponse>` (single batch audit/read) |
| `POST /internal/v1/profiles/lookup` | `@Valid ProfileLookupRequest` (`passportNumber` or `snils`, at least one non-blank) | `200 OK` -> `ProfileLookupResponse` (no decryption needed) |
| `GET /internal/v1/profiles/{userId}/audit-logs` | `lastAccessedAt`, `lastId`, `limit=50` (`1..200`) | `200 OK` -> `List<PiiAuditLogResponse>` (keyset paginated) |

### Error Codes (`ProblemDetail` / `ApiErrorResponse`)

| Exception / Condition | HTTP Status | `errorCode` |
| --- | --- | --- |
| Validation / constraint failure | `400 Bad Request` | `VALIDATION_ERROR` / `CONSTRAINT_VIOLATION` |
| `IllegalArgumentException` | `400 Bad Request` | `BAD_REQUEST` |
| `ProfileNotFoundException` | `404 Not Found` | `NOT_FOUND` |
| Existing profile on create | `409 Conflict` | `PROFILE_ALREADY_EXISTS` |
| Duplicate passport or SNILS blind hash | `409 Conflict` | `DUPLICATE_IDENTITY_DOCUMENT` |
| Unhandled `Exception` | `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` |

### Quick `curl` Examples
```bash
# Create encrypted customer profile (returns masked phone & blind hashes only)
curl -i -X POST http://localhost:8085/internal/v1/profiles \
  -H "Authorization: Bearer $BNPL_INTERNAL_JWT" \
  -H "Content-Type: application/json" \
  -d '{
    "userId":"a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
    "fullName":"Ivan Ivanov",
    "passportNumber":"4510 123456",
    "snils":"112-233-445 95",
    "inn":"770708389312",
    "phone":"+79991234567",
    "birthDate":"1992-05-14",
    "registrationAddress":"Moscow, Tverskaya 1",
    "monthlyIncome":120000.00
  }'

# Decrypt PII with reason header (writes audit log under JWT caller identity)
curl -s http://localhost:8085/internal/v1/profiles/a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d/pii \
  -H "Authorization: Bearer $BNPL_INTERNAL_JWT" \
  -H "X-Access-Reason: RISK_UNDERWRITING"
```

---

## 6. Kafka Integration & Scheduled Jobs

This service is synchronous HTTP-only (`spring-kafka` and `@Scheduled` jobs are intentionally omitted to keep PII access strictly synchronous, auditable, and least-privilege).

---

## 7. Configuration Reference

Defined in [`application.yml`](src/main/resources/application.yml) and [`PiiCryptoProperties.java`](src/main/java/com/bnpl/pii/config/PiiCryptoProperties.java):

| Property | Env / Default | Purpose |
| --- | --- | --- |
| `server.port` | `8085` | HTTP server port |
| `spring.datasource.*` | `pii_app` / `PiiAppPass2026!` | Runtime PostgreSQL pool (`open-in-view: false`, `statement_timeout=5000ms`) |
| `spring.liquibase.*` | `pii_migrator` / `PiiMigratorPass2026!` | Liquibase migration credentials (`default-schema: pii_schema`) |
| `bnpl.pii.master-kek-base64` | `PII_MASTER_KEK_BASE64` | Base64-encoded 256-bit (32-byte) AES Master KEK |
| `bnpl.pii.blind-index-pepper` | `PII_BLIND_INDEX_PEPPER` | Secret pepper for passport/SNILS HMAC-SHA256 blind indexes |
| `bnpl.pii.active-kek-version` | `v1` | Key version label for new encryptions |
| `bnpl.pii.kek-ring` | `{}` (map) | Versioned KEK ring (`version -> base64`) for key rotation decryption |
| `bnpl.security.internal-auth-secret` | `INTERNAL_AUTH_SECRET` | Shared HMAC secret for internal service/admin JWTs |

---

## 8. Observability & Testing

- **Health & Metrics Endpoints:** `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`, `/actuator/info`.
- **Audit Queryability:** Operators can audit all PII access history per customer via `GET /internal/v1/profiles/{userId}/audit-logs` with cursor pagination (`lastAccessedAt`, `lastId`).
- **Running Locally & Tests:**
  ```bash
  # Build & run customer-profile-service unit + Testcontainers suite (8 tests)
  mvn test -pl common-contracts,customer-profile-service -am -B

  # Run service locally (requires infra from root docker-compose.yml)
  mvn spring-boot:run -pl customer-profile-service
  ```
- **Test Suites (`8` tests):**
  - `EnvelopeEncryptionServiceTest` (AES-256-GCM round-trip, AAD swap tampering rejection, KEK rotation, blind hash normalization, phone masking)
  - `CustomerProfileIntegrationTest` (Testcontainers PostgreSQL — CRUD, duplicate blind hash rejection, crypto-shredding, JWT identity enforcement, `REQUIRES_NEW` audit logs)
