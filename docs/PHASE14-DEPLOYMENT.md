# Phase 14 — Deployment

## 1. Current live deployment (presentation/demo environment)

The current public FileSphere deployment uses **Vercel + Railway + Amazon S3**. This is the architecture to describe during the project presentation.

```mermaid
flowchart TD
  U[User browser] -->|HTTPS| V[Vercel · static frontend]
  V -->|/api/* rewrite| API[Railway · Spring Boot API]
  API --> DB[(Railway MySQL)]
  API -->|AWS SDK v2| S3[(Private Amazon S3 bucket)]
  U -.->|Short-lived presigned part PUTs\nfor large multipart uploads| S3
  GH[GitHub · source and CI] --> V
```

| Component | Current responsibility | Live endpoint / location |
|---|---|---|
| GitHub | Source code, version history, CI workflow | [thevibingteen/FileSphere](https://github.com/thevibingteen/FileSphere) |
| Vercel | Serves HTML, CSS and JavaScript; rewrites API paths | [filesphere-web.vercel.app](https://filesphere-web.vercel.app/) |
| Railway API | Runs Java 17 / Spring Boot backend and REST endpoints | [filesphere-api-production.up.railway.app](https://filesphere-api-production.up.railway.app/) |
| Railway MySQL | Stores users, folders, file metadata, versions and security/audit records | MySQL service in the Railway production project |
| Amazon S3 | Stores uploaded file objects and object versions | Configured S3 bucket in `ap-south-1` |

### Request routing

1. The browser loads the frontend from Vercel over HTTPS.
2. Frontend calls such as `/api/auth/login` go to the same Vercel origin.
3. The committed `src/main/resources/static/vercel.json` rewrite forwards `/api/*` to the Railway API while preserving the path.
4. Railway's Spring Boot application validates JWTs, applies authorization/business rules, and reads/writes metadata in Railway MySQL.
5. The backend accesses Amazon S3 for object operations. Large multipart uploads use short-lived presigned part URLs so the browser can upload parts directly to S3.

### Production configuration and secrets

The Railway API service uses the `prod` Spring profile, `DDL_AUTO=validate`, and `STORAGE_PROVIDER=s3`. Database, JWT and AWS credentials are configured as Railway service variables; they must never be committed to GitHub or placed in frontend JavaScript. The S3 application policy is restricted to the configured bucket and `users/*` object prefix.

Vercel owns the frontend deployment and rewrite configuration. Railway owns the backend process and MySQL service. These deployments and their environment variables are managed independently, so verify both platform deployments after changing code or configuration.

### Production smoke-test checklist

- Open the [live frontend](https://filesphere-web.vercel.app/) and verify registration, login and logout.
- Verify authenticated file listing, folder navigation, download and a small test upload.
- Verify file versioning, Trash/restore and the Security and Recovery pages.
- Verify that unauthenticated requests to protected APIs return `401`.
- Check Railway API logs and MySQL record changes while testing.
- Check the S3 bucket for the corresponding object; do not make the bucket public.

## 2. Source control and CI

GitHub is the source repository, not the place where production user credentials or uploaded file bytes are stored. The `.github/workflows/ci.yml` workflow runs `mvn -B verify` and builds a Docker image as a sanity check. The live CI state is shown by the badge in the repository README.

A push to `main` may trigger the platform deployments according to each platform's connected deployment settings. Check the Vercel deployment and Railway deployment independently; a successful frontend deployment does not prove that the API deployment succeeded, and vice versa.

## 3. Alternative self-managed deployment: AWS EC2 + RDS

The following instructions preserve a second, self-managed hosting option. **This is not the current live demo architecture described in Section 1.** Use it only when intentionally moving the backend to your own EC2/RDS infrastructure.

```
 Browser ──HTTPS──▶ Caddy (reverse proxy)
                         │
                         ▼
                EC2 Docker container
                  │             │
                  ▼             ▼
              RDS MySQL     Private S3
                 (private)   (versioned/encrypted)
```

- An EC2 instance profile can provide temporary IAM role credentials to the AWS SDK instead of static access keys.
- RDS should not be publicly accessible; allow MySQL only from the application server's security group.
- Caddy or an Application Load Balancer can terminate HTTPS.
- Large multipart uploads can still use short-lived presigned S3 part URLs.

### 3.1 Deployment-related project files
| File | Purpose |
|---|---|
| `src/main/resources/application-prod.properties` | production settings (`STORAGE_PROVIDER=s3`, no SQL logging, no stack traces, `ddl-auto=validate`, proxy HTTPS headers) |
| `Dockerfile`, `.dockerignore` | builds a small image; runs as a **non-root** user; health check on `/api/health` |
| `docker-compose.yml` | run app + MySQL together locally in "production mode" (configurable `STORAGE_PROVIDER`, multipart & format settings) |
| `.env.example` | template of variables (copy to `.env`, never commit `.env`) |
| `deploy/aws/*.json` | Scoped IAM policy (`s3:ListBucket` on bucket + 6 object actions), TLS-only bucket policy, bucket CORS policy for direct browser multipart PUTs, lifecycle rules, EC2 trust policy |
| `.github/workflows/ci.yml` | GitHub runs all tests on every push |

These deployment templates are environment-specific. Before reusing them in another AWS account, replace the bucket ARN/name and allowed frontend origin with values for that environment. Do not apply a policy copied from another environment without reviewing its resource scope.

### 3.2 Step A — try it locally with Docker first
Install Docker Desktop, then in the project folder:
```
cp .env.example .env        # Windows: copy .env.example .env
```
Edit `.env`: set `DB_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `JWT_SECRET` (`openssl rand -base64 48`), `STORAGE_PROVIDER=s3`, `AWS_S3_BUCKET_NAME`, and
— **for this laptop test only** — uncomment `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` with keys of a dedicated IAM user that has
the policy from `deploy/aws/iam-policy-filesphere-app.json`.
```
docker compose up --build
```
Expected: MySQL becomes healthy, then a line like `Started FileSphereApplication in ... seconds`.
Open http://localhost:8080 → register → upload a file. Then edit `.env`, remove the `DDL_AUTO` line (tables exist now) and
`docker compose up -d` again — the app must still start (that proves `validate` mode is happy).

### 3.3 Step B — harden the S3 bucket (console or CLI)
1. **Block all public access**: ON (all four boxes).
2. **Versioning**: Enabled.
3. **Default encryption**: SSE-S3 (AES-256), or optional customer-managed KMS (`AWS_S3_KMS_KEY_ID`).
4. **Bucket policy**: paste `deploy/aws/s3-bucket-policy-tls-only.json` (refuses plain-HTTP requests).
5. **CORS policy**: edit origins in `deploy/aws/s3-cors.json` and apply so browser-direct presigned multipart PUT requests succeed and return `ETag`.
6. **Lifecycle**: `s3-lifecycle.json` (aborts abandoned multipart uploads after 7 days, expires old versions after 90 days).

CLI equivalent (after `aws configure` with an admin user of *your own* account):
```
aws s3api put-public-access-block --bucket YOUR_BUCKET_NAME \
  --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
aws s3api put-bucket-versioning --bucket YOUR_BUCKET_NAME --versioning-configuration Status=Enabled
aws s3api put-bucket-encryption --bucket YOUR_BUCKET_NAME \
  --server-side-encryption-configuration '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}'
aws s3api put-bucket-policy --bucket YOUR_BUCKET_NAME --policy file://deploy/aws/s3-bucket-policy-tls-only.json
aws s3api put-bucket-cors --bucket YOUR_BUCKET_NAME --cors-configuration file://deploy/aws/s3-cors.json
aws s3api put-bucket-lifecycle-configuration --bucket YOUR_BUCKET_NAME --lifecycle-configuration file://deploy/aws/s3-lifecycle.json
```

### 3.4 Step C — IAM role for an EC2 server (least privilege)
The code calls `ListObjectsV2` on startup (`s3:ListBucket` on **this one bucket** for orphaned upload reconciliation) plus `PutObject`, `GetObject`, `GetObjectVersion`, `DeleteObject`, `AbortMultipartUpload`, and `ListMultipartUploadParts` on objects inside **this one bucket** — so the policy grants strictly those scoped permissions and never `*`.
```
aws iam create-policy --policy-name FileSphereS3Access --policy-document file://deploy/aws/iam-policy-filesphere-app.json
aws iam create-role --role-name FileSphereEc2Role --assume-role-policy-document file://deploy/aws/ec2-trust-policy.json
aws iam attach-role-policy --role-name FileSphereEc2Role --policy-arn arn:aws:iam::YOUR_ACCOUNT_ID:policy/FileSphereS3Access
aws iam create-instance-profile --instance-profile-name FileSphereEc2Profile
aws iam add-role-to-instance-profile --instance-profile-name FileSphereEc2Profile --role-name FileSphereEc2Role
```
(Console: IAM → Roles → Create role → AWS service → EC2 → attach your policy.)

### 3.5 Step D — database (RDS MySQL)
Create an RDS MySQL 8 instance: **Public access = No**, initial database name `filesphere_db`, a strong master password
(store it in a password manager). Its security group must allow **port 3306 only from the EC2 instance's security group**.
Note the *endpoint* (looks like `xxxx.region.rds.amazonaws.com`).

### 3.6 Step E — the server (EC2)
1. Launch **Amazon Linux 2023**; attach instance profile `FileSphereEc2Profile`.
2. Security group: inbound 80 + 443 from anywhere, **22 from My IP only**.
3. Docker containers cannot reach the role credentials with AWS's default metadata setting. Fix once:
   ```
   aws ec2 modify-instance-metadata-options --instance-id i-YOURINSTANCE --http-tokens required --http-put-response-hop-limit 2 --http-endpoint enabled
   ```
4. SSH in and install Docker + git:
   ```
   sudo dnf install -y docker git && sudo systemctl enable --now docker && sudo usermod -aG docker ec2-user
   ```
   (log out and back in)
5. Get the code and build:
   ```
   git clone https://github.com/thevibingteen/FileSphere.git && cd FileSphere
   cp .env.example .env && nano .env      # DB_URL -> RDS endpoint, STORAGE_PROVIDER=s3, NO AWS keys!
   ```
   In `docker-compose.yml` or a prod compose file you can omit the local `db` container when using RDS. Run `DDL_AUTO=update` on the first start only, then remove it.

### 3.7 Step F — HTTPS
You need a domain name pointing (A record) to the EC2 public IP. Install Caddy (see caddyserver.com/docs/install) and use this `Caddyfile`:
```
your-filesphere-domain.example.com {
    reverse_proxy 127.0.0.1:8080
}
```
Caddy obtains and renews the certificate automatically. Alternative used in bigger setups: Application Load Balancer + AWS Certificate Manager.
Because the app runs with `server.forward-headers-strategy=framework`, it knows the original request was HTTPS.

### 3.8 Verify
```
curl https://your-filesphere-domain.example.com/api/health                 # {"status":"UP",...}
curl -i https://your-filesphere-domain.example.com/api/files               # 401
```
In the browser: register → upload (small + 3 GB multipart video/archive) → download → share link → open link in a private window.
In S3 console: the plain object URL still says **AccessDenied**.

### 3.9 Common errors and fixes
| Symptom | Cause | Fix |
|---|---|---|
| App exits: `Could not resolve placeholder 'JWT_SECRET'` | env var missing | check `--env-file` path and spelling |
| `Schema-validation: missing table [users]` | first start without `DDL_AUTO=update` | start once with it, then remove |
| `Communications link failure` | RDS security group / wrong endpoint | allow 3306 from EC2 SG; check endpoint |
| `Unable to load credentials from any of the providers` | role not attached, or hop limit still 1 | attach instance profile; run step 8.3 |
| `AccessDenied` on upload only | policy bucket name wrong | policy Resource must be `arn:aws:s3:::BUCKET/*` |
| Browser multipart PUT blocked by CORS or missing ETag | S3 CORS missing `PUT` or `ExposeHeaders: ETag` | apply updated `deploy/aws/s3-cors.json` |
| Upload of single-request file fails with 413 | proxy limit (`MAX_FILE_SIZE_MB`) or user storage quota | large files automatically use `/api/files/multipart/*` up to `MULTIPART_MAX_FILE_SIZE_BYTES` (default 5 GB) |

### 3.10 Cost and cleanup
Check current AWS pricing / free-tier rules for your account. When you finish demoing: stop or terminate EC2, delete RDS
(take a snapshot if you want to keep data), empty and delete the S3 bucket (**all versions**), and delete the IAM user/keys you used for the laptop test.

### 3.11 Known limitations
* JWT is kept in the browser's `localStorage` and logout is client-side; a stolen token works until it expires (24 h). Future: short-lived tokens + refresh, token blocklist.
* No login rate-limiting yet. Future: Bucket4j / AWS WAF.
* Tables are created by Hibernate; a production team would use Flyway migrations.
* Standalone admin analytics/user-management UI, e-mail verification, and ML-based anomaly models are planned future enhancements (per-user behaviour-based ransomware detection, Automatic Protective Mode `423 LOCKED` with `ADMIN` cross-account release, and SHA-256 Verified Disaster Recovery are implemented).

### 3.12 Alternative deployment checklist
- [ ] `docker compose up --build` works locally and the app still starts after removing `DDL_AUTO`
- [ ] Bucket: public access blocked, versioning on, encryption on, TLS-only policy, CORS policy, lifecycle set
- [ ] EC2 uses an IAM **role**; no AWS keys on the server; `STORAGE_PROVIDER=s3`
- [ ] RDS is not publicly accessible
- [ ] HTTPS works; `/api/health` = UP
- [ ] Small uploads, 3 GB+ multipart uploads, SHA-256 verified public share links, and Trash permanent deletion verified

