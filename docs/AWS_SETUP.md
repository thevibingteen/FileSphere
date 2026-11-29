# AWS setup (summary — full commands in PHASE14-DEPLOYMENT.md, section 5-7)

## Concepts
* **S3 bucket** – a named container for objects (like a top-level drive). Names are globally unique.
* **S3 object** – a file's bytes + metadata, addressed by a **key** (`users/{ownerId}/folders/{folderId}/{uuid}-{safeName}`).
* **Storage provider switch** – set `STORAGE_PROVIDER=s3` for real AWS S3 storage or `STORAGE_PROVIDER=local` for AES-256-GCM encrypted local development/test storage.
* **IAM** – who may do what in AWS. **Least privilege** = give only the permissions actually needed.

## Steps
1. **Account**: create an AWS account, turn on MFA for the root user, and never use root for daily work.
2. **Bucket** (S3 → Create bucket): choose a region near you (e.g. `ap-south-1`), keep **Block all public access = ON**,
   enable **Bucket Versioning**, **Default encryption = SSE-S3** (or configure `AWS_S3_KMS_KEY_ID` for SSE-KMS).
3. **Bucket policy**: apply `deploy/aws/s3-bucket-policy-tls-only.json` (replace `YOUR_BUCKET_NAME`).
4. **CORS policy (required for direct browser multipart uploads)**: edit origins in `deploy/aws/s3-cors.json` to match your domain/ports and apply it:
   ```bash
   aws s3api put-bucket-cors --bucket YOUR_BUCKET_NAME --cors-configuration file://deploy/aws/s3-cors.json
   ```
   `ExposeHeaders` MUST include `ETag` so the browser JS uploader can collect each uploaded part's ETag for `/complete`.
5. **Lifecycle**: apply `deploy/aws/s3-lifecycle.json` (aborts abandoned multipart uploads after 7 days and expires noncurrent versions after 90 days; application cleanup also aborts expired sessions on schedule).
6. **Local development credentials**: IAM → Users → create a *dedicated* user (no console access) → attach the policy from
   `deploy/aws/iam-policy-filesphere-app.json` → create an access key → run `aws configure` (or use `STORAGE_PROVIDER=local` + `FILESPHERE_ENCRYPTION_KEY` offline).
   Keys live in `~/.aws/credentials` or environment variables — **never in the project, never on GitHub**.
7. **Production**: attach an **IAM role** to EC2 instead of static keys (see `docs/PHASE14-DEPLOYMENT.md`), set `STORAGE_PROVIDER=s3`, `AWS_REGION`, and `AWS_S3_BUCKET_NAME`.
8. **Test privacy**: upload a file, copy its S3 "Object URL", open it in a private window → must show *AccessDenied* (downloads only work through authorized API endpoints or short-lived presigned URLs).

## Why these five permissions?
| Permission | Used for |
|---|---|
| `s3:PutObject` | upload (and multipart create / part upload / complete) |
| `s3:GetObject` | download and short-lived presigned download URLs |
| `s3:DeleteObject` | permanent delete |
| `s3:AbortMultipartUpload` | cancel or clean up failed/expired multipart uploads |
| `s3:ListMultipartUploadParts` | verify/inspect in-progress multipart upload parts |

## If a key ever leaks
IAM → user → Security credentials → **Deactivate** then delete the key, create a new one, and review CloudTrail for unexpected use.
If it was pushed to GitHub, treat it as compromised even after deleting the commit.
