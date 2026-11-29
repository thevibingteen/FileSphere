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
| `GET /api/shared/links/{token}` | open a public share link → **302** redirect to a short-lived presigned S3 URL when `STORAGE_PROVIDER=s3`, or streamed attachment in `local` mode; invalid/expired/revoked → 410 |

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
| `GET /api/files/{id}/versions` | owner | → `[{id,versionNumber,contentType,size,checksum,createdAt}]` newest first |
| `POST /api/files/{id}/versions/{versionId}/restore` | owner | creates a **new** version with the old content (and restores `contentType`) → FileResponse |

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

## Not implemented yet
Admin endpoints (the `ADMIN` role exists), file rename endpoint, ransomware-aware threat detection & verified disaster recovery (planned future phases).
