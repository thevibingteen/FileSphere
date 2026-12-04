# Architecture

## 1. Layers
```mermaid
flowchart LR
  U[User browser<br/>HTML + CSS + JS] -->|HTTPS + JWT| C[Controllers<br/>REST API]
  C --> S[Services<br/>business + security rules]
  S --> R[Repositories<br/>Spring Data JPA]
  R --> DB[(MySQL<br/>metadata)]
  S --> S3S[S3Service<br/>AWS SDK v2]
  S3S --> B[(Amazon S3<br/>PRIVATE bucket)]
```
* **Controller** – receives HTTP, validates input shape, calls a service. No business logic.
* **Service** – the rules: ownership checks, duplicate detection, trash, versions, sharing.
* **Repository** – turns Java method calls into SQL.
* **S3Service** – the *only* class that knows about S3 (swap storage = change one class).

## 2. Current production deployment

The live demonstration is deployed as three independently managed services. GitHub stores the source code and CI workflow; it is not the production database or file store.

```mermaid
flowchart TD
  G[GitHub repository\nsource code and CI] --> V[Vercel deployment]
  U[User browser] -->|HTTPS| V
  V -->|Static HTML · CSS · JavaScript| U
  V -->|/api/* rewrite| R[Railway · Spring Boot API]
  R -->|Spring Data JPA| DB[(Railway MySQL)]
  R -->|AWS SDK v2 · scoped IAM credentials| S3[(Private Amazon S3 bucket)]
  U -.->|Short-lived presigned PUT URLs\nfor multipart parts| S3
```

- **Vercel** serves the static frontend from `src/main/resources/static/`. Its `vercel.json` rewrite forwards `/api/*` requests to the Railway API.
- **Railway API service** runs the Java 17 / Spring Boot application with the `prod` profile. Production settings use `ddl-auto=validate`, suppress SQL logging and hide internal error details.
- **Railway MySQL service** stores users, file/folder metadata, versions, shares, multipart state, activity, security events, alerts, and recovery records.
- **Amazon S3** stores file bytes and object versions. The application accesses it using AWS SDK credentials supplied through Railway environment variables; the IAM policy is scoped to the configured bucket and the `users/*` object prefix.
- **GitHub Actions** runs the Maven verification workflow on pushes to `main` and pull requests. Vercel, Railway, and AWS settings/secrets are configured in their respective platforms rather than committed to Git.

The EC2 + RDS + Caddy topology described in older deployment notes is an optional self-managed alternative; it is not the current live demo hosting arrangement.

## 3. Request flow: upload
1. For a regular upload, the browser sends `POST /api/files/upload` with `Authorization: Bearer <JWT>`. For a large multipart upload, it first calls the multipart API to create a session and obtain short-lived presigned part URLs.
2. `JwtAuthenticationFilter` verifies the token → knows the user id (never taken from the request body).
3. `FileService` checks: folder belongs to user, extension allowed, size ≤ limit, not empty.
4. SHA-256 of the bytes is computed; if the user already has an active file with the same hash → `409 This file already exists.`
5. Filename sanitised; key = `users/{userId}/folders/{folderId|root}/{uuid}-{safeName}`.
6. Regular uploads are stored by the backend through `S3Service` using S3 server-side encryption (SSE-S3 by default, or SSE-KMS when configured). For large multipart uploads, the browser sends parts directly to S3 using short-lived presigned URLs; the backend validates and finalizes the upload.
7. Metadata row in `files`, first row in `file_versions`, row in `activity_logs`.

## 4. Request flow: download by another user
`GET /api/files/{id}/download` → `getAccessibleFile`: owner **or** an active (not revoked, not expired) `USER` share → else `404`.
Bytes are streamed from S3 through the server, so the browser never needs S3 access.

## 5. Public share link
Owner creates a `LINK` share: long random token stored in MySQL with an expiry. Opening `/api/shared/links/{token}` (no login)
checks that the token exists, is not revoked or expired, and that the file is not in Trash, then streams verified bytes
from storage (`s3` or `local`) through `IntegrityVerificationService.openVerifyingDownloadStream(...)` with `Referrer-Policy: no-referrer`,
`X-Content-Type-Options: nosniff`, and `X-Frame-Options: DENY`. Revoking flips the flag in MySQL so access ends immediately with zero
direct unverified S3 presigned redirects. See [SECURITY_DETECTION.md](SECURITY_DETECTION.md).

## 6. Versioning model
Each upload of new content gets its **own S3 key** and a `file_versions` row (`version_number`, `s3_key`, `s3_version_id`).
`files.s3_key` points at the current one. Restoring version N *creates a new version* that points at the old content (like `git revert`).
S3 bucket versioning is also enabled as a safety net (accidental overwrite/delete recovery).

## 7. Trash and S3
Delete = `deleted=true` in MySQL only; S3 object untouched. Restore flips it back. Permanent delete removes **every** version's S3 object
and the DB rows (so nothing is orphaned and billed).

## 8. Behaviour-based ransomware detection (Phase 6)
Committed file uploads, trash/permanent deletions, and new file versions (including shared `EDITOR` uploads) publish post-commit `SecurityBehaviorSignal` domain events (`TransactionPhase.AFTER_COMMIT`). `RansomwareDetectionListener` evaluates the actor's 5-minute sliding window in isolated `REQUIRES_NEW` transactions (`security_behavior_events` + `security_alerts`) without affecting ordinary file operations. Background recovery jobs (`recoveryMode=true`), downloads, logins, and restores are excluded.

When a live behaviour evaluation reaches the HIGH risk protective threshold (`app.security.protection.activation-risk-threshold=50`), `RansomwareDetectionService` triggers `ProtectiveModeService` inside the same user-locked transaction to persist an `ACTIVE` `AccountProtectionState` (`account_protection_states`) and `PROTECTION_ACTIVATED` audit entry (`protection_audit_logs`). Service-layer guards in `FileService`, `FileVersionService`, `FolderService`, and `MultipartUploadService` check protection both before storage I/O and inside database transactions (via pessimistic write locks on `active_slot_key`), returning HTTP `423 Locked` (`errorCode: "PROTECTIVE_MODE_ACTIVE"`) for blocked destructive actions while keeping downloads, Trash/version restores, browsing, alert review, and unrelated new uploads operational. See [SECURITY_DETECTION.md](SECURITY_DETECTION.md).

## 9. SHA-256 Verified Disaster Recovery (Phase 8)
Every file upload, version upload, multipart completion, streaming download (`VerifyingDigestInputStream`), manual integrity check, and disaster recovery restore enforces full-file SHA-256 verification via `IntegrityVerificationService` and `RecoveryService`.
- Downloads (`GET /api/files/{id}/download`, `/versions/{versionId}/download`, local `/api/shared/links/{token}`) stream bytes incrementally in bounded memory and record `VERIFIED` only at clean EOF, rejecting known-corrupted files (`409 FILE_INTEGRITY_CORRUPTED`) and persisting deduplicated `IntegrityIncident` rows when tampering or missing storage objects are detected.
- Eligible clean uploads outside Protective Mode with risk score `< 25` automatically register a protected `RecoveryCheckpoint` (`VERIFIED RECOVERY POINT`), retaining referenced storage keys across Trash permanent deletions and restoring corrupted or deleted files only after verify-before-restore SHA-256 re-verification succeeds.
- **Phase 9 Download Integrity & TOCTOU Pinning Architecture:** Every download path (authenticated files, historical versions, shared files, and public `/api/shared/links/{token}` links in both `s3` and `local` modes) verifies bytes via `IntegrityVerificationService.openVerifyingDownloadStream` and commits `ActivityAction.DOWNLOAD` only after verified stream open succeeds:
  - S3 single-PUT objects with confirmed matching AWS `FULL_OBJECT` SHA-256 (and at least one validator: `ETag` or real `VersionId`) stream once via `S3Service.openPinnedObjectStream` pinned with `If-Match(ETag)` + real S3 `VersionId` (when bucket versioning supplies one) and wrapped in `VerifyingDigestInputStream`. Any `412 Precondition Failed` or response identity/checksum mismatch fails closed with `HTTP 409 Conflict` + persistent `IntegrityIncident` before bytes are sent.
  - Multipart (`COMPOSITE`), legacy, or `local` encrypted objects up to `256 MiB` verify via a single GET into an ephemeral private temp file (`OWNER_READ`/`OWNER_WRITE` POSIX permissions where supported, deleted on close or failure) before `HTTP 200 OK`; larger objects run O(1) preflight GET #1 (`S3Service.openObjectWithIdentity`) followed by GET #2 strictly pinned to GET #1's observed `ETag` + real `VersionId` (S3) or `ciphertextSize:mtime:gcmNonce` identity token (`local` AES-256-GCM), failing closed with `409 Conflict` if replaced between preflight and delivery.
  - See [SECURITY_DETECTION.md](SECURITY_DETECTION.md).
