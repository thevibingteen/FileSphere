# Phase 14 — Deployment

## 1. What we are building and WHY
So far FileSphere runs only on your laptop. Deployment puts it on a server on the internet, **securely**.
Rules we keep: no AWS keys anywhere, private bucket, least-privilege IAM, HTTPS, database not public, dual storage switching via configuration (`STORAGE_PROVIDER=s3` in prod, `local` in dev/test).

## 2. Architecture
```
 Browser ──HTTPS──▶ Caddy (reverse proxy, free auto-HTTPS certificate)
    │                 │  http://127.0.0.1:8080  (never exposed publicly)
    │                 ▼
    │     ┌───────── EC2 instance ─────────┐
    │     │  Docker container: FileSphere  │──── IAM ROLE (temporary keys, scoped S3 policy) ──▶ S3 bucket (PRIVATE,
    │     └────────────────────────────────┘                                                    versioned, encrypted)
    │                 │ port 3306 (only from EC2's security group)                                    ▲
    │                 ▼                                                                               │
    │          RDS MySQL (NOT publicly accessible)                                                    │
    └─────── Direct HTTPS PUT chunks (short-lived presigned part URLs for large files ≥ multi-GB) ────┘
```
* **IAM role instead of access keys**: AWS gives the EC2 instance short-lived credentials automatically.
  The SDK's `DefaultCredentialsProvider` (in `S3Config`) finds them. There is nothing to leak.
* **Direct presigned multipart uploads**: Large files (3 GB+ videos, archives, datasets) upload directly from the browser to S3 in parallel chunks using short-lived presigned URLs, avoiding proxy timeouts and JVM heap buffering.
* **Security groups** are firewalls: internet → 80/443 only; SSH (22) only from *your* IP; MySQL only from the app server.

## 3. What changed in the project
| File | Purpose |
|---|---|
| `src/main/resources/application-prod.properties` | production settings (`STORAGE_PROVIDER=s3`, no SQL logging, no stack traces, `ddl-auto=validate`, proxy HTTPS headers) |
| `Dockerfile`, `.dockerignore` | builds a small image; runs as a **non-root** user; health check on `/api/health` |
| `docker-compose.yml` | run app + MySQL together locally in "production mode" (configurable `STORAGE_PROVIDER`, multipart & format settings) |
| `.env.example` | template of variables (copy to `.env`, never commit `.env`) |
| `deploy/aws/*.json` | Scoped IAM policy (`s3:ListBucket` on bucket + 6 object actions), TLS-only bucket policy, bucket CORS policy for direct browser multipart PUTs, lifecycle rules, EC2 trust policy |
| `.github/workflows/ci.yml` | GitHub runs all tests on every push |

Replace `YOUR_BUCKET_NAME` in the JSON files and `your-filesphere-domain.example.com` in `deploy/aws/s3-cors.json` with your real bucket name and origin.

## 4. Step A — try it locally with Docker first (recommended)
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

## 5. Step B — harden the S3 bucket (console or CLI)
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

## 6. Step C — IAM role for the server (least privilege)
The code calls `ListObjectsV2` on startup (`s3:ListBucket` on **this one bucket** for orphaned upload reconciliation) plus `PutObject`, `GetObject`, `GetObjectVersion`, `DeleteObject`, `AbortMultipartUpload`, and `ListMultipartUploadParts` on objects inside **this one bucket** — so the policy grants strictly those scoped permissions and never `*`.
```
aws iam create-policy --policy-name FileSphereS3Access --policy-document file://deploy/aws/iam-policy-filesphere-app.json
aws iam create-role --role-name FileSphereEc2Role --assume-role-policy-document file://deploy/aws/ec2-trust-policy.json
aws iam attach-role-policy --role-name FileSphereEc2Role --policy-arn arn:aws:iam::YOUR_ACCOUNT_ID:policy/FileSphereS3Access
aws iam create-instance-profile --instance-profile-name FileSphereEc2Profile
aws iam add-role-to-instance-profile --instance-profile-name FileSphereEc2Profile --role-name FileSphereEc2Role
```
(Console: IAM → Roles → Create role → AWS service → EC2 → attach your policy.)

## 7. Step D — database (RDS MySQL)
Create an RDS MySQL 8 instance: **Public access = No**, initial database name `filesphere_db`, a strong master password
(store it in a password manager). Its security group must allow **port 3306 only from the EC2 instance's security group**.
Note the *endpoint* (looks like `xxxx.region.rds.amazonaws.com`).

## 8. Step E — the server (EC2)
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

## 9. Step F — HTTPS
You need a domain name pointing (A record) to the EC2 public IP. Install Caddy (see caddyserver.com/docs/install) and use this `Caddyfile`:
```
your-filesphere-domain.example.com {
    reverse_proxy 127.0.0.1:8080
}
```
Caddy obtains and renews the certificate automatically. Alternative used in bigger setups: Application Load Balancer + AWS Certificate Manager.
Because the app runs with `server.forward-headers-strategy=framework`, it knows the original request was HTTPS.

## 10. Verify
```
curl https://your-filesphere-domain.example.com/api/health                 # {"status":"UP",...}
curl -i https://your-filesphere-domain.example.com/api/files               # 401
```
In the browser: register → upload (small + 3 GB multipart video/archive) → download → share link → open link in a private window.
In S3 console: the plain object URL still says **AccessDenied**.

## 11. Common errors and fixes
| Symptom | Cause | Fix |
|---|---|---|
| App exits: `Could not resolve placeholder 'JWT_SECRET'` | env var missing | check `--env-file` path and spelling |
| `Schema-validation: missing table [users]` | first start without `DDL_AUTO=update` | start once with it, then remove |
| `Communications link failure` | RDS security group / wrong endpoint | allow 3306 from EC2 SG; check endpoint |
| `Unable to load credentials from any of the providers` | role not attached, or hop limit still 1 | attach instance profile; run step 8.3 |
| `AccessDenied` on upload only | policy bucket name wrong | policy Resource must be `arn:aws:s3:::BUCKET/*` |
| Browser multipart PUT blocked by CORS or missing ETag | S3 CORS missing `PUT` or `ExposeHeaders: ETag` | apply updated `deploy/aws/s3-cors.json` |
| Upload of single-request file fails with 413 | proxy limit (`MAX_FILE_SIZE_MB`) or user storage quota | large files automatically use `/api/files/multipart/*` up to `MULTIPART_MAX_FILE_SIZE_BYTES` (default 5 GB) |

## 12. Cost and cleanup
Check current AWS pricing / free-tier rules for your account. When you finish demoing: stop or terminate EC2, delete RDS
(take a snapshot if you want to keep data), empty and delete the S3 bucket (**all versions**), and delete the IAM user/keys you used for the laptop test.

## 13. Known limitations
* JWT is kept in the browser's `localStorage` and logout is client-side; a stolen token works until it expires (24 h). Future: short-lived tokens + refresh, token blocklist.
* No login rate-limiting yet. Future: Bucket4j / AWS WAF.
* Tables are created by Hibernate; a production team would use Flyway migrations.
* Standalone admin analytics/user-management UI, e-mail verification, and ML-based anomaly models are planned future enhancements (per-user behaviour-based ransomware detection, Automatic Protective Mode `423 LOCKED` with `ADMIN` cross-account release, and SHA-256 Verified Disaster Recovery are implemented).

## 14. Phase 14 checklist
- [ ] `docker compose up --build` works locally and the app still starts after removing `DDL_AUTO`
- [ ] Bucket: public access blocked, versioning on, encryption on, TLS-only policy, CORS policy, lifecycle set
- [ ] EC2 uses an IAM **role**; no AWS keys on the server; `STORAGE_PROVIDER=s3`
- [ ] RDS is not publicly accessible
- [ ] HTTPS works; `/api/health` = UP
- [ ] Small uploads, 3 GB+ multipart uploads, SHA-256 verified public share links, and Trash permanent deletion verified
