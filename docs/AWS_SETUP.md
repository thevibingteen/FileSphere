# AWS setup (summary — full commands in PHASE14-DEPLOYMENT.md, section 5-7)

## Concepts
* **S3 bucket** – a named container for objects (like a top-level drive). Names are globally unique.
* **S3 object** – a file's bytes + metadata, addressed by a **key** (our key: `users/{userId}/folders/{folderId}/{uuid}-{safeName}`).
* **IAM** – who may do what in AWS. **Least privilege** = give only the permissions actually needed.

## Steps
1. **Account**: create an AWS account, turn on MFA for the root user, and never use root for daily work.
2. **Bucket** (S3 → Create bucket): choose a region near you (e.g. `ap-south-1`), keep **Block all public access = ON**,
   enable **Bucket Versioning**, **Default encryption = SSE-S3**.
3. **Bucket policy**: `deploy/aws/s3-bucket-policy-tls-only.json` (replace `YOUR_BUCKET_NAME`).
4. **Lifecycle**: `deploy/aws/s3-lifecycle.json`.
5. **Local development credentials**: IAM → Users → create a *dedicated* user (no console access) → attach the policy from
   `deploy/aws/iam-policy-filesphere-app.json` → create an access key → run `aws configure`.
   Keys live in `~/.aws/credentials` or environment variables — **never in the project, never on GitHub**.
6. **Production**: attach an **IAM role** to EC2 instead of keys (see PHASE14-DEPLOYMENT.md).
7. **Test privacy**: upload a file, copy its "Object URL", open it in a private window → must show *AccessDenied*.

## Why these four permissions?
| Permission | Used for |
|---|---|
| `s3:PutObject` | upload (and multipart create / upload part / complete) |
| `s3:GetObject` | download and presigned URLs |
| `s3:DeleteObject` | permanent delete |
| `s3:AbortMultipartUpload` | clean up failed multipart uploads |

## If a key ever leaks
IAM → user → Security credentials → **Deactivate** then delete the key, create a new one, and review CloudTrail for unexpected use.
If it was pushed to GitHub, treat it as compromised even after deleting the commit.
