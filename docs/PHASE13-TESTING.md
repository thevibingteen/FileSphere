# Phase 13 — Testing & Verification Guide

## 1. Testing Strategy & Architecture
Automated tests verify FileSphere's security boundaries, authorization isolation, storage encryption/streaming, multipart resume guarantees, ransomware detection rules, automatic protective mode (`HTTP 423`), and SHA-256 verified disaster recovery without touching live AWS buckets or production MySQL data.

The default `mvn test` suite runs **210 automated unit, configuration, integration, security, and restart-persistence tests across 28 test classes**:

| Layer | What Runs | Environment | Classes | Tests |
|---|---|---|---|---|
| **Unit & Configuration Tests** | Pure service/utility/JWT/config rules in isolation with Mockito fakes | JUnit 5 + Mockito | 16 | 122 |
| **Integration, Security & Persistence Tests** | Full Spring Boot application + Spring Security + REST controllers + JPA transactions | `@ActiveProfiles("test")`, in-memory H2 (`jdbc:h2:mem:filesphere_test;MODE=MySQL`), `STORAGE_PROVIDER=local` AES-256-GCM | 12 | 88 |
| **Default Automated Total** | Runs in CI (`.github/workflows/ci.yml`) and offline local builds | Zero AWS keys or MySQL required | **28** | **210** |
| **Opt-In Live AWS Suite** | `LiveAwsS3IntegrationTest` (`@Tag("live-aws")`) | Excluded by default (`pom.xml` `<excludedGroups>live-aws</excludedGroups>`); enabled via `-Plive-aws` | 1 | 1 |

---

## 2. Complete Test Suite Inventory

### 2.1 Unit & Configuration Test Classes (`122` tests across `16` classes)
* `com.filesphere.config.ProfileConfigurationTest` (`6`) — verifies production/local-demo/test profile property contracts and fail-closed defaults
* `com.filesphere.security.JwtUtilTest` (`7`) — HS256 token generation, claim extraction, tampering rejection, and expiry handling
* `com.filesphere.service.DashboardServiceTest` (`1`) — summary counts, storage usage vs quota, and recent activity mapping
* `com.filesphere.service.FileServiceTest` (`15`) — single-request upload, validation, duplicate SHA-256 checks, moves, trash/restore, permanent deletion
* `com.filesphere.service.FileShareServiceTest` (`8`) — user-to-user sharing, link token generation/expiry, permission rules, revocation
* `com.filesphere.service.FileVersionServiceTest` (`3`) — new version uploads, permission enforcement (`EDITOR` vs `VIEWER`), restore semantics
* `com.filesphere.service.IntegrityVerificationServiceTest` (`11`) — full-file SHA-256 streaming verification (`VerifyingDigestInputStream`), `FULL_OBJECT` AWS fast-path, TOCTOU preflight & conditional `If-Match`/`VersionId` pinning, temp-file staging vs dual-GET verification
* `com.filesphere.service.MultipartUploadServiceTest` (`12`) — session initiation, quota reservation, part presigning/chunking, S3 `ListParts` reconciliation, idempotent completion, abort cleanup
* `com.filesphere.service.OrphanedObjectRecoveryServiceTest` (`1`) — orphaned S3/local storage reconciliation excluding protected checkpoints
* `com.filesphere.service.Phase4FMultipartQueueServiceTest` (`2`) — concurrency queue limits, duplicate `clientUploadId` idempotency, reservation release
* `com.filesphere.service.ProtectiveModeServiceTest` (`5`) — automatic protection activation at threshold, alert triage requirement, auditable release, watermark logic
* `com.filesphere.service.RansomwareDetectionServiceTest` (`8`) — `MASS_DELETION`, `RAPID_MODIFICATION`, `UNUSUAL_UPLOAD_BURST`, `COMBINED_SUSPICIOUS_BEHAVIOUR`, sliding window bounds, score clamping (`0–100`), alert deduplication & resolution watermarks
* `com.filesphere.service.RecoveryServiceTest` (`5`) — trusted checkpoint creation (`riskScore < 25`), corruption rejection, checkpoint retention, verified restore
* `com.filesphere.service.S3ServiceTest` (`14`) — AWS SDK S3 operations, pinned `If-Match`/`VersionId` opens, `412 Precondition Failed` handling, local AES-256-GCM encryption (`CVLT1` format compatibility), path sanitization
* `com.filesphere.service.VerifyingDigestInputStreamTest` (`5`) — streaming SHA-256 verification on EOF, truncated stream failure, corrupted byte rejection
* `com.filesphere.util.FileUtilsTest` (`19`) — extension/MIME allowlist checks, dangerous executable rejection, key sanitization, SHA-256 utilities

### 2.2 Integration, Security & Restart-Persistence Test Classes (`88` tests across `12` classes)
* `com.filesphere.FileSphereApplicationTests` (`1`) — Spring Boot context startup under `test` profile
* `com.filesphere.integration.CrossFeatureRegressionIntegrationTest` (`4`) — end-to-end interactions across multipart uploads, sharing, ransomware alerts, protective mode, and recovery restore
* `com.filesphere.integration.FileApiIntegrationTest` (`40`) — IDOR protection (`404` on foreign IDs), upload/download round-trips, duplicate SHA-256 `409`, folder nesting/delete-if-empty, versioning, sharing, search/sort, trash/permanent delete
* `com.filesphere.integration.IntegrityAndRecoveryIntegrationTest` (`7`) — fail-closed `409 FILE_INTEGRITY_CORRUPTED` on tampered downloads/restores, public `/api/shared/links/{token}` verified streaming + `Referrer-Policy: no-referrer`, recovery checkpoints surviving permanent delete, `IntegrityIncident` deduplication
* `com.filesphere.integration.PersistentProtectionRestartIntegrationTest` (`1`) — `ACTIVE` protective mode survival across application restarts
* `com.filesphere.integration.PersistentRecoveryCheckpointRestartIntegrationTest` (`1`) — trusted recovery checkpoint & permanent-delete retention survival across restarts
* `com.filesphere.integration.PersistentRecoveryRestartIntegrationTest` (`1`) — multipart upload state recovery across restarts
* `com.filesphere.integration.PersistentSecurityAlertRestartIntegrationTest` (`1`) — persistent security alert & resolution watermark survival across restarts
* `com.filesphere.integration.Phase4FBulkUploadAndSharingIntegrationTest` (`3`) — bulk upload queue, server-chunked multipart endpoints, lookup & sharing flows
* `com.filesphere.integration.ProtectiveModeIntegrationTest` (`5`) — `HTTP 423 PROTECTIVE_MODE_ACTIVE` enforcement on Trash/permanent delete/folder delete/version overwrite while reads, restores, and alert triage remain available; `ADMIN` & self release
* `com.filesphere.integration.RansomwareDetectionIntegrationTest` (`8`) — post-commit domain event telemetry, false-positive exclusions, shared `EDITOR` attribution, alert lifecycle (`OPEN` → `ACKNOWLEDGED` → `RESOLVED`)
* `com.filesphere.integration.SecurityIntegrationTest` (`16`) — `401` on missing/tampered/expired JWTs, password hashing/redaction, uniform login failure messages, CSP/security header checks, `410` expired/revoked links, safe error JSON without stack traces, dark-UI rebrand verification

*(Shared helper base class: `com.filesphere.integration.AbstractIntegrationTest`.)*

---

## 3. Running Tests

From the repository root (the folder containing `pom.xml`):

```powershell
# Run the complete default automated suite (210 tests, H2 + local AES storage)
mvn test

# Offline Maven run (after dependencies are cached in local ~/.m2)
mvn -B -o test

# Run a single test class
mvn -Dtest=IntegrityAndRecoveryIntegrationTest test

# Run a single test method
mvn -Dtest=FileApiIntegrationTest#upload_duplicateContent_returns409_thisFileAlreadyExists test
```

**Expected summary output:**
```text
[INFO] Tests run: 210, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

### Opt-In Live AWS S3 Verification (`-Plive-aws`)
`LiveAwsS3IntegrationTest` (`@Tag("live-aws")`) tests real S3 connectivity/operations against a live bucket and is intentionally excluded from default `mvn test` and GitHub Actions CI (`pom.xml`: `<surefire.excludedGroups>live-aws</surefire.excludedGroups>`). To run it manually against an existing test bucket:

```powershell
$env:STORAGE_PROVIDER="s3"
$env:AWS_REGION="ap-south-1"
$env:AWS_S3_BUCKET_NAME="<your-filesphere-s3-bucket>"
mvn -Plive-aws test
```

---

## 4. Manual API Verification with `curl` (Running MySQL + S3 Server)

Start FileSphere (for example via `.\scripts\run-filesphere-mysql.ps1` on port `18089`, or Docker on `8080`), then run:

```bash
# 1. Health check
curl -s http://localhost:8080/api/health

# 2. Register and store JWT
curl -s -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"name":"Test User","email":"test@example.com","password":"Password123"}'
export TOKEN="<paste-jwt-token>"

# 3. Upload, list, download, verify duplicate detection (409), check missing auth (401)
curl -s -X POST http://localhost:8080/api/files/upload -H "Authorization: Bearer $TOKEN" -F "file=@sample.txt"
curl -s http://localhost:8080/api/files -H "Authorization: Bearer $TOKEN"
curl -i http://localhost:8080/api/files/1/download -H "Authorization: Bearer $TOKEN"
curl -i -X POST http://localhost:8080/api/files/upload -H "Authorization: Bearer $TOKEN" -F "file=@sample.txt"
curl -i http://localhost:8080/api/files
```

Verify in AWS S3 console that opening the raw S3 Object URL directly returns **`AccessDenied`**, confirming Block Public Access and private bucket policies are enforced.
