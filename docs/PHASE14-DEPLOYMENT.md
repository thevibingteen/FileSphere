# Phase 14 — Deployment

## 1. What we are building and WHY
So far FileSphere runs only on your laptop. Deployment puts it on a server on the internet, **securely**.
Rules we keep: no AWS keys anywhere, private bucket, least-privilege IAM, HTTPS, database not public.

## 2. Architecture
```
 Browser ──HTTPS──▶ Caddy (reverse proxy, free auto-HTTPS certificate)
                      │  http://127.0.0.1:8080  (never exposed publicly)
                      ▼
          ┌───────── EC2 instance ─────────┐
          │  Docker container: FileSphere  │──── IAM ROLE (temporary keys, 4 S3 actions only)──▶ S3 bucket (PRIVATE,
          └────────────────────────────────┘                                                    versioned, encrypted)
                      │ port 3306 (only from EC2's security group)
                      ▼
               RDS MySQL (NOT publicly accessible)
```
* **IAM role instead of access keys**: AWS gives the EC2 instance short-lived credentials automatically.
  The SDK's `DefaultCredentialsProvider` (already in `S3Config`) finds them. There is nothing to leak.
* **Security groups** are firewalls: internet → 80/443 only; SSH (22) only from *your* IP; MySQL only from the app server.

## 3. What changed in the project
| File | Purpose |
|---|---|
| `src/main/resources/application-prod.properties` | production settings: no SQL logging, no stack traces, `ddl-auto=validate`, trusts proxy HTTPS headers, graceful shutdown |
| `Dockerfile`, `.dockerignore` | builds a small image; runs as a **non-root** user; health check on `/api/health` |
| `docker-compose.yml` | run app + MySQL together locally in "production mode" |
| `.env.example` | template of variables (copy to `.env`, never commit `.env`) |
| `deploy/aws/*.json` | IAM policy, TLS-only bucket policy, lifecycle rules, EC2 trust policy |
| `.github/workflows/ci.yml` | GitHub runs all tests on every push |
| **Deleted** `TestController.java` | the Phase 4 `/api/test/s3-connection` endpoint revealed the bucket name and AWS error text to any logged-in user |

Replace `YOUR_BUCKET_NAME` in the JSON files with your real bucket name (this is a name, not a secret).

## 4. Step A — try it locally with Docker first (recommended)
Install Docker Desktop, then in the project folder:
```
cp .env.example .env        # Windows: copy .env.example .env
```
Edit `.env`: set `DB_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `JWT_SECRET` (`openssl rand -base64 48`), `AWS_S3_BUCKET_NAME`, and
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
3. **Default encryption**: SSE-S3 (AES-256).
4. **Bucket policy**: paste `deploy/aws/s3-bucket-policy-tls-only.json` (refuses plain-HTTP requests).
5. **Lifecycle**: `s3-lifecycle.json` (aborts abandoned multipart uploads after 7 days, expires old versions after 90 days).

CLI equivalent (after `aws configure` with an admin user of *your own* account):
```
aws s3api put-public-access-block --bucket YOUR_BUCKET_NAME \
  --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
aws s3api put-bucket-versioning --bucket YOUR_BUCKET_NAME --versioning-configuration Status=Enabled
aws s3api put-bucket-encryption --bucket YOUR_BUCKET_NAME \
  --server-side-encryption-configuration '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}'
aws s3api put-bucket-policy --bucket YOUR_BUCKET_NAME --policy file://deploy/aws/s3-bucket-policy-tls-only.json
aws s3api put-bucket-lifecycle-configuration --bucket YOUR_BUCKET_NAME --lifecycle-configuration file://deploy/aws/s3-lifecycle.json
```

## 6. Step C — IAM role for the server (least privilege)
The code only ever calls: `PutObject` (also covers multipart create/part/complete), `GetObject` (also used for presigned URLs),
`DeleteObject`, `AbortMultipartUpload` — so the policy grants exactly those four, on objects in **this one bucket**, nothing else
(no `ListBucket`, no `*`).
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
   git clone https://github.com/YOUR_USER/filesphere.git && cd filesphere
   docker build -t filesphere .
   ```
6. Create `/home/ec2-user/filesphere.env` (permissions `chmod 600`) — **no AWS keys in it**:
   ```
   DB_URL=jdbc:mysql://YOUR_RDS_ENDPOINT:3306/filesphere_db?useSSL=true&serverTimezone=UTC
   DB_USERNAME=admin
   DB_PASSWORD=...
   JWT_SECRET=...
   AWS_REGION=ap-south-1
   AWS_S3_BUCKET_NAME=YOUR_BUCKET_NAME
   DDL_AUTO=update
   ```
7. First start (creates tables):
   ```
   docker run -d --name filesphere --restart unless-stopped --env-file /home/ec2-user/filesphere.env -p 127.0.0.1:8080:8080 filesphere
   docker logs -f filesphere
   ```
   After you see `Started FileSphereApplication`, delete the `DDL_AUTO=update` line, then
   `docker rm -f filesphere` and run the same `docker run` command again (now in safe `validate` mode).

## 9. Step F — HTTPS
You need a domain name pointing (A record) to the EC2 public IP. Install Caddy (see caddyserver.com/docs/install) and use this `Caddyfile`:
```
yourdomain.com {
    reverse_proxy 127.0.0.1:8080
}
```
Caddy obtains and renews the certificate automatically. Alternative used in bigger setups: Application Load Balancer + AWS Certificate Manager.
Because the app runs with `server.forward-headers-strategy=framework`, it knows the original request was HTTPS.

## 10. Verify
```
curl https://yourdomain.com/api/health                 # {"status":"UP",...}
curl -i https://yourdomain.com/api/files               # 401
curl -i https://yourdomain.com/api/test/s3-connection  # 401/404 - endpoint removed
```
In the browser: register → upload → download → share link → open link in a private window.
In S3 console: the plain object URL still says **AccessDenied**.

## 11. Common errors and fixes
| Symptom | Cause | Fix |
|---|---|---|
| App exits: `Could not resolve placeholder 'JWT_SECRET'` | env var missing | check `--env-file` path and spelling |
| `Schema-validation: missing table [users]` | first start without `DDL_AUTO=update` | start once with it, then remove |
| `Communications link failure` | RDS security group / wrong endpoint | allow 3306 from EC2 SG; check endpoint |
| `Unable to load credentials from any of the providers` | role not attached, or hop limit still 1 | attach instance profile; run step 8.3 |
| `AccessDenied` on upload only | policy bucket name wrong | policy Resource must be `arn:aws:s3:::BUCKET/*` |
| Browser shows "connection refused" on 443 | security group or Caddy not running | open 443; `sudo systemctl status caddy` |
| Upload of big file fails with 413 | proxy/app limit | app limit is `MAX_FILE_SIZE_MB` (default 25) |

## 12. Cost and cleanup
Check current AWS pricing / free-tier rules for your account. When you finish demoing: stop or terminate EC2, delete RDS
(take a snapshot if you want to keep data), empty and delete the S3 bucket (**all versions**), and delete the IAM user/keys you used for the laptop test.

## 13. Known limitations (be honest in your viva)
* Uploads are buffered in server memory (max 25 MB by default) — for very large files use browser-direct presigned multipart upload (future work).
* JWT is kept in the browser's `localStorage` and logout is client-side; a stolen token works until it expires (24 h). Future: short-lived tokens + refresh, token blocklist.
* No login rate-limiting yet. Future: Bucket4j / AWS WAF.
* Tables are created by Hibernate; a production team would use Flyway migrations.
* Admin dashboard page (page 14 of your UI list) is not implemented yet.

## 14. Phase 14 checklist
- [ ] `docker compose up --build` works locally and the app still starts after removing `DDL_AUTO`
- [ ] Bucket: public access blocked, versioning on, encryption on, TLS-only policy, lifecycle set
- [ ] EC2 uses an IAM **role**; no AWS keys on the server
- [ ] RDS is not publicly accessible
- [ ] HTTPS works; `/api/health` = UP
- [ ] `/api/test/s3-connection` no longer exists
- [ ] I can draw and explain the architecture diagram
