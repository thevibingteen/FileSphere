# ☁️ FileSphere

**Secure Cloud File Management with Behaviour-Based Ransomware Detection and Verified Disaster Recovery**

[![CI](https://github.com/thevibingteen/FileSphere/actions/workflows/ci.yml/badge.svg)](https://github.com/thevibingteen/FileSphere/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-17-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3.4-brightgreen)
![MySQL](https://img.shields.io/badge/Database-MySQL%208%20%2F%20H2-blue)
![AWS S3](https://img.shields.io/badge/Storage-AWS%20S3%20%7C%20AES--256--GCM-amber)
[![CI](https://github.com/thevibingteen/FileSphere/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/thevibingteen/FileSphere/actions/workflows/ci.yml)

> **B.Tech CSE Final-Year Major Project — Group G331**
>
> **Department of Computer Engineering & Applications, GLA University, Mathura**
>
> Supervised by **Ms. Surbhi Agarwal**

---

## 1. Overview & Motivation
Traditional personal storage and naive student cloud projects suffer from four recurring weaknesses: storing raw file blobs in relational databases, trusting client-supplied IDs without ownership checks (IDOR), exposing storage URLs publicly, and lacking runtime resilience against ransomware-like bulk encryption, overwrite, or deletion bursts.

**FileSphere** solves these gaps end-to-end as a production-inspired cloud storage platform combining:
1. **Strict Storage/Metadata Separation** — Encrypted objects reside in a private **Amazon S3** bucket (`STORAGE_PROVIDER=s3`) or local **AES-256-GCM** encrypted store (`STORAGE_PROVIDER=local`), while **MySQL 8** manages users, folder trees, version pointers, shares, multipart upload state, telemetry, and recovery checkpoints across 15 relational tables.
2. **Resumable Multi-GB Multipart Uploads** — Files up to **5 GB** upload cleanly via browser-direct presigned S3 part PUTs (`S3_PRESIGNED`) or chunked server streaming (`SERVER_CHUNKED`), with pause/resume, `ListParts` reconciliation, quota reservation locks, and automatic crash/restart finalization recovery.
3. **Behaviour-Based Ransomware Detection** — Post-commit domain events feed a 5-minute (`300s`) sliding-window scoring engine (`0–100`) that detects mass deletion, rapid version modification, unusual upload bursts, and combined multi-vector attacks with burst deduplication and escalation.
4. **Automatic Protective Mode (`HTTP 423 Locked`)** — High-risk scores (`>= 50`) automatically lock destructive and overwrite operations per account at the service/transaction layer while leaving reads, downloads, Trash restores, and clean recovery restores functional.
5. **SHA-256 Verified Disaster Recovery & TOCTOU Protection** — Every upload, download, version restore, public share stream, and checkpoint restore enforces streaming SHA-256 verification and object-identity pinning (`If-Match`, S3 `VersionId`, or bounded staging/preflight pinning), preserving clean checkpoints even after Trash permanent deletion.

---

## 2. Visual Showcase (Enterprise Console UI)

FileSphere features an AWS-inspired dark enterprise console built with zero external JS framework dependencies.

| Public Entry (`index.html`) | Storage & Security Dashboard (`dashboard.html`) |
|---|---|
| ![Landing Page](docs/screenshots/landing.png) | ![Dashboard](docs/screenshots/dashboard.png) |

| Drive Workspace & Multipart Queue (`files.html`) | Security Center & Active Protective Mode (`security.html`) |
|---|---|
| ![My Files](docs/screenshots/files.png) | ![Security Center](docs/screenshots/security-center.png) |

| Verified Disaster Recovery Center (`recovery.html`) |
|---|
| ![Recovery Center](docs/screenshots/recovery-center.png) |

See [`docs/screenshots/README.md`](docs/screenshots/README.md) for screen-by-screen details.

---

## 3. Core Capabilities

| Domain | Implemented Capabilities |
|---|---|
| **Identity & Access** | Register, login, logout, profile management, password updates, `USER` / `ADMIN` roles, BCrypt password hashing, stateless HS256 JWT authentication |
| **Drive & Search** | Hierarchical nested folders, create/rename/move/empty-check delete, single-request uploads (`<= 25 MB`), SHA-256 duplicate content rejection (`409`), category filters (`documents`, `images`, `videos`, `archives`), multi-field search & sorting |
| **Large-File Multipart (`<= 5 GB`)** | Adaptive queue (`S3_PRESIGNED` direct-to-S3 or `SERVER_CHUNKED`), 16 MB parts, pause/resume/abort, idempotent `clientUploadId`, pessimistic quota reservations, background cleanup & stalled finalization recovery |
| **Collaboration & Versioning** | Immutable version keys per content revision, `USER` shares (`VIEWER` / `EDITOR`), time-limited revocable `LINK` shares (`VIEWER`), instant revocation, audit `ActivityLog` |
| **Threat & Recovery Defense** | Real-time behavioural risk gauge (`0–100`), alert triage (`OPEN` → `ACKNOWLEDGED` → `RESOLVED`), automatic `423 LOCKED` protective isolation, protected recovery checkpoints, `IntegrityIncident` logs, verify-before-restore |

---

## 4. Security Architecture & Threat Guarantees
* **Zero Direct Object Exposure:** Amazon S3 bucket keeps all four Block Public Access controls enabled, default encryption (`SSE-S3` or optional `AWS_S3_KMS_KEY_ID`), versioning, CORS (`ETag` exposed for direct part PUTs), and a TLS-only bucket policy ([`deploy/aws/`](deploy/aws/)).
* **Least-Privilege IAM:** Server role grants strictly `s3:ListBucket` (single bucket) plus six scoped object actions (`PutObject`, `GetObject`, `GetObjectVersion`, `DeleteObject`, `AbortMultipartUpload`, `ListMultipartUploadParts`).
* **Anti-IDOR & Safe Responses:** Every endpoint extracts identity strictly from the verified JWT principal; foreign or missing resource IDs uniformly return `404` (`403` on non-admin cross-account protection endpoints). Production profile suppresses stack traces and internal error details.
* **Upload Validation:** Server validates file extensions (default `pdf,doc,docx,txt,jpg,jpeg,png,zip,mkv,mp4,mov,avi,webm`), blocks unsafe executable/script/HTML content types, sanitizes filenames before object key generation (`users/{ownerId}/folders/{folderId}/{uuid}-{safeName}`), and enforces per-user storage quotas (`10 GB` default) atomically under pessimistic DB locks.
* **No Unverified Public Share Redirects:** `GET /api/shared/links/{token}` streams SHA-256 verified bytes through `IntegrityVerificationService` in both `s3` and `local` modes with `Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`, and `X-Frame-Options: DENY`.

---

## 5. Behaviour-Based Ransomware Detection (Phase 6)
Events are emitted strictly on `TransactionPhase.AFTER_COMMIT` (`RansomwareDetectionListener` in `PROPAGATION_REQUIRES_NEW`) so failed uploads/validations never inflate scores and detector errors never fail legitimate file actions. Read-only traffic (downloads, logins, browsing, Trash/version restores) and scheduled background recovery jobs (`recoveryMode=true`) are ignored.

| Rule Category | Default 300s Condition | Score | Semantics |
|---|---|---|---|
| `MASS_DELETION` | `>= 8` distinct trashed/deleted files | `+55` | Deduplicates by `resource_id` so Trash + Permanent Delete on one file counts once |
| `RAPID_MODIFICATION` | `>= 10` distinct files receiving new versions | `+45` | Attributed to acting user (`owner` or shared `EDITOR`); multiple edits on one file count once |
| `UNUSUAL_UPLOAD_BURST` | (`>= 20` uploads & `>= 512 MiB`) OR `>= 35` uploads | `+25` | Single large multi-GB file = 1 event (ignored) |
| `COMBINED_SUSPICIOUS_BEHAVIOUR` | `>= 2` independent primary rules in window | `+20` | Compound pattern bonus; total score clamped `0–100` |

**Severity Bands & Triage:** `LOW` (`0–24`, no alert), `MEDIUM` (`25–49`), `HIGH` (`50–74`), `CRITICAL` (`75–100`). Alerts deduplicate per user (`active_deduplication_key = "ACTIVE:USER:<id>"`), re-open if escalated, and record a resolution watermark (`resolved_event_watermark`) upon `RESOLVED`.

---

## 6. Automatic Protective Mode (Phase 7)
When live evaluation reaches `activation-risk-threshold` (`50` by default), `ProtectiveModeService` activates persistent per-account isolation (`AccountProtectionState` with unique lock key `USER_<id>`), surviving restarts while leaving unrelated users untouched.

| Operation | Status During `ACTIVE` Mode | HTTP Response |
|---|---|---|
| Move file to Trash (`DELETE /api/files/{id}`) | Blocked | `423 Locked` (`PROTECTIVE_MODE_ACTIVE`) |
| Permanent delete (`DELETE /api/files/{id}/permanent`) | Blocked | `423 Locked` (`PROTECTIVE_MODE_ACTIVE`) |
| Delete folder (`DELETE /api/folders/{id}`) | Blocked | `423 Locked` (`PROTECTIVE_MODE_ACTIVE`) |
| New file version (`POST /api/files/{id}/versions` + multipart version finalize) | Blocked | `423 Locked` (`PROTECTIVE_MODE_ACTIVE`) |
| Downloads, listings, Trash restore, verified checkpoint/version restore, alert triage | **Permitted** | Normal `200 OK` |

Releasing requires `POST /api/security/protection/release` with explicit `confirmed: true`, a 10–500 character rationale, and alert acknowledgement/resolution first (`require-alert-review-before-release=true`). Both owners (`allow-self-release=true`) and `Role.ADMIN` cross-account operators (`allow-admin-release=true`) are supported with full audit trails (`protection_audit_logs`).

---

## 7. SHA-256 Verified Disaster Recovery & TOCTOU Protection (Phase 8 & 9)
* **Trusted Checkpoints:** Clean uploads outside Protective Mode with `riskScore < 25` automatically register protected `RecoveryCheckpoint` records retaining backing S3/local object references across Trash permanent deletes (`retain-checkpoints-on-permanent-delete=true`).
* **Untrusted Uploads Skipped Safely:** Uploads during high-risk states log `CHECKPOINT_SKIPPED_UNTRUSTED_STATE` rather than creating false trusted recovery points.
* **End-to-End Streaming Verification & TOCTOU Pinning:**
  1. Single-PUT S3 objects with AWS `FULL_OBJECT` Base64 SHA-256 headers and validator (`ETag` or real `VersionId`) stream once via `If-Match(ETag)` + pinned `VersionId` wrapped in `VerifyingDigestInputStream` (`409 FILE_INTEGRITY_CORRUPTED` + `IntegrityIncident` on `412 Precondition Failed` or checksum mismatch).
  2. Multipart (`COMPOSITE`), legacy, or `local` AES-256-GCM objects up to `256 MiB` (`app.recovery.download-staging-max-bytes`) stage once into an owner-restricted temporary file and verify full SHA-256 **before** sending `HTTP 200 OK` headers.
  3. Objects above `256 MiB` without `FULL_OBJECT` SHA-256 run preflight GET #1 followed by GET #2 pinned strictly to GET #1's observed `ETag`/`VersionId` or `ciphertextSize:mtime:gcmNonce` identity token.
* **Verify-Before-Restore:** Restoring a checkpoint (`POST /api/recovery/checkpoints/{id}/restore`) streams and verifies stored SHA-256 bytes prior to materializing a recovered file (even while Protective Mode remains `ACTIVE`, falling back to root if the original folder was deleted).

---

## 8. High-Level System Architecture

```mermaid
flowchart TD
  U[User browser] -->|HTTPS| V[Vercel frontend\nHTML · CSS · JavaScript]
  V -->|/api/* rewrite| R[Railway · Spring Boot 3.3.4 API]
  R -->|JPA / Hibernate| DB[(Railway MySQL\n15 metadata and audit tables)]
  R -->|AWS SDK v2| S3[(Private Amazon S3\nfile objects and versions)]
  U -.->|Short-lived presigned part PUTs\nfor large multipart uploads| S3
  R --> B[Security and business services\nJWT · ownership · ransomware detection\nProtective Mode · SHA-256 recovery]
```

Detailed diagrams & sequences: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) · Security deep dive: [`docs/SECURITY_DETECTION.md`](docs/SECURITY_DETECTION.md)

---

## 9. Database & Storage Design
FileSphere persists structured metadata and audit logs across **15 normalized JPA tables**:
`users`, `folders`, `files`, `file_versions`, `file_shares`, `multipart_upload_sessions`, `multipart_upload_parts`, `activity_logs`, `security_behavior_events`, `security_alerts`, `account_protection_states`, `protection_audit_logs`, `recovery_checkpoints`, `integrity_incidents`, and `recovery_audit_logs`.

Complete ER diagram, columns, indexes, and storage separation rationale: [`docs/DATABASE.md`](docs/DATABASE.md)

---

## 10. Technology Stack
* **Backend:** Java 17, Spring Boot 3.3.4 (`spring-boot-starter-web`, `data-jpa`, `security`, `validation`), Hibernate ORM 6, `jjwt` 0.12.6, Maven
* **Storage & Cloud:** AWS SDK for Java v2 (`2.42.0` — `s3`, `S3Presigner`, `signin`), local AES-256-GCM encrypted file store (`FILESPHERE_ENCRYPTION_KEY`)
* **Databases:** MySQL 8 (`mysql-connector-j`), H2 (automated test suite & `local-demo` profile)
* **Frontend:** Vanilla HTML5, CSS3 design-token system (`style.css`, `app.css`, `auth.css`), 13 modular ES JavaScript files (`upload-manager.js`, `security-monitor.js`, `recovery-center.js`, `files.js`, etc.)
* **Testing & DevOps:** JUnit 5, Mockito, Spring MockMvc, Docker multi-stage Alpine non-root build, Docker Compose, GitHub Actions CI

---

## 11. Repository Structure

```text
FileSphere/
├── .github/workflows/ci.yml              # Automated Maven verify + Docker image CI
├── deploy/aws/                           # Least-privilege IAM, TLS-only, S3 CORS, lifecycle, EC2 trust JSONs
├── docs/                                 # Architecture, API, Database, AWS setup, Security, Testing, Deployment, Report
│   └── screenshots/                      # Curated dark enterprise UI captures
├── scripts/
│   └── run-filesphere-mysql.ps1          # Secure interactive PowerShell launcher (local-mysql-demo profile)
├── src/main/
│   ├── java/com/filesphere/
│   │   ├── config/                       # S3Config & @ConfigurationProperties bindings (Ransomware, Protection, Integrity)
│   │   ├── controller/                   # 12 REST controllers (/api/*)
│   │   ├── dto/                          # Request/response contracts
│   │   ├── entity/                       # 15 JPA entities + status enums
│   │   ├── exception/                    # GlobalExceptionHandler + domain exceptions (409, 410, 413, 423)
│   │   ├── repository/                   # 15 Spring Data JPA repositories with pessimistic locks & indexes
│   │   ├── security/                     # JWT filter, SecurityConfig, CustomUserDetailsService
│   │   ├── service/                      # File, Multipart, Security, Protection, Recovery & S3/Crypto services
│   │   └── util/                         # FileUtils validation, MIME & key sanitization
│   └── resources/
│       ├── application*.properties       # Base, prod, local-mysql-demo, and local-demo profiles
│       └── static/                       # 11 HTML pages, 3 stylesheets, 13 JS modules
├── src/test/                             # 28 default test classes (210 tests) + 1 opt-in live-aws class
├── .env.example                          # Non-secret configuration template
├── Dockerfile                            # Multi-stage Maven build -> non-root JRE Alpine container
├── docker-compose.yml                    # App + private MySQL 8 local orchestration
└── pom.xml                               # Maven project descriptor & live-aws profile
```

---

## 12. Getting Started & Local Execution

**Prerequisites:** Java 17+, Maven 3.9+, MySQL 8 (for default/prod MySQL profiles). AWS CLI v2 (`aws login --profile filesphere-dev`) or IAM credentials are only needed when `STORAGE_PROVIDER=s3`.

### Option A — Windows PowerShell Launcher (MySQL 8 + AWS S3 Demo)
Ensure MySQL service `MySQL80` and `filesphere_db` exist (see [`docs/DATABASE.md`](docs/DATABASE.md)), then run:

```powershell
.\scripts\run-filesphere-mysql.ps1
```
The launcher verifies `MySQL80`, securely prompts for `DB_PASSWORD` and `JWT_SECRET` without echoing or CLI exposure, configures process-scoped environment variables, starts `target\filesphere-0.0.1-SNAPSHOT.jar` (`local-mysql-demo` profile on port `18089`), and clears temporary variables on exit.

### Option B — Offline Local Mode (AES-256-GCM Local Store + Local H2 or MySQL)
Run without AWS using encrypted local storage (`STORAGE_PROVIDER=local`):

```powershell
$env:JWT_SECRET="replace-with-32+-char-random-secret-key-01"
$env:STORAGE_PROVIDER="local"
$env:FILESPHERE_ENCRYPTION_KEY="<base64-encoded-32-byte-aes-key>"
mvn spring-boot:run "-Dspring-boot.run.profiles=local-demo"
```
Open **`http://localhost:8080`**.

### Option C — Docker Compose (App + MySQL 8 Containerized)
```bash
cp .env.example .env      # Set DB_PASSWORD, MYSQL_ROOT_PASSWORD, JWT_SECRET, STORAGE_PROVIDER
docker compose up --build
```

---

## 13. Configuration Profiles & Key Environment Variables

| Profile | Activation | Database | Default Storage |
|---|---|---|---|
| Base default | *(none)* | MySQL (`${DB_URL}`, `${DB_USERNAME}`, `${DB_PASSWORD}`) | `local` |
| `local-mysql-demo` | `--spring.profiles.active=local-mysql-demo` | Local MySQL 8 (`filesphere_db`) | `s3` |
| `local-demo` | `--spring.profiles.active=local-demo` | File-backed H2 (`./data/filesphere-demo`) | Inherits base (`local` unless set) |
| `prod` | `SPRING_PROFILES_ACTIVE=prod` | External MySQL (Railway MySQL in the current live deployment; RDS is an alternative) | `s3` |
| `test` | `@ActiveProfiles("test")` | In-memory H2 (`create-drop`) | `local` |

Core variables (full template in [`.env.example`](.env.example)): `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET` (`>= 32` UTF-8 bytes), `STORAGE_PROVIDER` (`s3` \| `local`), `AWS_REGION`, `AWS_S3_BUCKET_NAME`, `AWS_S3_KMS_KEY_ID`, `FILESPHERE_ENCRYPTION_KEY` (required for `local`), `MAX_FILE_SIZE_MB` (`25`), `MULTIPART_MAX_FILE_SIZE_BYTES` (`5368709120`), `RANSOMWARE_*`, `PROTECTION_*`, `RECOVERY_*`.

---

## 14. Running Automated Tests

```powershell
# Default suite: 210 tests across 28 classes (in-memory H2 + local AES storage, offline-safe)
mvn test
```

* **Executed by default (`mvn test` / `mvn verify`):** `210` tests (`122` unit/configuration across `16` classes + `88` integration/security/restart-persistence across `12` classes). Zero external DB or AWS accounts needed.
* **Live AWS Test (`-Plive-aws`):** `LiveAwsS3IntegrationTest` (`@Tag("live-aws")`, `1` test) is excluded by default via `pom.xml` `<excludedGroups>live-aws</excludedGroups>` and runs only when explicitly invoked with `-Plive-aws` and valid AWS S3 configuration.

---

## 15. Live Deployment Overview

The current presentation/demo deployment uses **Vercel for the static frontend**, **Railway for the Spring Boot API and MySQL database**, and **Amazon S3 for file objects**. Vercel rewrites `/api/*` requests to the Railway API; the backend accesses the configured S3 bucket using credentials held in Railway environment variables. Large multipart uploads can use short-lived presigned S3 part URLs.

- **Live frontend:** https://filesphere-web.vercel.app/
- **Production API:** https://filesphere-api-production.up.railway.app/
- **Source repository:** https://github.com/thevibingteen/FileSphere

The self-managed **EC2 + RDS + Caddy** instructions are retained as an alternative deployment path, not the current hosting topology. See [`docs/PHASE14-DEPLOYMENT.md`](docs/PHASE14-DEPLOYMENT.md), [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md), and [`docs/AWS_SETUP.md`](docs/AWS_SETUP.md).

---

## 16. Known Limitations & Planned Enhancements
* **Stateless Token Lifecycle:** JWTs are stored client-side in `localStorage` with 24 h expiry; HttpOnly refresh token rotation and revocation blocklists are planned enhancements.
* **Standalone Admin Portal:** `Role.ADMIN` supports cross-account Protective Mode status inspection and release (`/api/security/protection/*`); dedicated global Admin analytics and user-management dashboards remain future work.
* **Additional Production Hardening:** Login rate-limiting / AWS WAF, e-mail verification & password reset, standalone file rename API, Flyway database migrations, thumbnail previews, and optional hybrid ML anomaly scoring alongside deterministic rules.

---

## 17. Documentation Index

| Document | Contents |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Layer diagrams, multipart flow, sharing, Phase 6–9 security & TOCTOU design |
| [`docs/API.md`](docs/API.md) | Complete REST contract across all 12 controllers (`200`–`502` statuses & JSON schemas) |
| [`docs/DATABASE.md`](docs/DATABASE.md) | MySQL schema, 15 tables, relationships, local MySQL setup & H2 migration notes |
| [`docs/SECURITY_DETECTION.md`](docs/SECURITY_DETECTION.md) | Phase 6–8 detection math, `423` policy table, SHA-256 recovery walkthrough & traceability matrix |
| [`docs/AWS_SETUP.md`](docs/AWS_SETUP.md) | Private S3 bucket, CORS for multipart uploads, lifecycle & 7-permission IAM guide |
| [`docs/PHASE13-TESTING.md`](docs/PHASE13-TESTING.md) | Complete breakdown of all 28 test classes, offline execution & `curl` checks |
| [`docs/PHASE14-DEPLOYMENT.md`](docs/PHASE14-DEPLOYMENT.md) | Current Vercel + Railway + S3 deployment, plus optional self-managed EC2/RDS guide |
| [`docs/PROJECT_REPORT.md`](docs/PROJECT_REPORT.md) | Academic project summary, module breakdown, viva Q&A & resume points |

---

## 18. Contributors & Project Notice
**GLA University, Mathura — B.Tech CSE Final-Year Major Project (Group G331)**

* **Members:** Vansh Gupta · Suraj Singh · Saumitra Misra · Indrajeet Yadav · Utkarsh Singh
* **Supervisor:** Ms. Surbhi Agarwal

Developed for academic evaluation and security engineering demonstration. No license file is currently attached; please contact the authors before redistributing commercially.
