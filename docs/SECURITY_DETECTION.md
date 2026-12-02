# Behaviour-Based Ransomware Detection & Automatic Protective Mode (Phases 6 & 7)

FileSphere implements a **transparent, deterministic, rule-based behavioural ransomware detection engine (Phase 6)** paired with persistent, service-layer enforced **Automatic Protective Mode (Phase 7)**, backed by persistent MySQL 8 / H2 tracking, authenticated REST APIs, and a responsive Security Monitoring UI integrated across the Workspace and dedicated Security Center (`security.html`).

> **Scope & Design Guarantee:**
> FileSphere uses explainable deterministic behaviour rules (not black-box machine learning) to calculate risk scores (`0–100`), persist deduplicated security alerts, and automatically engage account-level protective mode when high-risk activity reaches `activationRiskThreshold` (default `50`), pausing destructive/overwrite actions while keeping recovery paths (downloads, Trash restores, historical version restores) available.

---

## 1. Architecture & Event Flow

FileSphere reuses existing service-layer ownership checks, `ActivityLog` audit history, and Spring transaction boundaries without interrupting user file operations:

```mermaid
flowchart LR
  C[Authenticated Controller<br/>principal.getId from JWT] --> FS[FileService / FileVersionService /<br/>MultipartUploadService]
  FS -->|DB commit| TX[(MySQL metadata +<br/>activity_logs)]
  FS -->|publishFileAction| PUB[SecurityBehaviorEventPublisher<br/>verifies server SecurityContext]
  PUB -->|TransactionPhase.AFTER_COMMIT| LST[RansomwareDetectionListener<br/>try/catch isolated]
  LST -->|REQUIRES_NEW Tx1| EVT[(security_behavior_events<br/>unique event_key)]
  LST -->|REQUIRES_NEW Tx2 + User Lock| ENG[RansomwareDetectionService<br/>Clock-driven 5m window]
  ENG --> ALT[(security_alerts<br/>deduplicated per burst)]
  UI[Dashboard / Security UI] -->|Bearer JWT| API[/api/security/*]
  API --> ENG
```

### Why Dedicated Transactional Telemetry Alongside `activity_logs`?
- `activity_logs` continues serving the user timeline (`UPLOAD`, `DELETE`, `PERMANENT_DELETE`, `DOWNLOAD`, `VERSION_RESTORE`, etc.), including background recovery completions required for consistency.
- Security detection requires additional deterministic guarantees:
  1. **Post-commit only**: `RansomwareDetectionListener` listens on `TransactionPhase.AFTER_COMMIT`. Failed validations, duplicate rejections, quota errors, or rolled-back transactions **never** emit telemetry.
  2. **Failure isolation**: All listener calls execute in `try/catch` and `PROPAGATION_REQUIRES_NEW`, so a detector error can **never** roll back or fail a legitimate upload or deletion.
  3. **Actor attribution**: Actor identity comes strictly from verified `CustomUserDetails` (`SecurityContextHolder` / JWT). Shared-file `EDITOR` version uploads are attributed to the acting editor, never the passive file owner.
  4. **Background exclusion**: `FinalizationRecoveryScheduler` and `OrphanedObjectRecoveryService` run with `recoveryMode = true` and are excluded from ransomware telemetry.
  5. **Idempotency & clock injection**: Every event carries a deterministic `event_key` (`UNIQUE`) and `occurred_at` stamped from an injectable `java.time.Clock`.

---

## 2. Tracked vs. Ignored Activity

| Category | Triggered By | Counted Metric |
|---|---|---|
| `FILE_UPLOAD_COMPLETED` | Successful single-request upload (`POST /api/files/upload`) or completed multipart new file upload (`/complete` or interactive `/finalize`, `recoveryMode=false`) | 1 event per completed file (`sizeBytes` recorded; never per multipart chunk) |
| `FILE_DELETED_OR_TRASHED` | Successful Trash (`DELETE /api/files/{id}`) or permanent delete (`DELETE /api/files/{id}/permanent`) | Distinct `resource_id` per rolling window |
| `FILE_VERSION_CREATED_OR_MODIFIED` | Successful new file version upload (`POST /api/files/{id}/versions`) or multipart version completion (`recoveryMode=false`) attributed to acting user (owner or shared `EDITOR`) | Distinct `resource_id` per rolling window |

**Explicitly Ignored (Zero False-Positive Noise):**
- File downloads (`GET /api/files/{id}/download`) and public share link opens (`/api/shared/links/{token}`)
- Authentication (`LOGIN`, `REGISTER`, `LOGOUT`, password changes)
- File/folder listings, metadata checks, moves, and folder management
- Trash restores (`POST /api/files/{id}/restore`) and manual clean version restores (`POST /api/files/{id}/versions/{versionId}/restore`)
- Scheduled/startup multipart finalization recovery and orphaned object reconciliation

---

## 3. Detection Rules & Default Thresholds

All thresholds use a default **5-minute (`300s`) rolling window** and are configurable via `app.security.ransomware.*` properties (`RANSOMWARE_*` env vars):

| Rule Category | Default Condition (within 300s) | Default Score | Key Nuances |
|---|---|---|---|
| `MASS_DELETION` | `>= 8` distinct trashed/deleted file resources | `+55` | Distinct `resource_id` prevents trashing + permanently deleting the same file from counting twice |
| `RAPID_MODIFICATION` | `>= 10` distinct files receiving new uploaded versions | `+45` | Iterating multiple versions on a single file counts as 1 file, not 10 |
| `UNUSUAL_UPLOAD_BURST` | (`>= 20` uploads **AND** `>= 512 MiB` total) **OR** (`>= 35` uploads) | `+25` | Single 3 GB upload = 1 event (ignored); small batch < 20 ignored; 20 tiny files < 512 MiB ignored. Treated as a supporting `MEDIUM` signal |
| `COMBINED_SUSPICIOUS_BEHAVIOUR` | `>= 2` independent primary rules triggered in same window | `+20` | Bonus reflects compound ransomware patterns (e.g. modify + mass delete or upload burst + modify) |

---

## 4. Risk Scoring & Severity Mapping

$$
\text{rawScore} = \sum_{\text{triggered rules}} \text{ruleScore} + (\text{primaryCount} \ge 2 ? \text{combinedBonus} : 0)
$$
$$
\text{riskScore} = \min(100, \max(0, \text{rawScore}))
$$

**Severity Bands (Configurable):**
- `LOW`: `0 – 24` (below default alert threshold `25` — no alert persisted)
- `MEDIUM`: `25 – 49`
- `HIGH`: `50 – 74`
- `CRITICAL`: `75 – 100`

**Score Examples:**
- `UNUSUAL_UPLOAD_BURST` alone = **25** (`MEDIUM`)
- `RAPID_MODIFICATION` alone = **45** (`MEDIUM`)
- `MASS_DELETION` alone = **55** (`HIGH`)
- `RAPID_MODIFICATION` (45) + `UNUSUAL_UPLOAD_BURST` (25) + `COMBINED` (20) = **90** (`CRITICAL`)
- `MASS_DELETION` (55) + `RAPID_MODIFICATION` (45) + `COMBINED` (20) = raw 120 → **100** (`CRITICAL`, clamped)

---

## 5. Alert Deduplication & Lifecycle

Alert states: **`OPEN` → `ACKNOWLEDGED` → `RESOLVED`**.

1. **Per-User Locking & Unique DB Constraints**: Alert evaluation acquires a pessimistic lock on the user row (`findByIdForUpdate`) inside a `REQUIRES_NEW` transaction and stamps an `active_deduplication_key` (`UNIQUE`, nullable, set to `ACTIVE:USER:<userId>` while active).
2. **Burst Consolidation**: Subsequent suspicious events within `deduplicationWindowSeconds` (`300s`) update the active alert's counts, categories, score, severity, `lastDetectedAt`, `explanation`, and increment `occurrenceCount` rather than creating duplicate rows.
3. **Escalation Re-opening**: If an `ACKNOWLEDGED` alert increases in severity tier (e.g., `MEDIUM` → `CRITICAL`), status transitions back to `OPEN`.
4. **Resolution Watermark**: Resolving an alert clears `active_deduplication_key` (`null`) and records `resolved_event_watermark` (the user's max event ID at resolution time). Future single operations do not immediately re-trigger off pre-resolution history; only a brand-new threshold breach opens a new alert.

---

## 6. Configuration Properties (`app.security.ransomware.*`)

| Property | Env Override | Default |
|---|---|---|
| `app.security.ransomware.enabled` | `RANSOMWARE_DETECTION_ENABLED` | `true` |
| `app.security.ransomware.monitoring-window-seconds` | `RANSOMWARE_MONITORING_WINDOW_SECONDS` | `300` |
| `app.security.ransomware.deduplication-window-seconds` | `RANSOMWARE_DEDUPLICATION_WINDOW_SECONDS` | `300` |
| `app.security.ransomware.mass-deletion-threshold` | `RANSOMWARE_MASS_DELETION_THRESHOLD` | `8` |
| `app.security.ransomware.rapid-modification-threshold` | `RANSOMWARE_RAPID_MODIFICATION_THRESHOLD` | `10` |
| `app.security.ransomware.upload-count-threshold` | `RANSOMWARE_UPLOAD_COUNT_THRESHOLD` | `20` |
| `app.security.ransomware.upload-aggregate-size-bytes` | `RANSOMWARE_UPLOAD_AGGREGATE_SIZE_BYTES` | `536870912` (512 MiB) |
| `app.security.ransomware.upload-high-volume-count-threshold` | `RANSOMWARE_UPLOAD_HIGH_VOLUME_COUNT_THRESHOLD` | `35` |
| `app.security.ransomware.mass-deletion-score` | `RANSOMWARE_MASS_DELETION_SCORE` | `55` |
| `app.security.ransomware.rapid-modification-score` | `RANSOMWARE_RAPID_MODIFICATION_SCORE` | `45` |
| `app.security.ransomware.upload-burst-score` | `RANSOMWARE_UPLOAD_BURST_SCORE` | `25` |
| `app.security.ransomware.combined-bonus-score` | `RANSOMWARE_COMBINED_BONUS_SCORE` | `20` |
| `app.security.ransomware.alert-threshold` | `RANSOMWARE_ALERT_THRESHOLD` | `25` |
| `app.security.ransomware.medium-severity-threshold` | `RANSOMWARE_MEDIUM_SEVERITY_THRESHOLD` | `25` |
| `app.security.ransomware.high-severity-threshold` | `RANSOMWARE_HIGH_SEVERITY_THRESHOLD` | `50` |
| `app.security.ransomware.critical-severity-threshold` | `RANSOMWARE_CRITICAL_SEVERITY_THRESHOLD` | `75` |

---

## 7. False-Positive Controls & Known Limitations

- **Known Limitations**:
  - **Rule-Based Prototype (No ML)**: Thresholds are deterministic and static per configuration; legitimate bulk spring-cleaning (e.g., deleting 10 old drafts within 5 minutes) or uploading 35+ tiny assets in a single automated batch will generate a persistent alert for user review (`Acknowledge` or `Resolve`).
  - **Per-User Scope Only**: Detection rules analyze behaviour per authenticated actor account over the configured sliding window. Cross-account coordinated activity is outside current scope, whereas automatic protective lockdown and per-user recovery release are implemented in [Section 9 (Automatic Protective Mode)](#9-automatic-protective-mode-phase-7).
  - **Telemetry Retention**: `security_behavior_events` stores small fixed-width telemetry rows (`actor_user_id`, `resource_id`, `category`, `size_bytes`, `occurred_at`). Long-running production deployments may periodically archive old rows well past `monitoringWindowSeconds`.

---

## 8. Safe Manual Demonstration Procedure (Using Dummy Test Files)

Never test with real malware or destructive tools. Use harmless dummy `.txt` files:

1. **Launch FileSphere locally**:
   ```powershell
   .\scripts\run-filesphere-mysql.ps1
   ```
   Open `http://localhost:18089`, sign in (or register a test account), and view **Dashboard** (`LOW`, Risk Score `0/100`, `0` alerts).
2. **Verify False-Positive Safety**:
   - Upload 3–5 small dummy `.txt` files (`sample-1.txt` ... `sample-5.txt`), download one twice, and delete only 1–2 files.
   - Verify Dashboard / **Security** (`security.html`) stays **`LOW` (0/100)** with **0 active alerts**.
3. **Safely Trigger Mass-Deletion Alert (`HIGH` — 55/100)**:
   - Upload 8 dummy `.txt` files with distinct contents (e.g., `demo-1.txt` ... `demo-8.txt`).
   - Delete (move to Trash) 7 of them in **My Files** → check **Dashboard**: `7 del` in 5-min window, Risk remains `LOW (0/100)`, `0` alerts.
   - Delete the **8th** dummy file → return to **Dashboard** or open **Security** in the sidebar:
     - Risk level updates to **`HIGH` (`55/100`)**, **Active Alerts: `1`**, category **`Mass Deletion`**, Suspicious ops `8`, clear human-readable explanation.
4. **Verify Deduplication & Alert Triage**:
   - Click **Details** to inspect full breakdown (`deletedFilesCount`, monitoring window, deduplication ID).
   - Click **Acknowledge** (`OPEN` → `ACKNOWLEDGED`), then **Resolve** (`ACKNOWLEDGED` → `RESOLVED`), and verify you can restore your dummy files cleanly from **Trash**!

---

## 9. Automatic Protective Mode (Phase 7)

FileSphere enforces persistent **Automatic Protective Mode** at the backend service and database transaction layers (`ProtectiveModeService`), protecting accounts without requiring destructive lockouts of unrelated recovery paths or other users.

### 9.1 Activation & State Lifecycle
- States: `INACTIVE` (no active protection episode) → **`ACTIVE`** (auto-activated at risk score `>= 50` by default) → **`RELEASED`** (explicit auditable release).
- **Per-Account Isolation**: State is tracked per `user_id` using a nullable unique database slot (`active_slot_key = "USER_<id>"` while `ACTIVE`, `null` when `RELEASED`). Unrelated users remain unaffected, and prior `RELEASED` episodes stay preserved for auditability.
- **No Passive Startup Activation**: Historical `OPEN` alerts present before restart or stored without active behavioural triggers do **not** trigger protection passively on startup. Conversely, persisted `ACTIVE` episodes survive restarts and remain enforced immediately.

### 9.2 Restricted vs. Permitted Operations (HTTP `423 Locked`)
When protective mode is `ACTIVE`, blocked operations return **HTTP `423 Locked`** with JSON `{"status":423,"errorCode":"PROTECTIVE_MODE_ACTIVE","restrictedOperation":"...","triggeringAlertId":...,"riskScoreAtActivation":...}` and record a `PROTECTION_OPERATION_BLOCKED` audit entry:

| Operation | Default Policy | Notes |
|---|---|---|
| Move file to Trash (`DELETE /api/files/{id}`) | **Blocked (`423`)** | Guarded pre-tx + pessimistic in-tx lock |
| Permanent file delete (`DELETE /api/files/{id}/permanent`) | **Blocked (`423`)** | S3/local objects remain untouched |
| Delete folder (`DELETE /api/folders/{id}`) | **Blocked (`423`)** | Guarded before emptiness check / soft-delete |
| Upload new file version (`POST /api/files/{id}/versions`) | **Blocked (`423`)** | Guarded before S3 upload & DB version bump |
| Multipart new-version init & pre-initiated finalize/complete | **Blocked (`423`)** | Prevents overwriting files via pre-started sessions |
| New unrelated file upload (`POST /api/files/upload`, `/multipart/init`) | **Allowed** | Configurable via `restrict-new-file-upload` (default `false`) |
| Downloads (`GET /api/files/{id}/download`), listing, shared read | **Allowed** | Read and recovery access stay intact |
| Restore from Trash (`POST /api/files/{id}/restore`) | **Allowed** | Users can immediately recover deleted files |
| Restore historical clean version (`POST /api/files/{id}/versions/{vid}/restore`) | **Allowed** | Users can roll back damaged versions |
| Security Center alert inspection / acknowledge / resolve | **Allowed** | Required to review and release protection |

### 9.3 Concurrent Request & Pre-Initiated Multipart Protection
All guarded service paths perform a pre-transaction check **before** storage I/O and a pessimistic database write lock (`findFirstByActiveSlotKeyForUpdate`) **inside** the mutating transaction (`FileService`, `FileVersionService`, `FolderService`, `MultipartUploadService`). If a multipart version upload was started before protection activated, `beginFinalizationTx` and Phase C DB persistence (`persistApplicationRecordsInTx`) abort cleanly with `423 PROTECTIVE_MODE_ACTIVE` without modifying the target file or advancing `currentVersion`.

### 9.4 Protective Mode Configuration (`app.security.protection.*`)

| Property | Env Override | Default |
|---|---|---|
| `app.security.protection.enabled` | `PROTECTION_ENABLED` | `true` |
| `app.security.protection.activation-risk-threshold` | `PROTECTION_ACTIVATION_RISK_THRESHOLD` | `50` |
| `app.security.protection.restrict-trash` | `PROTECTION_RESTRICT_TRASH` | `true` |
| `app.security.protection.restrict-permanent-delete` | `PROTECTION_RESTRICT_PERMANENT_DELETE` | `true` |
| `app.security.protection.restrict-folder-delete` | `PROTECTION_RESTRICT_FOLDER_DELETE` | `true` |
| `app.security.protection.restrict-bulk-folder-delete` | `PROTECTION_RESTRICT_BULK_FOLDER_DELETE` | `true` |
| `app.security.protection.restrict-new-version` | `PROTECTION_RESTRICT_NEW_VERSION` | `true` |
| `app.security.protection.restrict-new-file-upload` | `PROTECTION_RESTRICT_NEW_FILE_UPLOAD` | `false` |
| `app.security.protection.require-alert-review-before-release` | `PROTECTION_REQUIRE_ALERT_REVIEW` | `true` |
| `app.security.protection.allow-self-release` | `PROTECTION_ALLOW_SELF_RELEASE` | `true` |
| `app.security.protection.allow-admin-release` | `PROTECTION_ALLOW_ADMIN_RELEASE` | `true` |
| `app.security.protection.audit-enabled` | `PROTECTION_AUDIT_ENABLED` | `true` |
| `app.security.protection.notifications-enabled` | `PROTECTION_NOTIFICATIONS_ENABLED` | `true` |

### 9.5 Auditable Manual Release & Reactivation
1. Releasing requires `POST /api/security/protection/release` with `confirmed: true` and a non-blank `reason` (`10–500` characters).
2. By default (`require-alert-review-before-release=true`), the triggering `SecurityAlert` must first be `ACKNOWLEDGED` or `RESOLVED`.
3. Owners can release their own account (`allow-self-release=true`), and `Role.ADMIN` can release any account (`allow-admin-release=true`); non-admin cross-account requests return `403`.
4. Upon release, `ProtectiveModeService` records `releasedEventWatermark` (the max `SecurityBehaviorEvent.id` at release time). Deleting 1 benign file after release will **not** falsely reactivate protection; only new post-release suspicious behaviour reaching `activationRiskThreshold` again activates a fresh protection episode.

---

## 10. Safe Phase 7 Protective Mode Demonstration Walkthrough

Using only harmless dummy `.txt` files:
1. Start FileSphere (`.\scripts\run-filesphere-mysql.ps1`) and sign in at `http://localhost:18089`.
2. Open **My Files**, create an empty dummy folder `demo-lock-check`, upload 10 small harmless `.txt` files (`p1.txt` ... `p10.txt`), and verify Security Center shows **Protection: INACTIVE**.
3. Move `p1.txt` ... `p7.txt` to Trash (7 deletions): **Protection remains `INACTIVE`**.
4. Move **`p8.txt`** to Trash (8th deletion): score reaches `55/100` (`HIGH`) and **Automatic Protective Mode banner (`ACTIVE`)** immediately appears across **Dashboard**, **Security Center**, **My Files**, **Trash**, and **Shared with me**.
5. Attempt to **Move `p9.txt` to Trash**, **Upload new version** on `p9.txt`, **Delete Folder** `demo-lock-check`, or open **Trash** and click **Delete Forever**: controls appear disabled/blocked and API calls return **`423 PROTECTIVE_MODE_ACTIVE`** while leaving all files intact.
6. Verify safe recovery operations still succeed: **Download `p9.txt`**, restore `p1.txt` from **Trash**, and upload a brand-new unrelated file `recovery-note.txt`.
7. Open **Security Center** (`security.html`), inspect **Blocked Attempts** and the **Protective Mode Audit Trail**, **Acknowledge** (or **Resolve**) the triggering alert, click **Release Protective Mode**, check the confirmation box, enter a verification reason (>= 10 chars), and confirm release.
8. Confirm status changes to **`RELEASED`**, `PROTECTION_RELEASED` is logged in the audit trail, and normal Trash / folder deletion / new-version uploads work again.

---

## 11. SHA-256 Verified Disaster Recovery (Phase 8)

FileSphere pairs behaviour-based detection and Automatic Protective Mode with cryptographic **SHA-256 verification and disaster recovery (`IntegrityVerificationService`, `RecoveryService`, `RecoveryCenter`)** backed by persistent database checkpoints (`recovery_checkpoints`), deduplicated corruption incidents (`integrity_incidents`), and recovery audit trails (`recovery_audit_logs`).

### 11.1 End-to-End Integrity Verification Architecture
1. **O(1)-Memory Streaming Verification (`VerifyingDigestInputStream`)**:
   - File downloads (`GET /api/files/{id}/download`), historical version downloads (`GET /api/files/{id}/versions/{versionId}/download`), and local public share links (`GET /api/shared/links/{token}`) stream bytes directly through a bounded-memory SHA-256 digest wrapper without calling `readAllBytes()`.
   - `VERIFIED` is recorded **only** upon clean completion at EOF matching both byte count and lowercase 64-character SHA-256 hex digest. Early stream aborts or network interruptions never record false `VERIFIED` or false `CORRUPTED` states (`INCOMPLETE_STREAM` / `STORAGE_READ_FAILURE`).
2. **S3 Metadata Separation**:
   - Single-PUT AWS S3 uploads set native `.checksumAlgorithm(ChecksumAlgorithm.SHA256)` and `HeadObject` sets `ChecksumMode.ENABLED`.
   - FileSphere **never** trusts S3 `ETag` values or multipart `COMPOSITE` checksums as full-file SHA-256 digests during verification; all verification checks compare full-file streamed SHA-256 against stored baselines.
3. **Fail-Closed Corruption Handling**:
   - Mismatches, size discrepancies, missing storage objects, and AES-256-GCM authentication tag failures (`AEADBadTagException`) mark matching file/version/checkpoint records `CORRUPTED` inside `REQUIRES_NEW` transactions, create/update deduplicated `OPEN` records in `integrity_incidents`, and block all subsequent downloads, share link opens, and restores (`HTTP 409 FILE_INTEGRITY_CORRUPTED`).
   - Corrupting a newer version leaves untouched earlier version checkpoints `VERIFIED` and restorable.

### 11.2 Trusted Checkpoint Creation & Retention Policy
- Newly committed uploads, versions, and verified multipart uploads automatically receive a **`VERIFIED RECOVERY POINT`** checkpoint **only when**:
  1. Full SHA-256 verification succeeded on commit,
  2. Automatic Protective Mode is **NOT** `ACTIVE`, and
  3. Account risk score is strictly below `app.recovery.trusted-checkpoint-max-risk-score` (default `25`).
- Uploads occurring during untrusted activity skip automatic checkpoint creation and record `CHECKPOINT_SKIPPED_UNTRUSTED_STATE` in `recovery_audit_logs`.
- Note on terminology: `VERIFIED RECOVERY POINT` attests that storage bytes match the recorded SHA-256 digest from upload/baseline time (not a static antivirus scan).
- When `app.recovery.retain-checkpoints-on-permanent-delete=true`, permanently deleting a trashed file removes the workspace `File`/`FileVersion` rows (freeing workspace quota) while retaining storage keys referenced by active recovery checkpoints (`sourceFileDeleted = true`) so accidental or malicious Trash purges remain recoverable. Explicit checkpoint purging (`DELETE /api/recovery/checkpoints/{id}`) is blocked during `ACTIVE` Protective Mode (`423 LOCKED`).

### 11.3 Verify-Before-Restore & Legacy Objects
- Both `POST /api/recovery/checkpoints/{checkpointId}/restore` and `POST /api/files/{id}/versions/{versionId}/restore` stream and re-verify stored bytes against expected SHA-256 **before** modifying active file records. If verification fails, restore aborts (`409 FILE_INTEGRITY_CORRUPTED`), records an incident, and leaves active files intact.
- Successful checkpoint recovery either adds a new `FileVersion` onto the existing file (preserving historical corrupted versions for forensic audit) or recreates a new `File` + `FileVersion` when the original was permanently deleted (falling back to My Drive root if the original folder no longer exists and disambiguating colliding filenames). Recovery operations succeed even when Automatic Protective Mode is `ACTIVE` without releasing protection or emitting ransomware alerts.
- Legacy `UNVERIFIED` items missing a valid 64-character SHA-256 baseline return `LEGACY_CHECKSUM_UNAVAILABLE` (`baselineRequired = true`) during verification and require explicit owner confirmation via `POST /api/recovery/files/{fileId}/baseline` (`reason` required); `CORRUPTED` items are permanently refused for baseline acceptance.
- Unmatched/orphaned storage keys (e.g., pre-existing files in S3) are never automatically imported, modified, or deleted by Recovery Center.

### 11.4 Configuration Properties (`app.recovery.*`)

| Property | Env Override | Default | Purpose |
|---|---|---|---|
| `app.recovery.enabled` | `RECOVERY_ENABLED` | `true` | Master toggle for SHA-256 integrity verification and disaster recovery |
| `app.recovery.trusted-checkpoint-max-risk-score` | `RECOVERY_TRUSTED_CHECKPOINT_MAX_RISK_SCORE` | `25` | Exclusive max risk score permitted for automatic `VERIFIED RECOVERY POINT` creation |
| `app.recovery.retain-checkpoints-on-permanent-delete` | `RECOVERY_RETAIN_CHECKPOINTS_ON_PERMANENT_DELETE` | `true` | Preserves backing objects referenced by active checkpoints during Trash permanent delete |
| `app.recovery.default-retention-days` | `RECOVERY_DEFAULT_RETENTION_DAYS` | `90` | Default retention period for automatically created recovery checkpoints |
| `app.recovery.verify-on-upload-commit` | `RECOVERY_VERIFY_ON_UPLOAD_COMMIT` | `true` | Stamps verified upload/version commits as `VERIFIED` with `lastVerifiedAt` |
| `app.recovery.enforce-fail-closed-on-corrupted` | `RECOVERY_ENFORCE_FAIL_CLOSED_ON_CORRUPTED` | `true` | Refuses downloads, share links, and restores when target integrity status is `CORRUPTED` |
| `app.recovery.verify-before-download-serve` | `RECOVERY_VERIFY_BEFORE_DOWNLOAD_SERVE` | `true` | Verifies objects lacking confirmed AWS `FULL_OBJECT` SHA-256 before serving HTTP 200 bytes |
| `app.recovery.download-staging-max-bytes` | `RECOVERY_DOWNLOAD_STAGING_MAX_BYTES` | `268435456` | Max bytes (256 MiB) for O(1) verified temp-file staging; larger objects use O(1) preflight streaming |

### 11.6 Phase 9 Download Integrity Architecture & S3 Trade-offs

All six download paths (`GET /api/files/{id}/download`, `GET /api/files/{id}/versions/{versionId}/download`, authenticated shared-file downloads, public share links `GET /api/shared/links/{token}`, and local encrypted reads) stream through `IntegrityVerificationService.openVerifyingDownloadStream(...)`, with `ActivityAction.DOWNLOAD` persisted only after verified stream opening succeeds and HTTP responses hardened with `Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`, and `X-Frame-Options: DENY`:
- **No Unverified S3 Redirects:** `ShareController.openShareLink` streams verified bytes in **both** `local` and `s3` modes rather than issuing `302 Found` redirects to raw S3 presigned URLs.
- **Native AWS `FULL_OBJECT` Fast-Path (Object-Identity Pinned):** When `s3Mode` is active and `HeadObject(ChecksumMode.ENABLED)` confirms `checksumType == "FULL_OBJECT"` whose Base64 `SHA256` matches the trusted stored baseline, `expectedSize`, and includes at least one validator (`ETag` or real AWS `VersionId`), FileSphere opens GET via `S3Service.openPinnedObjectStream(...)` with `If-Match(ETag)` + real `VersionId` (`ChecksumMode.ENABLED`) and verifies response headers + streams via `VerifyingDigestInputStream` (`1x HeadObject + 1x Pinned GetObject`, 0 extra S3 transfer, 0 temp disk). If `S3` returns `412 Precondition Failed` or mismatched identity/checksum headers, delivery fails closed (`409 FILE_INTEGRITY_CORRUPTED`) and records an `IntegrityIncident`.
- **Verified Temp-File Staging (`<= 256 MiB`) & Pinned Preflight Streaming (`> 256 MiB`):** When native `FULL_OBJECT` SHA-256 is absent (multipart `COMPOSITE`, `ETag`-only, missing validator, or `local` encrypted storage):
  - Objects up to `app.recovery.download-staging-max-bytes` stream once (`1x GetObject`) in O(1) memory into an ephemeral temp file (`Files.createTempFile`, restrictive POSIX owner permissions where supported), verify size + SHA-256 before `HTTP 200 OK` headers are sent (`409 FILE_INTEGRITY_CORRUPTED` on mismatch), and guarantee temp-file deletion on close or error.
  - Larger objects skip disk staging (`0` temp disk) and run O(1) preflight GET #1 (`S3Service.openObjectWithIdentity(...)`) to verify SHA-256 + capture identity (`ETag`/real `VersionId` in S3; `ciphertextSize:mtime:gcmNonce` in `local`), followed by GET #2 via `S3Service.openPinnedObjectStream(...)` pinned to GET #1's exact identity (`409 FILE_INTEGRITY_CORRUPTED` before bytes if replaced or `412 Precondition Failed`).

### 11.7 Feature Area Traceability Matrix

| Feature Area | Backend Services & Entities | Frontend Screen | Primary API Endpoints | Automated Tests | Live Status & Limitations |
|---|---|---|---|---|---|
| 1. Encrypted Cloud File Management & Versioning | `FileService`, `FileVersionService`, `FolderService`, `S3Service`; `File`, `FileVersion`, `Folder`, `User` | `files.html`, `dashboard.html`, `trash.html` | `/api/files/**`, `/api/folders/**`, `/api/files/{id}/versions/**` | `FileApiIntegrationTest` (40), `FileServiceTest` (15), `FileVersionServiceTest` (3), `S3ServiceTest` (14), `SecurityIntegrationTest` (16) | Implemented & Automated-Test Verified; MySQL + S3 live-demonstrated |
| 2. Resumable Large-File Multipart Uploads & Queue | `MultipartUploadService`, `FinalizationRecoveryScheduler`, `MultipartCleanupScheduler`, `OrphanedObjectRecoveryService`; `MultipartUploadSession`, `MultipartUploadPart` | `upload-manager.js`, `files.html`, global upload dock | `/api/files/multipart/**`, `/api/files/{id}/versions/multipart/**` | `MultipartUploadServiceTest` (12), `Phase4FMultipartQueueServiceTest` (2), `PersistentRecoveryRestartIntegrationTest` (1) | Implemented & Automated-Test Verified; 3.12 GB S3 upload live-demonstrated |
| 3. Granular Collaboration & Public Share Links | `FileShareService`, `ShareController`; `FileShare`, `SharePermission`, `ShareType` | `shared.html`, `files.js` | `/api/files/{id}/share`, `/api/shared`, `/api/shares/{id}`, `/api/shared/links/{token}` | `FileShareServiceTest` (8), `Phase4FBulkUploadAndSharingIntegrationTest` (3), `IntegrityAndRecoveryIntegrationTest` (7) | Implemented & Automated-Test Verified; Phase 9 closed S3 `302` share-link bypass & added `Referrer-Policy: no-referrer` |
| 4. Behaviour-Based Ransomware Detection | `RansomwareDetectionService`, `SecurityBehaviorEventPublisher`, `RansomwareDetectionListener`; `SecurityBehaviorEvent`, `SecurityAlert` | `security.html`, `security-monitor.js` | `/api/security/status`, `/api/security/alerts/**` | `RansomwareDetectionServiceTest` (8), `RansomwareDetectionIntegrationTest` (8), `PersistentSecurityAlertRestartIntegrationTest` (1) | Implemented & Automated-Test Verified; live-demonstrated |
| 5. Automatic Account-Level Protective Mode | `ProtectiveModeService`, `ProtectionController`; `AccountProtectionState`, `ProtectionAuditLog` | `security.html`, `files.html`, `trash.html`, `shared.html`, `nav.js` | `/api/security/protection/status`, `/history`, `/release` (`HTTP 423`) | `ProtectiveModeServiceTest` (5), `ProtectiveModeIntegrationTest` (5), `PersistentProtectionRestartIntegrationTest` (1) | Implemented & Automated-Test Verified; live-demonstrated |
| 6. SHA-256 Verified Disaster Recovery & Incidents | `IntegrityVerificationService`, `VerifyingDigestInputStream`, `RecoveryService`, `RecoveryController`; `RecoveryCheckpoint`, `IntegrityIncident`, `RecoveryAuditLog` | `recovery.html`, `recovery-center.js`, `files.js` | `/api/recovery/**`, `/api/files/{id}/download`, `/versions/{vid}/download`, `/api/shared/links/{token}` | `VerifyingDigestInputStreamTest` (5), `IntegrityVerificationServiceTest` (11), `RecoveryServiceTest` (5), `IntegrityAndRecoveryIntegrationTest` (7), `PersistentRecoveryCheckpointRestartIntegrationTest` (1) | Implemented & Automated-Test Verified (TOCTOU object-identity pinning added); live corruption/race refusal verified via automated tests |

### 11.5 Safe Phase 8 Recovery Center Demonstration Walkthrough
Using harmless dummy `.txt` files only:
1. Launch FileSphere and sign in -> open **My Files** and create folder `recovery-lab`.
2. Upload `clean-policy-v1.txt` into `recovery-lab` -> notice inline **`VERIFIED`** badge on the file row.
3. Open **Recovery Center** (`recovery.html` in the sidebar) -> confirm `clean-policy-v1.txt` v1 appears as **`ACTIVE` + `VERIFIED` + `VERIFIED RECOVERY POINT`** with its 64-char SHA-256 digest and risk score `0/100`.
4. Return to **My Files** -> upload new version (`v2`) onto `clean-policy-v1.txt`, then open **Actions -> Version history** -> test per-version **Verify** (`v1` & `v2`), **Download** (`v1`), and verify both appear as separate checkpoints in **Recovery Center**.
5. Move `clean-policy-v1.txt` to **Trash**, delete `recovery-lab` folder, open **Trash** -> click **Delete Forever**.
6. Open **Recovery Center** -> see `clean-policy-v1.txt` checkpoints still present with **`Source Deleted`** badge.
7. Click **Verify SHA-256 Now** -> confirm real-time streaming digest passes (`verified: true`).
8. Click **Restore Verified Version** -> confirm modal -> note root fallback notice since `recovery-lab` was deleted -> recovered file reappears cleanly in **My Files**!
9. Upload a dummy file during an active high-risk/Protective Mode burst (e.g., 8 dummy Trash deletions) -> verify in **Recovery Center -> Recovery History** that `CHECKPOINT_SKIPPED_UNTRUSTED_STATE` was recorded instead of creating a trusted checkpoint, while **Restore Verified Version** on pre-incident checkpoints still works without releasing Protective Mode or firing alerts.
