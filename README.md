# ☁️ FileSphere

A secure cloud file storage and management system (a small "Google Drive"), built from scratch with
**Java + Spring Boot, MySQL and Amazon S3**. Files live in a **private** S3 bucket; metadata, users,
sharing and history live in MySQL.

> Built phase by phase as a learning + portfolio project. Every security decision is explained in `docs/`.

![CI](https://github.com/YOUR_USER/filesphere/actions/workflows/ci.yml/badge.svg)

<!-- Add screenshots after you run the app. See docs/screenshots/README.md -->
| Dashboard | My Files |
|---|---|
| ![dashboard](docs/screenshots/dashboard.png) | ![files](docs/screenshots/files.png) |

## Features
| Area | What it does |
|---|---|
| **Accounts** | Register, login, logout, profile edit, change password; roles `USER` / `ADMIN` |
| **Files** | Upload (type + size validated), list, download, metadata, move between folders |
| **Folders** | Create, rename, nest, delete (only when empty) |
| **Search** | By name, type; sort by name / date / size |
| **Trash** | Soft delete → restore → permanent delete (only then is S3 touched) |
| **Versioning** | Upload new version, version history, restore an older version (history only grows) |
| **Duplicates** | SHA-256 content hash; "This file already exists." even if the name differs |
| **Sharing** | Share with a user as `VIEWER`/`EDITOR`; time-limited, revocable public links backed by S3 presigned URLs |
| **Insight** | Dashboard (files, folders, storage used vs quota, shared, trash, recent files/activity) and an audit-style activity log |
| **Large files** | S3 multipart upload above a configurable threshold |

## Security highlights
* Passwords hashed with **BCrypt**; **JWT** (HS256) authentication, stateless sessions.
* **Server-side authorization on every request**: users only reach their own files or files explicitly shared with them.
  A wrong/foreign id returns `404` (not `403`) so ids can't be probed. Proven by automated tests.
* **S3 bucket is private**: public access blocked, SSE-S3 encryption, versioning, TLS-only policy.
* **No secrets in code**: everything via environment variables; AWS access uses an **IAM role** in production.
* **Least-privilege IAM**: only `PutObject`, `GetObject`, `DeleteObject`, `AbortMultipartUpload` on this one bucket.
* Filenames sanitised before use as S3 keys; uploads validated by extension, size and non-empty; consistent JSON errors with no stack traces.

## Architecture
```
Browser (HTML/CSS/JS) ──► Spring Boot REST API ──► Service layer ──► Repository ──► MySQL (metadata)
                                   │
                                   └──► AWS SDK ──► Amazon S3 (private bucket: file bytes, versions)
```
Full diagrams: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) · Schema: [`docs/DATABASE.md`](docs/DATABASE.md) ·
API: [`docs/API.md`](docs/API.md) · Report & viva Q&A: [`docs/PROJECT_REPORT.md`](docs/PROJECT_REPORT.md)

## Tech stack
Java 17 · Spring Boot 3.3 (Web, Data JPA, Security, Validation) · MySQL 8 · AWS SDK v2 for Java (S3 + presigner) ·
jjwt · JUnit 5, Mockito, MockMvc, H2 (tests) · Docker · GitHub Actions · plain HTML/CSS/JS frontend.

## Quick start (local)
**Requirements:** Java 17+, Maven 3.6+, MySQL 8, an AWS account.

1. **Create the AWS pieces** (private bucket, versioning, encryption, IAM) → [`docs/AWS_SETUP.md`](docs/AWS_SETUP.md)
2. **Set environment variables** (never commit them). Windows PowerShell example:
   ```powershell
   $env:DB_PASSWORD="your-mysql-password"
   $env:JWT_SECRET="at-least-32-random-characters-long......"   # openssl rand -base64 48
   $env:AWS_S3_BUCKET_NAME="your-bucket-name"
   $env:AWS_REGION="ap-south-1"
   # AWS credentials: run `aws configure` once (stored in ~/.aws), or set AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY
   ```
   macOS/Linux: use `export NAME="value"`.
3. **Run:** `mvn spring-boot:run` → open <http://localhost:8080>
4. **Test:** `mvn test` (no MySQL/AWS needed — uses in-memory H2 and mocked S3)

### Or with Docker
```
cp .env.example .env      # fill in your own values
docker compose up --build
```

## Configuration
| Variable | Required | Default | Meaning |
|---|---|---|---|
| `DB_URL` | no | local MySQL | JDBC URL |
| `DB_USERNAME` / `DB_PASSWORD` | password yes | `root` / – | database login |
| `JWT_SECRET` | **yes** | – | signing key, ≥ 32 chars |
| `JWT_EXPIRATION_MS` | no | 24 h | token lifetime |
| `AWS_S3_BUCKET_NAME` | **yes** | – | your private bucket |
| `AWS_REGION` | no | `ap-south-1` | bucket region |
| `MAX_FILE_SIZE_MB` | no | 25 | upload limit |
| `ALLOWED_FILE_TYPES` | no | `pdf,doc,docx,txt,jpg,jpeg,png,zip` | allowed extensions |
| `MULTIPART_THRESHOLD_MB` | no | 5 | use S3 multipart above this size |
| `SPRING_PROFILES_ACTIVE` | prod only | – | set to `prod` when deployed |

## Project structure
```
src/main/java/com/filesphere/
├── config/ (S3Config)  controller/  dto/  entity/  exception/  repository/
├── security/ (JWT filter, SecurityConfig)  service/ (business rules + S3Service)  util/ (FileUtils)
src/main/resources/ application*.properties, static/ (HTML, css, js)
src/test/ unit + integration + security tests
deploy/aws/ IAM + S3 policy JSON     docs/ guides, API, schema, report
```

## Deployment
EC2 + Docker + RDS + S3 with an IAM role and HTTPS → [`docs/PHASE14-DEPLOYMENT.md`](docs/PHASE14-DEPLOYMENT.md)

## Known limitations & future improvements
* **Admin dashboard** is not built yet (the `ADMIN` role exists; admin endpoints/page are future work).
* No file *rename* endpoint yet; version/share dialogs use simple browser prompts — a richer UI would be nicer.
* Uploads pass through the server and are buffered in memory (≤ 25 MB default). Future: browser-direct presigned multipart upload.
* JWT in `localStorage`, client-side logout → future: short-lived tokens + refresh/blocklist, httpOnly cookies.
* No login rate limiting / email verification / password reset.
* Hibernate creates tables; production should use Flyway migrations.
* Possible extras: virus scanning, thumbnails/preview, per-user quota enforcement, CloudFront, S3 event notifications.

## Documentation index
| File | Content |
|---|---|
| `docs/PHASE13-TESTING.md` | how tests work, how to run, curl checks |
| `docs/PHASE14-DEPLOYMENT.md` | production deployment, AWS hardening |
| `docs/AWS_SETUP.md` | S3 + IAM setup summary |
| `docs/API.md` | every endpoint |
| `docs/DATABASE.md` | tables, keys, indexes, ER diagram |
| `docs/ARCHITECTURE.md` | diagrams and request flows |
| `docs/PROJECT_REPORT.md` | abstract → conclusion, viva Q&A, resume text |

## License
Educational project. Add a license (e.g. MIT) before making the repository public if you want others to reuse it.
