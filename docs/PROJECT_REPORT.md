# FileSphere — Project Report Summary

* **Project Title:** FileSphere: Secure Cloud File Management with Behaviour-Based Ransomware Detection and Verified Disaster Recovery
* **Institution:** GLA University, Mathura — Department of Computer Engineering & Applications
* **Project Type:** B.Tech CSE Final-Year Major Project · **Group:** G331
* **Supervisor:** Ms. Surbhi Agarwal
* **Team Members:** Vansh Gupta · Suraj Singh · Saumitra Misra · Indrajeet Yadav · Utkarsh Singh
* **Repository:** https://github.com/thevibingteen/FileSphere

---

## 1. Abstract
**FileSphere** is a full-stack secure cloud file management platform built with **Java 17, Spring Boot 3.3.4, Spring Security (JWT), MySQL 8, AWS SDK v2 for Amazon S3, and an AES-256-GCM encrypted local storage provider**. The platform separates encrypted binary storage (AWS S3 or encrypted local disk) from relational metadata in MySQL across 15 database tables, supporting hierarchical folders, multi-GB resumable multipart uploads (browser-direct presigned S3 PUTs and backend server chunks up to 5 GB), SHA-256 deduplication, version history, granular user/link sharing, real-time **behaviour-based ransomware detection**, automated service-layer **Automatic Protective Mode (`HTTP 423 Locked`)**, and **SHA-256 Verified Disaster Recovery** with object-identity-pinned downloads (`TOCTOU` protection). The backend and dark AWS-inspired enterprise console are verified by **210 automated unit, integration, security, and restart-persistence tests** across 28 test classes.

---

## 2. Problem Statement
Conventional personal and ad-hoc cloud storage solutions face four compounding risks:
1. Local drives and e-mail attachments lack centralized version history, auditability, and reliable remote access.
2. Naively built web drives store binaries inside relational databases or expose predictable S3 URLs/IDs, creating IDOR and data-exfiltration vulnerabilities.
3. Even with encrypted storage, credentialed ransomware or malicious scripts on a client device can rapidly encrypt, overwrite, or bulk-delete user files before administrators notice.
4. Disaster recovery mechanisms often skip cryptographic integrity checks prior to restoration or allow unverified raw redirects when serving public links.

---

## 3. Objectives
1. Decouple object storage (`STORAGE_PROVIDER=s3` on private AWS S3 or `STORAGE_PROVIDER=local` using AES-256-GCM) from transactional metadata in MySQL.
2. Enforce strict server-side authorization (`404` for unauthorized/foreign resources) and stateless HS256 JWT authentication.
3. Support resumable multi-GB uploads (`<= 5 GB`) via presigned S3 multipart PUTs and durable async/reconcilable server finalization without JVM memory buffering.
4. Detect suspicious ransomware-like file burst behaviour (`MASS_DELETION`, `RAPID_MODIFICATION`, `UNUSUAL_UPLOAD_BURST`, `COMBINED_SUSPICIOUS_BEHAVIOUR`) within a 5-minute sliding window.
5. Automatically engage per-account **Protective Mode (`423 LOCKED`)** at `riskScore >= 50` while keeping read and recovery operations online.
6. Verify uploaded, downloaded, shared, and restored payloads end-to-end against SHA-256 digests, retaining verified checkpoints across permanent Trash deletion.

---

## 4. Architecture & Storage Separation

**Current live deployment:** The public demo is served by Vercel (static frontend), with `/api/*` requests rewritten to the Railway-hosted Spring Boot API. Railway also hosts the production MySQL service. The API uses the AWS SDK to access the configured private Amazon S3 bucket; short-lived presigned part URLs support browser-direct large multipart uploads. The repository's EC2 + RDS guide is an alternative self-managed deployment, not the currently deployed topology.
* **Presentation Tier (`src/main/resources/static/`):** 11 HTML screens (`index`, `login`, `register`, `dashboard`, `files`, `shared`, `trash`, `activity`, `security`, `recovery`, `profile`) backed by 13 vanilla ES modules in a dark enterprise console theme (`#202224` canvas, `#172B42` sidebar, `#111315` surfaces).
* **API & Security Tier:** 12 Spring REST controllers (`/api/auth`, `/api/users`, `/api/files`, `/api/files/multipart`, `/api/folders`, `/api/shared`, `/api/dashboard`, `/api/activity`, `/api/security`, `/api/security/protection`, `/api/recovery`, `/api/health`) behind `JwtAuthenticationFilter` (`BCrypt` password hashing, stateless sessions).
* **Business & Detection Services (`service/`):** Ownership checks, quota reservations under pessimistic locks, post-commit `SecurityBehaviorEventPublisher` (`TransactionPhase.AFTER_COMMIT`) + `RansomwareDetectionListener` (`REQUIRES_NEW`), `ProtectiveModeService` (`active_slot_key` lock), `IntegrityVerificationService` (`VerifyingDigestInputStream`), and `RecoveryService`.
* **Storage Tier (`S3Service`):** Dual provider supporting AWS S3 (SSE-S3/SSE-KMS, versioning, TLS-only bucket policy, CORS, scoped 7-action IAM role) and AES-256-GCM local files (`LOCAL_STORAGE_DIR`).
* **Database Tier (`15` tables — MySQL 8 in dev/prod, H2 in tests):** `users`, `folders`, `files`, `file_versions`, `file_shares`, `multipart_upload_sessions`, `multipart_upload_parts`, `activity_logs`, `security_behavior_events`, `security_alerts`, `account_protection_states`, `protection_audit_logs`, `recovery_checkpoints`, `integrity_incidents`, `recovery_audit_logs`.

See [`ARCHITECTURE.md`](ARCHITECTURE.md), [`DATABASE.md`](DATABASE.md), [`API.md`](API.md), and [`SECURITY_DETECTION.md`](SECURITY_DETECTION.md) for complete diagrams and specifications.

---

## 5. Module Descriptions

| Module | Primary Classes | Responsibility |
|---|---|---|
| **Auth & Users** | `AuthService`, `UserService`, `JwtUtil`, `JwtAuthenticationFilter`, `SecurityConfig` | Registration, login, JWT verification, profile updates, password changes |
| **Files & Folders** | `FileService`, `FolderService`, `FileUtils` | Single-request uploads (`<= 25 MB`), duplicate SHA-256 checks, moves, search/sort, hierarchical folders |
| **Multipart Engine** | `MultipartUploadService`, `MultipartCleanupScheduler`, `FinalizationRecoveryScheduler`, `OrphanedObjectRecoveryService` | Multi-GB presigned S3 / chunked local uploads (`<= 5 GB`), quota reservations, pause/resume, crash-safe async finalization |
| **Versioning & Sharing** | `FileVersionService`, `FileShareService`, `ShareController` | Immutable version keys, `USER` (`VIEWER`/`EDITOR`) & `LINK` (`VIEWER`, timed, revocable) sharing |
| **Ransomware Detection** | `RansomwareDetectionService`, `RansomwareDetectionListener`, `SecurityBehaviorEventPublisher` | Post-commit 300s sliding window scoring (`0–100`), burst deduplication, escalation, resolution watermarks |
| **Protective Mode** | `ProtectiveModeService`, `ProtectionController`, `ProtectiveModeActiveException` | Per-account automatic `423 LOCKED` guard on destructive/overwrite routes; self & `ADMIN` auditable release |
| **Integrity & Recovery** | `IntegrityVerificationService`, `RecoveryService`, `VerifyingDigestInputStream`, `RecoveryController` | Streaming SHA-256 verification on downloads/restores/share links, `FULL_OBJECT` / `If-Match` / `VersionId` / staging TOCTOU defenses, protected checkpoints, `IntegrityIncident` tracking |
| **Dashboard & Audit** | `DashboardService`, `ActivityLogService` | Real-time storage/security/recovery summaries and immutable user action logs |

---

## 6. Implemented Security Guarantees & Testing Summary
* **Zero Direct Unverified Redirects:** Public `/api/shared/links/{token}` endpoints stream SHA-256 verified bytes through `IntegrityVerificationService` in both `s3` and `local` modes (`Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`), failing closed with `409 FILE_INTEGRITY_CORRUPTED` if object bytes or identity change mid-flight.
* **Least-Privilege AWS IAM:** The application policy ([`deploy/aws/iam-policy-filesphere-app.json`](../deploy/aws/iam-policy-filesphere-app.json)) restricts bucket listing and object actions to the configured bucket and `users/*` object prefix. The current Railway deployment supplies AWS credentials through backend environment variables; an EC2 instance role is an alternative for self-managed EC2 hosting.
* **Automated Verification:** The default suite contains `210` tests across `28` test classes (`122` unit/configuration tests and `88` integration/security/restart-persistence tests). The GitHub Actions badge in the README reports the current CI result.
  * **122** Unit & configuration tests across **16** classes (`ProfileConfigurationTest`, `JwtUtilTest`, `FileUtilsTest`, `S3ServiceTest`, `FileServiceTest`, `FileShareServiceTest`, `FileVersionServiceTest`, `MultipartUploadServiceTest`, `Phase4FMultipartQueueServiceTest`, `OrphanedObjectRecoveryServiceTest`, `DashboardServiceTest`, `RansomwareDetectionServiceTest`, `ProtectiveModeServiceTest`, `IntegrityVerificationServiceTest`, `VerifyingDigestInputStreamTest`, `RecoveryServiceTest`).
  * **88** Integration, security, and restart-persistence tests across **12** classes (`FileSphereApplicationTests`, `SecurityIntegrationTest`, `FileApiIntegrationTest`, `Phase4FBulkUploadAndSharingIntegrationTest`, `RansomwareDetectionIntegrationTest`, `ProtectiveModeIntegrationTest`, `IntegrityAndRecoveryIntegrationTest`, `CrossFeatureRegressionIntegrationTest`, and 4 `Persistent*RestartIntegrationTest` classes).
  * **1** opt-in `@Tag("live-aws")` integration class (`LiveAwsS3IntegrationTest`, executed separately via `-Plive-aws`).
* **Curated Verification Captures:** Verified dark enterprise desktop captures are archived in [`docs/screenshots/`](screenshots/README.md) (`landing.png`, `dashboard.png`, `files.png`, `security-center.png`, `recovery-center.png`).

---

## 7. Known Limitations vs. Future Enhancements
| Area | Current Implementation | Future Enhancement |
|---|---|---|
| **Authentication Tokens** | Stateless HS256 JWT stored in browser `localStorage` (24 h expiry, client-side logout) | HttpOnly/SameSite cookie refresh rotation and server-side token blocklist |
| **Admin Portal** | `Role.ADMIN` supports cross-account Protective Mode inspection and release (`/api/security/protection/*`) | Dedicated multi-tenant Admin analytics dashboard, global audit explorer, and user management endpoints |
| **Account Controls** | Registration/login/profile/password change validated cleanly | Login rate limiting (Bucket4j / AWS WAF), e-mail verification, and password reset flow |
| **File Operations** | Folder rename implemented; files preserve original names across versions | Standalone file rename endpoint and inline media preview thumbnails |
| **Threat Engine** | Explainable deterministic rule engine + `423` protective lockdown + SHA-256 recovery | Hybrid ML behavioural anomaly scoring alongside existing deterministic rules |
| **Schema Management** | Hibernate `update` (dev) / `validate` (`prod` profile) | Versioned database migrations with Flyway or Liquibase |

---

## 8. Viva Preparation Q&A
1. **Why store binaries in S3/local encrypted storage and metadata in MySQL?** Relational queries (folder trees, ownership, SHA-256 duplicate lookup, sharing, alert windows, checkpoints) run fast in MySQL without bloating table spaces with multi-GB binary blobs; S3/encrypted files keep object storage scalable and cheap.
2. **How does FileSphere prevent IDOR (Insecure Direct Object Reference)?** Every query resolves the actor solely from the verified JWT principal (`principal.getId()`) and checks ownership or active share permissions (`findByIdAndOwnerId`, `getAccessibleFile`, `getEditableFile`). Unauthorized/foreign IDs return `404` (never `403` confirming existence).
3. **How are 3–5 GB uploads handled without out-of-memory errors?** Client requests initiate a persisted `MultipartUploadSession` (`POST /api/files/multipart/init`), reserve quota under a pessimistic owner lock, upload 16 MB parts either directly to S3 via short-lived presigned PUT URLs (`S3_PRESIGNED`) or via chunked streaming (`SERVER_CHUNKED`), and finalize asynchronously via S3 `ListParts` reconciliation.
4. **Why publish ransomware telemetry on `TransactionPhase.AFTER_COMMIT` in `REQUIRES_NEW`?** Failed validations or rolled-back requests must never inflate risk scores, and any error inside the alert engine must never block or roll back legitimate user file operations.
5. **How does Automatic Protective Mode avoid false-positive bricking and locking other users out?** State is isolated per user (`active_slot_key = USER_<id>`). Reaching `riskScore >= 50` blocks destructive deletes and version overwrites (`423 PROTECTIVE_MODE_ACTIVE`), while reads, downloads, Trash restores, and clean Recovery Checkpoint restores stay enabled. Release stamps `releasedEventWatermark` so benign follow-up operations do not immediately re-trigger protection.
6. **How does FileSphere close TOCTOU (Time-of-Check to Time-of-Use) download tampering gaps?** Single-PUT S3 objects with `FULL_OBJECT` SHA-256 stream pinned via `If-Match(ETag)` + real `VersionId` (`412` on mismatch); multipart/legacy/local objects `<= 256 MiB` verify into an ephemeral private temp file before sending `HTTP 200 OK`; larger objects verify via preflight GET #1 followed by pinned GET #2 matched against GET #1's observed `ETag`/`VersionId` or local `ciphertextSize:mtime:gcmNonce` identity. Public share links verify bytes server-side (`no-referrer`) instead of redirecting via raw S3 URLs.

---

## 9. Resume Summary
**FileSphere — Secure Cloud File Management, Behaviour-Based Ransomware Detection & Verified Disaster Recovery** (Java 17, Spring Boot 3.3, MySQL 8, AWS S3, IAM, Docker) · https://github.com/thevibingteen/FileSphere
* Engineered a dual-storage (`AWS S3` + `AES-256-GCM` local) Spring Boot cloud drive with HS256 JWT security, server-side IDOR isolation, version history, SHA-256 deduplication, granular sharing, and resumable multi-GB (`<= 5 GB`) multipart uploads.
* Built a post-commit behavioural ransomware detection engine (`MASS_DELETION`, `RAPID_MODIFICATION`, `UNUSUAL_UPLOAD_BURST`), database-locked Automatic Protective Mode (`HTTP 423`), and TOCTOU-hardened SHA-256 Verified Disaster Recovery checkpoints surviving permanent deletion.
* Includes 210 automated unit, integration, security, and restart-persistence tests (JUnit 5, Mockito, MockMvc, H2), Docker non-root packaging, and a GitHub Actions CI workflow.
