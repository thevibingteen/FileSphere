# FileSphere — Project Report

## 1. Abstract
FileSphere is a secure web-based cloud file storage and management system. Users register, log in, and upload files that are stored
in a private Amazon S3 bucket while MySQL keeps their metadata. Features include folders, search, trash/restore, file versioning,
SHA-256 duplicate detection, user-to-user sharing, time-limited revocable links using S3 presigned URLs, a storage dashboard and an
activity log. The backend is Java Spring Boot with JWT security; the system follows least-privilege IAM, encrypted storage and
server-side authorization, and is covered by automated unit, integration and security tests.

## 2. Problem statement
Files kept on one laptop or pen drive are easily lost, hard to share safely, and e-mail attachments have size limits and no history.
Public cloud drives exist but students rarely understand how they work internally. We need a secure, understandable system that stores
files durably in the cloud, lets only authorised people access them, and keeps history so mistakes can be undone.

## 3. Objectives
1. Store files durably in cloud object storage, never inside the database.
2. Allow access only to the owner or explicitly authorised users.
3. Provide organisation (folders, search) and safety (trash, versions).
4. Share files temporarily without making storage public.
5. Detect duplicate content to save space.
6. Apply secure development practices and demonstrate them with tests.
7. Learn and demonstrate AWS S3, IAM, REST design, JPA and Spring Security.

## 4. Existing system
Local disks/pen drives (no remote access, no backup), e-mail attachments (size limits, copies everywhere), and commercial drives
(closed source; not suitable for learning internals). Many hobby projects store files in the database or in a public bucket and
trust IDs sent by the browser — leading to data leaks.

## 5. Proposed system
A layered Spring Boot application: browser → REST API → services → repositories → MySQL; services → AWS SDK → private S3 bucket.
Authorization is enforced in the service layer on every call; shared access is explicit and revocable.

## 6. Advantages
* Durable, encrypted, versioned storage (S3) with low-cost scaling.
* Strong isolation between users; ids cannot be guessed to access data.
* No secrets in code; IAM role in production; least-privilege permissions.
* Undo mistakes: Trash and version history.
* Duplicate detection by content, not name.
* Clear layering makes it easy to explain and extend; automated tests guard behaviour.

## 7. Limitations
Uploads are buffered through the server (≤ 25 MB default); JWT stored in localStorage with client-side logout; no rate limiting,
e-mail verification or password reset; admin dashboard and file rename not implemented; Hibernate-managed schema; simple prompt-based
dialogs for share/version actions; no virus scanning.

## 8. Functional requirements
FR1 register · FR2 login/logout · FR3 profile + change password · FR4 upload with type/size validation · FR5 list/download/metadata ·
FR6 folders (create, rename, nest, delete-if-empty) · FR7 move files · FR8 search + sort · FR9 soft delete, restore, permanent delete ·
FR10 versions: add, list, restore · FR11 duplicate detection · FR12 share with user (viewer/editor) · FR13 time-limited, revocable links ·
FR14 dashboard (counts, storage, recents) · FR15 activity log · FR16 meaningful error responses.

## 9. Non-functional requirements
Security (hashing, JWT, authZ, private bucket, encryption, least privilege) · Reliability (S3 durability, soft delete, versions) ·
Performance (indexed lookups, streaming downloads, multipart upload) · Usability (responsive UI, toasts, clear messages) ·
Maintainability (layers, DTOs, central exception handler, tests) · Portability (Docker, env-var config) · Auditability (activity log).

## 10. System architecture
See `ARCHITECTURE.md`. Layers: Controller → Service → Repository → MySQL; Service → S3Service → AWS SDK → S3. Stateless server (JWT) so it can be scaled horizontally.

## 11. Database design
See `DATABASE.md`: six tables — users, folders, files, file_versions, file_shares, activity_logs — related by foreign keys with indexes on owner, folder, checksum, share token, user and time.

## 12. AWS architecture
Private S3 bucket (block public access, versioning, SSE-S3, TLS-only policy, lifecycle rules); EC2 running the Docker image with an IAM
role limited to four object actions on that bucket; RDS MySQL in a private network; Caddy/ALB for HTTPS; presigned URLs for temporary access.
See `PHASE14-DEPLOYMENT.md`.

## 13. Module descriptions
| Module | Responsibility |
|---|---|
| Authentication (`AuthService`, `JwtUtil`, `JwtAuthenticationFilter`, `SecurityConfig`) | register, login, BCrypt, issue/verify JWT, protect endpoints |
| File (`FileService`) | upload, validation, hashing, listing/search, download, trash |
| Storage (`S3Service`) | all S3 calls: put, multipart, get, delete, presign |
| Folder (`FolderService`) | folder CRUD with ownership checks |
| Version (`FileVersionService`) | new versions, history, restore |
| Share (`FileShareService`) | user shares, link shares, revoke, resolve link |
| Dashboard / Activity | statistics and audit trail |
| User (`UserService`) | profile, password change |
| Exception handling (`GlobalExceptionHandler`) | consistent safe JSON errors |
| Frontend (`static/`) | pages + JS calling the API |

## 14. API documentation
See `API.md`.

## 15. Testing
74 automated tests: 36 unit tests (`FileUtils`, `JwtUtil`, `FileService`, `FileShareService`), 37 integration/security tests with MockMvc + H2 + mocked S3,
and 1 application-start smoke test. Covered: validation, duplicates, IDOR/cross-user access, tamper/expired tokens, trash flow, folders, sharing
(viewer/revoke/link), versions, dashboard/activity, safe error output. Manual checks: curl scripts and S3 "AccessDenied" test (`PHASE13-TESTING.md`).
CI runs the suite on every push.

## 16. Results
*(Fill in after running on your machine.)* Record: number of tests passed (`mvn test`), screenshots of dashboard/files/trash/shared/activity,
the S3 console showing Block Public Access ON + versioning + encryption, and the AccessDenied result for a plain object URL.

## 17. Future enhancements
Admin dashboard and statistics; file rename; browser-direct presigned multipart upload; refresh tokens / httpOnly cookies; rate limiting and WAF;
e-mail verification and password reset; Flyway migrations; storage quota enforcement; thumbnails/preview; virus scanning; CloudFront; S3 event notifications;
mobile app.

## 18. Conclusion
FileSphere shows how a real cloud storage product separates concerns: bytes in S3, metadata in MySQL, rules in services. By enforcing authorization
on the server, keeping the bucket private, avoiding hard-coded secrets and using least-privilege IAM, it demonstrates practical cloud security. The project
meets its objectives and provides a base for further features.

## 19. Viva questions and answers
**Why cloud storage?** Durable, scalable, accessible anywhere, pay-for-use, no hardware to maintain; S3 stores copies across multiple facilities.

**Why AWS S3?** Mature object storage with versioning, encryption, IAM integration, presigned URLs, lifecycle rules and a good Java SDK.

**What is a bucket? An object?** A bucket is a globally-named container; an object is the file's data + metadata identified by a key inside the bucket.

**Why MySQL if files are in S3?** Files need searching, ownership, folders, sharing and history — relational queries. S3 can't do "all PDFs owned by user 5 sorted by size".

**Why not store files in MySQL?** Large binaries bloat and slow the database, make backups heavy, cost more than object storage and don't scale as well.

**How does Java talk to S3?** Through the AWS SDK v2 `S3Client` (PutObject, GetObject, DeleteObject, multipart) and `S3Presigner`; credentials come from the default provider chain (env vars, `~/.aws`, or EC2 role).

**What is a REST API?** HTTP-based interface where URLs are resources and methods are actions (GET read, POST create, PUT update, DELETE remove) exchanging JSON, stateless.

**How does authentication work?** Login checks the BCrypt hash; server returns a signed JWT; client sends it on each request; `JwtAuthenticationFilter` verifies signature/expiry and sets the current user.

**What is BCrypt / why hash?** One-way, salted, slow hashing; a database leak doesn't reveal passwords, and identical passwords produce different hashes.

**How does authorization work?** After knowing who you are, services check what you may do: `findByIdAndOwnerId` for owner-only actions; `getAccessibleFile` allows owner or active share; `getEditableFile` requires EDITOR. Foreign ids return 404.

**Why 404 instead of 403 for others' files?** A 403 would confirm the file exists; 404 reveals nothing.

**What is IDOR and how do you prevent it?** Insecure Direct Object Reference: changing an id in the URL to reach someone else's data. We never trust ids alone — every query includes the owner or share check; tests prove it.

**How do presigned URLs work?** The server, using its credentials, signs a URL for one object, one action and a short expiry. Whoever holds it can perform just that action until it expires; the bucket stays private.

**How is sharing secure?** USER shares are rows checked on each request; LINK shares use a long random token, expiry and revoke flag checked on every open, then a 10-minute presigned URL.

**How does S3 versioning work and how do you use it?** With versioning on, overwriting/deleting keeps older versions with version ids. We also give each uploaded version its own key and database row, so history is visible and restorable in the app; restoring creates a new version.

**How does duplicate detection work? Why not compare names?** We compute SHA-256 of the content; same bytes → same hash. Names can match with different content, or differ with identical content, so only the hash is reliable. Checked per user before uploading to S3.

**Why SHA-256 and not MD5?** MD5 is broken for collisions; SHA-256 is the standard secure choice.

**What happens on delete?** Soft delete flag (Trash). Only "permanent delete" removes every version's S3 object and database rows.

**How do you protect secrets?** Environment variables; `.gitignore` for `.env`; IAM role in production; JWT secret required at startup; error messages hide internals.

**What is least privilege here?** The app's IAM policy allows only Put/Get/DeleteObject and AbortMultipartUpload on objects of one bucket — no listing, no other buckets, no admin rights.

**Why is CSRF disabled?** We authenticate with an `Authorization` header, not cookies, so browsers don't attach credentials automatically; CSRF's mechanism doesn't apply. (If cookies were used, CSRF protection would be needed.)

**What is multipart upload?** Splitting a big file into parts uploaded and verified separately then assembled by S3; failed parts can be retried, and aborted uploads are cleaned up.

**Explain the complete architecture.** Browser calls REST controllers with a JWT; filter identifies the user; services enforce rules and use repositories (MySQL) for metadata and `S3Service` for bytes; the bucket is private; shares and presigned URLs provide controlled access; activity log records actions.

**What would you improve?** Admin module, direct-to-S3 uploads, refresh tokens/rate limiting, Flyway, quota enforcement.

## 20. Resume project description
**FileSphere — Secure Cloud File Storage System** (Java, Spring Boot, MySQL, AWS S3, IAM, Docker) · *GitHub: your-link*
* Built a full-stack cloud storage app with JWT authentication, BCrypt password hashing and role-based access using Spring Security.
* Stored files in a private, encrypted, versioned Amazon S3 bucket via the AWS SDK for Java; metadata in MySQL with JPA/Hibernate.
* Implemented folders, search, trash/restore, version history, SHA-256 duplicate detection, S3 multipart upload, and time-limited share links with presigned URLs.
* Enforced server-side authorization against IDOR and applied least-privilege IAM; credentials supplied by environment variables / IAM roles only.
* Wrote 74 unit, integration and security tests (JUnit 5, Mockito, MockMvc); containerised with Docker and automated CI with GitHub Actions; documented deployment on EC2 + RDS + S3.

*Short version:* "Developed a secure cloud file-storage platform (Spring Boot, MySQL, AWS S3) with JWT auth, versioning, deduplication and presigned-URL sharing; 74 automated tests and Docker/CI deployment."
