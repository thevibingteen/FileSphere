# FileSphere REST API

Base URL: `http://localhost:8080` · All bodies are JSON unless stated · Authenticated calls need the header
`Authorization: Bearer <token>` (the token comes from register/login). The user is identified **from the token only**; the server ignores any user id in a request.

## Error format (every error)
```json
{ "timestamp": "2026-10-06T10:30:00", "status": 404, "message": "File not found", "path": "/api/files/99" }
```
| Status | Meaning in FileSphere |
|---|---|
| 400 | validation failed, bad file type/size/MIME, folder not empty, empty file |
| 401 | missing/invalid/expired token, wrong login, wrong current password |
| 403 | logged in but not allowed (e.g. VIEWER trying to upload a new version) |
| 404 | not found **or not yours** (deliberately identical) |
| 409 | email already registered; "This file already exists." |
| 410 | share link invalid, revoked, expired, session expired, or file gone |
| 413 | request larger than upload limit or user storage quota (including active multipart reservations) |
| 502 | S3 or encrypted local storage failure |
| 500 | unexpected error (details only in server log) |

## Public endpoints
| Method & URL | Purpose |
|---|---|
| `GET /api/health` | liveness check → `{"status":"UP",...}` |
| `POST /api/auth/register` | body `{name,email,password(min 8)}` → **201** `{token,tokenType,userId,name,email,role}` |
| `POST /api/auth/login` | body `{email,password}` → **200** same shape; wrong credentials → 401 "Invalid email or password" |
| `GET /api/shared/links/{token}` | open a public share link → **200** SHA-256 verified attachment stream in both `s3` and `local` modes (`X-FileSphere-Integrity-Status`, `nosniff`; never bypasses verification with unverified `302` redirect); corrupted → `409`; invalid/expired/revoked → `410` |

```bash
curl -X POST localhost:8080/api/auth/login -H "Content-Type: application/json" \
     -d '{"email":"test@example.com","password":"Password123"}'
```

## Authentication / profile (auth required)
| Method & URL | Authorization | Request → Response |
|---|---|---|
| `POST /api/auth/logout` | any user | → 200 message; records activity. Real logout = client deletes token |
| `GET /api/auth/me` | any user | → `{id,name,email,role}` |
| `GET /api/users/me` | any user | → `{id,name,email,role,storageQuotaBytes,createdAt}` |
| `GET /api/users/lookup?email=` | any user | verifies whether target FileSphere user exists before sharing → `{exists,selfShare,name?,email?,message?}` |
| `PUT /api/users/me` | self | `{name}` → updated user |
| `PUT /api/users/me/password` | self | `{currentPassword,newPassword(min 8)}` → 200; wrong current → 401 |

## Files (auth required)
| Method & URL | Authorization | Request → Response |
|---|---|---|
| `GET /api/files/upload-config` | any user | → `{storageProvider,uploadMode,maxProxyUploadBytes,maxMultipartFileSizeBytes,partSizeBytes,allowedExtensions,storageQuotaBytes,storageUsedBytes,reservedBytes,remainingQuotaBytes,maxConcurrentSmallUploads,maxConcurrentLargeUploads,multipartPartConcurrency}` |
| `POST /api/files/upload` | any user; folder must be yours | multipart: `file`, optional `folderId` → **201** FileResponse; errors 400 / 409 duplicate / 413 quota / 502 |
| `GET /api/files` | own files only | query (all optional): `folderId`, `search`, `type` (`documents`\|`images`\|`videos`\|`archives`), `sortBy`=name\|date\|size, `sortDir`=asc\|desc → list. With `search`, whole drive is searched |
| `GET /api/files/trash` | own | → list of trashed files |
| `GET /api/files/{id}` | owner **or** active USER-share | → FileResponse; else 404 |
| `GET /api/files/{id}/download` | owner or active USER-share | → streamed file bytes (`Content-Disposition: attachment`, `nosniff`) |
| `PUT /api/files/{id}/move` | owner | `{"folderId": 5}` (`null` = root) → FileResponse |
| `DELETE /api/files/{id}` | owner | → moves to Trash (storage untouched) |
| `POST /api/files/{id}/restore` | owner | file must be in Trash → FileResponse |
| `DELETE /api/files/{id}/permanent` | owner | file must be in Trash first (else 400) → deletes all stored versions, active multipart references, shares + DB rows |

FileResponse: `{id, originalName, contentType, size, checksum, currentVersion, deleted, deletedAt, createdAt, updatedAt}`

Default allowed extensions: `pdf, doc, docx, txt, jpg, jpeg, png, zip, mkv, mp4, mov, avi, webm`.

## Large-file multipart uploads (auth required)
Supports files up to `app.upload.multipart-max-file-size-bytes` (default **5 GB** = `5368709120` bytes) without buffering file bytes in JVM memory.

| Method & URL | Authorization | Request → Response |
|---|---|---|
| `POST /api/files/multipart/init` | any user; folder must be yours | `{filename,contentType,size,folderId?,expectedChecksum?,fileLastModified?,clientUploadId?}` → **201** `{sessionId,uploadId,objectKey,uploadMode,partSizeBytes,totalParts,expiresAt}` (idempotent for matching active `clientUploadId`; reserves `size` against quota) |
| `POST /api/files/{fileId}/versions/multipart/init` | owner, or EDITOR share | `{filename,contentType,size,expectedChecksum?,fileLastModified?,clientUploadId?}` → **201** MultipartInitResponse (reserves against file owner's quota) |
| `POST /api/files/multipart/{sessionId}/parts` | session owner | `{partNumbers:[1,2,...]}` → `{sessionId,expiresInSeconds,urls:[{partNumber,url}]}` (`S3_PRESIGNED`: direct browser-to-S3 PUT URLs; `SERVER_CHUNKED`: backend chunk URLs) |
| `PUT /api/files/multipart/{sessionId}/parts/{partNumber}` | session owner (`SERVER_CHUNKED` / `local` mode) | raw binary chunk stream → `{partNumber,eTag,sizeBytes}` |
| `GET /api/files/multipart/active` | session owner | → list of active/paused/finalizing upload sessions reconciled against S3 `ListParts` |
| `GET /api/files/multipart/{sessionId}` | session owner | → session status (`finalizationPhase`, `finalizationStartedAt`, `finalizationAttempts`, `lastError`), `completedParts`, `missingPartNumbers`, `completedFileId` |
| `POST /api/files/multipart/{sessionId}/resume` | session owner | reconciles completed parts from S3 `ListParts`, refreshes `48h` inactivity window, resumes same `uploadId` |
| `POST /api/files/multipart/{sessionId}/pause` | session owner | marks session `PAUSED` without aborting S3 upload or releasing quota |
| `POST /api/files/multipart/{sessionId}/parts/{partNumber}/confirm` | session owner | `{eTag,sizeBytes?}` → persists completed part ETag and updates `lastActivityAt` heartbeat |
| `POST /api/files/multipart/{sessionId}/finalize` | session owner | `{parts?:[{partNumber,eTag}],expectedChecksum?}` → **202** (`COMPLETING`) / **200** (`COMPLETED`) durable asynchronous server finalization |
| `POST /api/files/multipart/{sessionId}/complete` | session owner | `{parts?:[{partNumber,eTag}],expectedChecksum?}` → **201** idempotent `FileResponse` (reconciles S3 parts or existing completed S3 object, streams SHA-256, persists `File`/`FileVersion`/`ActivityLog`, releases reservation once) |
| `DELETE /api/files/multipart/{sessionId}` | session owner | → 200 message (aborts S3/local multipart upload and releases quota reservation immediately) |

```bash
curl -X POST localhost:8080/api/files/upload -H "Authorization: Bearer $TOKEN" -F "file=@resume.pdf" -F "folderId=3"
curl "localhost:8080/api/files?type=videos&sortBy=size&sortDir=desc" -H "Authorization: Bearer $TOKEN"
```

## Versions (auth required)
| Method & URL | Authorization | Request → Response |
|---|---|---|
| `POST /api/files/{id}/versions` | owner, or EDITOR share (VIEWER → 403) | multipart `file` → **201** FileResponse (new `currentVersion`); identical content → 409 |
| `GET /api/files/{id}/versions` | owner | → `[{id,versionNumber,contentType,size,checksum,checksumAlgorithm,integrityStatus,lastVerifiedAt,integrityMessage,createdAt}]` newest first |
| `GET /api/files/{id}/versions/{versionId}/download` | owner or active USER-share | → streamed version bytes through SHA-256 verifier; `409 FILE_INTEGRITY_CORRUPTED` if corrupted |
| `POST /api/files/{id}/versions/{versionId}/restore` | owner | streams & verifies target version bytes before creating a new `FileVersion` (`409` if corrupted) → FileResponse |

## Folders (auth required, own folders only)
| Method & URL | Request → Response |
|---|---|
| `GET /api/folders?parentId=` | direct children (omit = root) → `[{id,name,parentFolderId,createdAt}]` |
| `GET /api/folders/all` | every folder you own (used by the Move dialog) |
| `GET /api/folders/{id}` | one folder |
| `POST /api/folders` | `{name, parentFolderId?}` → **201** |
| `PUT /api/folders/{id}` | `{name}` → renamed folder |
| `DELETE /api/folders/{id}` | only if empty, else 400 |

## Sharing (auth required)
| Method & URL | Authorization | Request → Response |
|---|---|---|
| `POST /api/files/{id}/share` | owner | USER: `{"shareType":"USER","targetEmail":"b@x.com","permission":"VIEWER\|EDITOR"}` · LINK: `{"shareType":"LINK","expiryMinutes":60}` (VIEWER-only; default 7 days, max 30 days) → **201** ShareResponse (LINK includes `shareToken`) |
| `GET /api/files/{id}/shares` | owner | active shares of this file |
| `GET /api/shared` | self | files others shared **with me** (`{id,fileId,fileName,contentType,fileSize,currentVersion,sharedByName,sharedByEmail,shareType,permission,status,expiresAt,createdAt}`) |
| `DELETE /api/shares/{id}` | whoever created it | revokes immediately |

Link to give someone: `http://host/api/shared/links/{shareToken}`

## Dashboard & activity (auth required, own data only)
| Method & URL | Response |
|---|---|
| `GET /api/dashboard` | `{totalFiles,totalFolders,storageUsedBytes,storageQuotaBytes,sharedCount,trashCount,recentFiles[],recentActivity[]}` |
| `GET /api/activity?page=0&size=20` | `[{id,action,description,createdAt}]` newest first; size capped at 100 |

## Behaviour-Based Ransomware Security Monitoring (auth required, own data only)
All `/api/security/**` endpoints derive identity exclusively from the verified JWT principal; cross-user alert inspection or updates return `404`. See [SECURITY_DETECTION.md](SECURITY_DETECTION.md) for rule thresholds and risk scoring details.

| Method & URL | Request / Query | Response |
|---|---|---|
| `GET /api/security/status` | — | `{enabled,riskScore,windowRiskScore,riskLevel,monitoringWindowSeconds,alertThreshold,activeAlertsCount,openAlertsCount,acknowledgedAlertsCount,resolvedAlertsCount,activeCategories[],windowMetrics,summary,evaluatedAt,protection}` |
| `GET /api/security/alerts` | optional `page=0`, `size=20` (1–100), `status=OPEN\|ACKNOWLEDGED\|RESOLVED` | paginated `{content[],page,size,totalElements,totalPages,hasNext,hasPrevious}` |
| `GET /api/security/alerts/{id}` | — | single `SecurityAlertResponse` (`id,detectedAt,lastDetectedAt,monitoringWindowSeconds,windowStartAt,windowEndAt,detectionCategories[],primaryCategory,riskScore,severity,suspiciousOperationCount,deletedFilesCount,modifiedFilesCount,uploadedFilesCount,uploadedTotalBytes,explanation,occurrenceCount,status,deduplicationKey,acknowledgedAt,resolvedAt,updatedAt`) |
| `POST /api/security/alerts/{id}/acknowledge` | — | transitions `OPEN` → `ACKNOWLEDGED` (`400` if already `RESOLVED`) |
| `POST /api/security/alerts/{id}/resolve` | — | transitions `OPEN`/`ACKNOWLEDGED` → `RESOLVED` and sets resolution watermark |

## Automatic Protective Mode (Phase 7, auth required)
Non-admin accounts can inspect, view history for, and (when `allow-self-release=true`) release **only their own** account; cross-account requests return `403`. `Role.ADMIN` accounts may inspect history/status and release any account (`targetAccountId`).

| Method & URL | Request / Query | Response / Error Contract |
|---|---|---|
| `GET /api/security/protection/status` | optional `accountId` (admin-only cross-account) | `ProtectionStatusResponse` (`accountId,status [INACTIVE\|ACTIVE\|RELEASED],active,activationRiskThreshold,triggeringAlertId,triggeringAlertStatus,riskScoreAtActivation,triggerSummary,activatedAt,blockedOperationsCount,releasedAt,releasedByEmail,releaseReason,restrictedOperations[],permittedOperations[],alertReviewedForRelease,canRelease,releaseBlockedReason`) |
| `GET /api/security/protection/history` | optional `accountId`, `page=0`, `size=20` (1–100) | paginated `ProtectionAuditPageResponse` (`PROTECTION_ACTIVATED`, `PROTECTION_OPERATION_BLOCKED`, `PROTECTION_RELEASED`) |
| `POST /api/security/protection/release` | `{targetAccountId?, confirmed: true, reason: "<10-500 chars>"}` | updated `ProtectionStatusResponse` (`400` if unconfirmed, reason `< 10` chars, not active, or triggering alert still `OPEN`; `403` if unauthorized) |

**Blocked Destructive Response (`423 Locked`):**
When an account's protective mode is `ACTIVE`, blocked calls (`DELETE /api/files/{id}`, `DELETE /api/files/{id}/permanent`, `DELETE /api/folders/{id}`, `POST /api/files/{id}/versions`, `POST /api/files/{id}/versions/multipart/init`, and pre-initiated version multipart completions) return:
```json
{
  "timestamp": "2026-11-30T14:00:00",
  "status": 423,
  "message": "Automatic Protective Mode is active on your account...",
  "path": "/api/files/42",
  "errorCode": "PROTECTIVE_MODE_ACTIVE",
  "restrictedOperation": "MOVE_TO_TRASH",
  "triggeringAlertId": 7,
  "riskScoreAtActivation": 55
}
```
Cross-user shared version overwrites omit `triggeringAlertId` and `riskScoreAtActivation` to avoid leaking owner alert metadata.

## SHA-256 Integrity Verification & Disaster Recovery (Phase 8, auth required, own data only)
All `/api/recovery/**` endpoints verify ownership strictly via JWT `principal.getId()`; cross-user access returns `404`.
| Method & URL | Request / Query | Response / Error Contract |
|---|---|---|
| `GET /api/recovery/summary` | — | `RecoverySummaryResponse` (`verifiedCheckpoints,unverifiedCheckpoints,corruptedCheckpoints,restoredCheckpoints,recoverableDeletedCheckpoints,openIntegrityIncidents,resolvedIntegrityIncidents,...`) |
| `GET /api/recovery/checkpoints` | optional `page=0`, `size=20`, `integrityStatus`, `recoveryStatus` | paginated `RecoveryCheckpointPageResponse` (each item includes `expectedChecksum`, `trustLabel`, `creationRiskScore`, `sourceFileDeleted`, `provenance`) |
| `GET /api/recovery/checkpoints/{checkpointId}` | — | single `RecoveryCheckpointResponse` |
| `POST /api/recovery/checkpoints/{checkpointId}/verify` | — | streams backing bytes & computes SHA-256 now → `IntegrityVerificationReportResponse` |
| `POST /api/recovery/checkpoints/{checkpointId}/restore` | optional `{targetFilename?, targetFolderId?, reason?}` | verify-before-restore → `RestoreCheckpointResponse` (`409 FILE_INTEGRITY_CORRUPTED` if tampered/corrupted; succeeds during `ACTIVE` Protective Mode without releasing protection or creating alerts) |
| `DELETE /api/recovery/checkpoints/{checkpointId}` | — | purges checkpoint + deletes storage object only when unreferenced elsewhere (`423 PROTECTIVE_MODE_ACTIVE` when protection active) |
| `POST /api/recovery/files/{fileId}/verify` | — | streams current file bytes vs stored SHA-256 → `IntegrityVerificationReportResponse` (`baselineRequired=true` for legacy `UNVERIFIED` files without SHA-256 baseline) |
| `POST /api/recovery/files/{fileId}/versions/{versionId}/verify` | — | streams historical version bytes vs stored SHA-256 → `IntegrityVerificationReportResponse` |
| `POST /api/recovery/files/{fileId}/baseline` | `{reason}` (non-blank) | explicitly accepts computed SHA-256 baseline on `UNVERIFIED` legacy files (`409` if already `CORRUPTED`) |
| `GET /api/recovery/incidents` | optional `page=0`, `size=20`, `status=OPEN\|RESOLVED` | paginated deduplicated `IntegrityIncidentPageResponse` (`occurrenceCount`, `failureReason`, `expectedChecksum`, `actualChecksum`) |
| `POST /api/recovery/incidents/{incidentId}/resolve` | optional `{notes}` | resolves `OPEN` incident cleanly |
| `GET /api/recovery/history` | optional `page=0`, `size=20` | paginated `RecoveryAuditPageResponse` |

**Fail-Closed Integrity Errors (`409 Conflict` / `422 Unprocessable Entity`):**
Corrupted downloads (`GET /api/files/{id}/download`, `/versions/{vid}/download`, `/api/shared/links/{token}`), mid-verification storage object replacements (`HTTP 412 Precondition Failed` / `StoragePreconditionFailedException` / identity mismatch between verification and delivery), tampered restores, or baseline acceptance on corrupted items return `errorCode: "FILE_INTEGRITY_CORRUPTED"` (`409`, `MISSING_STORAGE_OBJECT` `409`, or `LEGACY_BASELINE_UNAVAILABLE` `422`) **before** download headers are sent and without logging a false `DOWNLOAD` activity entry. Public share links (`/api/shared/links/{token}`) stream verified bytes through the backend SHA-256 pipeline in both `local` and `s3` modes instead of issuing unverified S3 `302` presigned redirects, and responses include `Referrer-Policy: no-referrer`, `X-Content-Type-Options: nosniff`, and `X-Frame-Options: DENY`.

## Not implemented yet
User management admin endpoints (beyond `ADMIN` cross-account protective mode inspection/release), file rename endpoint, ML-based anomaly models.
