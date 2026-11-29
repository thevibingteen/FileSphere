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

## 2. Deployment view
```mermaid
flowchart LR
  Br[Browser] -->|HTTPS 443| Cd[Caddy proxy]
  Cd -->|127.0.0.1:8080| App[FileSphere in Docker on EC2]
  App -->|3306, SG-restricted| RDS[(RDS MySQL, private)]
  App -->|IAM role temp credentials| S3[(S3 private bucket)]
  Br -.->|presigned URL, 10 min| S3
```

## 3. Request flow: upload
1. Browser sends `POST /api/files/upload` (multipart) with `Authorization: Bearer <JWT>`.
2. `JwtAuthenticationFilter` verifies the token → knows the user id (never taken from the request body).
3. `FileService` checks: folder belongs to user, extension allowed, size ≤ limit, not empty.
4. SHA-256 of the bytes is computed; if the user already has an active file with the same hash → `409 This file already exists.`
5. Filename sanitised; key = `users/{userId}/folders/{folderId|root}/{uuid}-{safeName}`.
6. `S3Service` uploads (single PUT, or multipart above threshold) with SSE-S3 encryption; S3 returns a version id.
7. Metadata row in `files`, first row in `file_versions`, row in `activity_logs`.

## 4. Request flow: download by another user
`GET /api/files/{id}/download` → `getAccessibleFile`: owner **or** an active (not revoked, not expired) `USER` share → else `404`.
Bytes are streamed from S3 through the server, so the browser never needs S3 access.

## 5. Public share link
Owner creates a `LINK` share: long random token stored in MySQL with an expiry. Opening `/api/shared/links/{token}` (no login)
checks token exists, not revoked, not expired, file not in trash → creates a **10-minute presigned URL** → `302` redirect.
Revoking = flag in MySQL → link dies immediately; a leaked raw S3 URL dies in minutes.

## 6. Versioning model
Each upload of new content gets its **own S3 key** and a `file_versions` row (`version_number`, `s3_key`, `s3_version_id`).
`files.s3_key` points at the current one. Restoring version N *creates a new version* that points at the old content (like `git revert`).
S3 bucket versioning is also enabled as a safety net (accidental overwrite/delete recovery).

## 7. Trash and S3
Delete = `deleted=true` in MySQL only; S3 object untouched. Restore flips it back. Permanent delete removes **every** version's S3 object
and the DB rows (so nothing is orphaned and billed).
