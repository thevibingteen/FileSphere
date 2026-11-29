# ☁️ FileSphere

A secure cloud file storage and management system, built with
**Java + Spring Boot, MySQL and Amazon S3** (plus an AES-256-GCM encrypted local storage mode for offline development and testing).
Files live in a **private** S3 bucket; metadata, users, multipart upload sessions, sharing, and version history live in MySQL.

> Built phase by phase. Every security decision is explained in `docs/`.

![CI](https://github.com/YOUR_USER/filesphere/actions/workflows/ci.yml/badge.svg)

<!-- Add screenshots after you run the app. See docs/screenshots/README.md -->
| Dashboard | My Files |
|---|---|
| ![dashboard](docs/screenshots/dashboard.png) | ![files](docs/screenshots/files.png) |

## Features
| Area | What it does |
|---|---|
| **Accounts** | Register, login, logout, profile edit, change password; roles `USER` / `ADMIN` |
| **Files** | Small & multi-GB chunked/multipart upload (extension, MIME & quota validated), streaming download, metadata, move between folders |
| **Large files & Video** | Browser-direct presigned S3 multipart uploads up to 5 GB (or server-chunked in `local` mode), pause-free progress with speed/ETA/retries/abort, supports video formats (`mkv`, `mp4`, `mov`, `avi`, `webm`) |
| **Folders** | Create, rename, nest, delete (only when empty), deleted-folder protection |
| **Search** | By name, category (`documents`, `images`, `videos`, `archives`); sort by name / date / size |
| **Trash** | Soft delete → restore → permanent delete (cleans all stored versions + shares) |
| **Versioning** | Upload new version (small or multipart), version history, restore older versions (preserving MIME type; history only grows) |
| **Duplicates & Quotas** | SHA-256 content hash duplicate detection + race-safe storage quota enforcement with active multipart byte reservations |
| **Sharing** | Share with a user as `VIEWER`/`EDITOR`; time-limited, revocable public links (302 presigned URL in S3 mode; streamed attachment in local mode) |
| **Insight** | Dashboard (files, folders, storage used vs quota, shared, trash, recent files/activity) and an audit-style activity log |

## Security highlights
* Passwords hashed with **BCrypt**; **JWT** (HS256) authentication, stateless sessions.
* **Server-side authorization on every request**: users only reach their own files/sessions or files explicitly shared with them.
  A wrong/foreign id returns `404` (not `403`) so ids can't be probed.
* **S3 bucket is private**: public access blocked, SSE-S3 AES-256 (or optional SSE-KMS) encryption, versioning, TLS-only policy, CORS policy.
* **Dual storage switch**: set `STORAGE_PROVIDER=s3` for AWS S3 or `STORAGE_PROVIDER=local` for AES-256-GCM encrypted local development/testing.
* **No secrets in code**: everything via environment variables; AWS access uses an **IAM role** (`DefaultCredentialsProvider`) in production.
* **Least-privilege IAM**: only `PutObject`, `GetObject`, `DeleteObject`, `AbortMultipartUpload`, `ListMultipartUploadParts` on this one bucket.
* Filenames sanitised before use as S3 keys; unsafe executable/script/HTML MIME types blocked; consistent JSON errors with no stack traces.

## Architecture
```
Browser (HTML/CSS/JS) ──► Spring Boot REST API ──► Service layer ──► Repository ──► MySQL (metadata & sessions)
       │                           │
       │ (presigned part PUTs)     └──► AWS SDK v2 / Local Crypto ──► Amazon S3 / AES-256-GCM Local Store
       └──────────────────────────────────────────────────────────► Amazon S3 (large-file multi-GB chunks)
```
Full diagrams: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) · Schema: [`docs/DATABASE.md`](docs/DATABASE.md) ·
API: [`docs/API.md`](docs/API.md) · Report & viva Q&A: [`docs/PROJECT_REPORT.md`](docs/PROJECT_REPORT.md)

## Tech stack
Java 17 · Spring Boot 3.3 (Web, Data JPA, Security, Validation) · MySQL 8 · AWS SDK v2 for Java (S3 + S3Presigner) ·
jjwt · JUnit 5, Mockito, MockMvc, H2 (tests) · Docker · GitHub Actions · plain HTML/CSS/JS frontend.

## Quick start (local)
**Requirements:** Java 17+, Maven 3.6+, MySQL 8 (or `test` profile with H2).

1. **AWS setup** (if running with `STORAGE_PROVIDER=s3`) → [`docs/AWS_SETUP.md`](docs/AWS_SETUP.md)
2. **Set environment variables** (never commit them). Windows PowerShell example:
   ```powershell
   $env:STORAGE_PROVIDER="s3"   # or "local" for offline AES-256-GCM storage (requires FILESPHERE_ENCRYPTION_KEY)
   $env:DB_PASSWORD="your-mysql-password"
   $env:JWT_SECRET="at-least-32-random-characters-long......"   # openssl rand -base64 48
   $env:AWS_S3_BUCKET_NAME="your-bucket-name"
   $env:AWS_REGION="ap-south-1"
   # AWS credentials: run `aws configure` once (stored in ~/.aws), or set AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY
   ```
   macOS/Linux: use `export NAME="value"`.
3. **Run:** `mvn spring-boot:run` → open <http://localhost:8080>
4. **Test:** `mvn test` (runs with H2 and `local` storage — no MySQL/AWS needed)

### Or with Docker
```
cp .env.example .env      # fill in your own values
docker compose up --build
```

## Configuration
| Variable | Required | Default | Meaning |
|---|---|---|---|
| `STORAGE_PROVIDER` | no | `local` (`s3` in prod) | `s3` (AWS S3) or `local` (encrypted filesystem) |
| `DB_URL` | no | local MySQL | JDBC URL |
| `DB_USERNAME` / `DB_PASSWORD` | password yes | `root` / – | database login |
| `JWT_SECRET` | **yes** | – | signing key, ≥ 32 chars |
| `JWT_EXPIRATION_MS` | no | 24 h | token lifetime |
| `AWS_S3_BUCKET_NAME` | **when `s3`** | – | your private bucket |
| `AWS_REGION` | no | `ap-south-1` | bucket region |
| `AWS_S3_KMS_KEY_ID` | no | empty | optional SSE-KMS key ID/ARN (uses SSE-S3 `AES256` if omitted) |
| `AWS_S3_MULTIPART_PART_SIZE_MB` | no | 16 | part size in MB for multipart uploads |
| `AWS_S3_PRESIGNED_EXPIRY_MINUTES` | no | 15 | expiry for presigned S3 download & part upload URLs |
| `FILESPHERE_ENCRYPTION_KEY` | **when `local`** | – | Base64-encoded 32-byte AES-256-GCM key |
| `MAX_FILE_SIZE_MB` | no | 25 | single-request proxied upload limit |
| `MULTIPART_MAX_FILE_SIZE_BYTES` | no | `5368709120` (5 GB) | maximum file size for multipart upload sessions |
| `ALLOWED_FILE_TYPES` | no | `pdf,doc,docx,txt,jpg,jpeg,png,zip,mkv,mp4,mov,avi,webm` | allowed extensions |
| `SPRING_PROFILES_ACTIVE` | prod only | – | set to `prod` when deployed |

## Project structure
```
src/main/java/com/filesphere/
├── config/ (S3Config)  controller/  dto/  entity/  exception/  repository/
├── security/ (JWT filter, SecurityConfig)  service/ (business rules + multipart + S3Service)  util/ (FileUtils)
src/main/resources/ application*.properties, static/ (HTML, css, js)
src/test/ unit + integration + security tests
deploy/aws/ IAM + TLS + CORS + lifecycle policy JSON     docs/ guides, API, schema, report
```

## Deployment
EC2 + Docker + RDS + S3 with an IAM role and HTTPS → [`docs/PHASE14-DEPLOYMENT.md`](docs/PHASE14-DEPLOYMENT.md)

## Known limitations & future improvements
* **Admin dashboard**, **ransomware-aware threat detection**, and **verified disaster recovery** are future phases.
* No file *rename* endpoint yet.
* JWT in `localStorage`, client-side logout → future: short-lived tokens + refresh/blocklist, httpOnly cookies.
* No login rate limiting / email verification / password reset.
* Hibernate creates tables; production should use Flyway migrations.

## Documentation index
| File | Content |
|---|---|
| `docs/PHASE13-TESTING.md` | how tests work, how to run, curl checks |
| `docs/PHASE14-DEPLOYMENT.md` | production deployment, AWS hardening, CORS |
| `docs/AWS_SETUP.md` | S3 + CORS + IAM setup summary |
| `docs/API.md` | every endpoint including multipart upload APIs |
| `docs/DATABASE.md` | tables, keys, indexes, ER diagram |
| `docs/ARCHITECTURE.md` | diagrams and request flows |
| `docs/PROJECT_REPORT.md` | abstract → conclusion, viva Q&A, resume text |

## License
Educational project. Add a license (e.g. MIT) before making the repository public if you want others to reuse it.
