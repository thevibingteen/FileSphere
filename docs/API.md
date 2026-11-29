# CloudVault REST API

Base URL: `http://localhost:8080` · All bodies are JSON unless stated · Authenticated calls need the header
`Authorization: Bearer <token>` (the token comes from register/login). The user is identified **from the token only**; the server ignores any user id in a request.

## Error format (every error)
```json
{ "timestamp": "2026-10-06T10:30:00", "status": 404, "message": "File not found", "path": "/api/files/99" }
```
| Status | Meaning in CloudVault |
|---|---|
| 400 | validation failed, bad file type/size, folder not empty, empty file |
| 401 | missing/invalid/expired token, wrong login, wrong current password |
| 403 | logged in but not allowed (e.g. VIEWER trying to upload a new version) |
| 404 | not found **or not yours** (deliberately identical) |
| 409 | email already registered; "This file already exists." |
| 410 | share link invalid, revoked, expired, or file gone |
| 413 | request larger than server upload limit |
| 502 | S3 storage failure |
| 500 | unexpected error (details only in server log) |

## Public endpoints
| Method & URL | Purpose |
|---|---|
| `GET /api/health` | liveness check → `{"status":"UP",...}` |
| `POST /api/auth/register` | body `{name,email,password(min 8)}` → **201** `{token,tokenType,userId,name,email,role}` |
| `POST /api/auth/login` | body `{email,password}` → **200** same shape; wrong credentials → 401 "Invalid email or password" |
| `GET /api/shared/links/{token}` | open a public share link → **302** redirect to a 10-minute presigned S3 URL; invalid/expired/revoked → 410 |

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
| `PUT /api/users/me` | self | `{name}` → updated user |
| `PUT /api/users/me/password` | self | `{currentPassword,newPassword(min 8)}` → 200; wrong current → 401 |

## Files (auth required)
| Method & URL | Authorization | Request → Response |
|---|---|---|
| `POST /api/files/upload` | any user; folder must be yours | multipart: `file`, optional `folderId` → **201** FileResponse; errors 400 / 409 duplicate / 502 |
| `GET /api/files` | own files only | query (all optional): `folderId`, `search`, `type`, `sortBy`=name\|date\|size, `sortDir`=asc\|desc → list. With `search`, whole drive is searched |
| `GET /api/files/trash` | own | → list of trashed files |
| `GET /api/files/{id}` | owner **or** active USER-share | → FileResponse; else 404 |
| `GET /api/files/{id}/download` | owner or active USER-share | → file bytes (`Content-Disposition: attachment`, `nosniff`) |
| `PUT /api/files/{id}/move` | owner | `{"folderId": 5}` (`null` = root) → FileResponse |
| `DELETE /api/files/{id}` | owner | → moves to Trash (S3 untouched) |
| `POST /api/files/{id}/restore` | owner | file must be in Trash → FileResponse |
| `DELETE /api/files/{id}/permanent` | owner | file must be in Trash first (else 400) → deletes all S3 versions + DB rows |

FileResponse: `{id, originalName, contentType, size, checksum, currentVersion, deleted, deletedAt, createdAt, updatedAt}`

```bash
curl -X POST localhost:8080/api/files/upload -H "Authorization: Bearer $TOKEN" -F "file=@resume.pdf" -F "folderId=3"
curl "localhost:8080/api/files?search=report&sortBy=size&sortDir=desc" -H "Authorization: Bearer $TOKEN"
```

## Versions (auth required)
| Method & URL | Authorization | Request → Response |
|---|---|---|
| `POST /api/files/{id}/versions` | owner, or EDITOR share (VIEWER → 403) | multipart `file` → **201** FileResponse (new `currentVersion`); identical content → 409 |
| `GET /api/files/{id}/versions` | owner | → `[{id,versionNumber,size,checksum,createdAt}]` newest first |
| `POST /api/files/{id}/versions/{versionId}/restore` | owner | creates a **new** version with the old content → FileResponse |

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
| `POST /api/files/{id}/share` | owner | USER: `{"shareType":"USER","targetEmail":"b@x.com","permission":"VIEWER\|EDITOR"}` · LINK: `{"shareType":"LINK","expiryMinutes":60}` (default 7 days, max 30 days) → **201** ShareResponse (LINK includes `shareToken`) |
| `GET /api/files/{id}/shares` | owner | active shares of this file |
| `GET /api/shared` | self | files others shared **with me** |
| `DELETE /api/shares/{id}` | whoever created it | revokes immediately |

Link to give someone: `http://host/api/shared/links/{shareToken}`

## Dashboard & activity (auth required, own data only)
| Method & URL | Response |
|---|---|
| `GET /api/dashboard` | `{totalFiles,totalFolders,storageUsedBytes,storageQuotaBytes,sharedCount,trashCount,recentFiles[],recentActivity[]}` |
| `GET /api/activity?page=0&size=20` | `[{id,action,description,createdAt}]` newest first; size capped at 100 |

## Not implemented yet
Admin endpoints (the `ADMIN` role exists), file rename endpoint.
