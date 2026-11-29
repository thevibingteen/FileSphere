# Phase 13 — Testing

## 1. What we are building and WHY
Automated tests are small programs that check your code for you. Without them, every new feature could
silently break an old one. For a security-focused project they are also *proof* that your rules work
("user B cannot open user A's file").

FileSphere has **74 tests** in three layers:

| Layer | What runs | Speed | Files |
|---|---|---|---|
| **Unit tests** | One class alone; database/S3 replaced by fakes (Mockito) | milliseconds | `FileUtilsTest`, `JwtUtilTest`, `FileServiceTest`, `FileShareServiceTest` |
| **Integration tests** | The *real* app (controllers + security + JPA) with in-memory **H2** database; only S3 is faked | a few seconds each group | `FileApiIntegrationTest`, `SecurityIntegrationTest` |
| **Smoke test** | Can Spring start at all? | one startup | `FileSphereApplicationTests` |

**Why fake S3?** Tests must be free, fast, repeatable and must never touch your real bucket.
**Why H2?** It is a database that lives only in memory, so tests never touch your real MySQL data.

## 2. New files (all inside your project)
```
filesphere/src/test/
├── resources/application-test.properties        <- test-only settings (H2, throw-away JWT key, 1 MB limit)
└── java/com/filesphere/
    ├── FileSphereApplicationTests.java          <- REPLACED (now uses the "test" profile)
    ├── util/FileUtilsTest.java
    ├── security/JwtUtilTest.java
    ├── service/FileServiceTest.java
    ├── service/FileShareServiceTest.java
    └── integration/
        ├── AbstractIntegrationTest.java         <- shared helpers (register user, upload file)
        ├── SecurityIntegrationTest.java
        └── FileApiIntegrationTest.java
```
Nothing in `src/main` changed for this phase. `pom.xml` already had `spring-boot-starter-test` and `h2`.

## 3. Key ideas in simple language
* `@ExtendWith(MockitoExtension.class)` + `@Mock` — creates fake repositories/S3. `when(...).thenReturn(...)`
  tells a fake what to answer; `verify(s3Service, never()).uploadObject(...)` proves S3 was **not** called.
* `@SpringBootTest` + `@AutoConfigureMockMvc` — starts the whole app and lets us send fake HTTP requests
  with `mvc.perform(get("/api/files"))` without opening a real port.
* `@ActiveProfiles("test")` — loads `application-test.properties` *on top of* `application.properties`.
* `@MockBean S3Service` — swaps only the S3 class for a fake inside the running app.
* Every integration test registers **fresh users with random emails**, so tests never depend on each other.

## 4. What the tests prove
**Security testing** (`SecurityIntegrationTest`): no token → 401 on every protected endpoint; garbage and
*tampered* JWTs → 401; duplicate email → 409; weak password/invalid email → 400; wrong password and unknown
email give the **same** message (so attackers can't discover who is registered); passwords never appear in
responses; unknown share link → 410; errors contain no stack trace.

**Authorization / IDOR testing** (`FileApiIntegrationTest`): a second user who guesses a file id gets **404**
for metadata, download, delete, move, versions and share; can't upload into someone else's folder; lists and
activity only show your own data; a VIEWER gets 403 when uploading a version; revoking a share removes access.

**Upload/download testing**: allowed/disallowed type, too large, duplicate content under a different name
(409 "This file already exists."), same name + different content allowed, same content by two *different*
users allowed, S3 key stays under `users/<id>/` with no spaces/brackets, downloaded bytes equal uploaded bytes.

**Feature flows**: trash → restore → permanent delete (S3 deleted only then), folders (rename, move, delete
only when empty), search, version upload/list/restore, share link → 302 to presigned URL → 410 after revoke.

## 5. How to run
From the folder that contains `pom.xml`:
```
mvn test                      # all 74 tests
mvn -Dtest=FileUtilsTest test # one class
mvn -Dtest=FileApiIntegrationTest#upload_duplicateContent_returns409_thisFileAlreadyExists test  # one test
```
In IntelliJ: right-click `src/test/java` → **Run 'All Tests'**.

**No MySQL, no AWS keys and no environment variables are needed for tests.**

### Expected output (end of the run)
```
[INFO] Tests run: 74, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```
(Lots of Hibernate/Spring log lines before that are normal.)

## 6. Common errors and fixes
| Error | Cause | Fix |
|---|---|---|
| `Could not resolve placeholder 'jwt.secret'` | test profile not active | class needs `@ActiveProfiles("test")`; file must be `src/test/resources/application-test.properties` |
| `Communications link failure` / MySQL error in tests | an old test without the test profile | make sure `FileSphereApplicationTests` was replaced |
| `Table "USERS" not found` / SQL grammar error on H2 | a reserved word in a column name | copy the *first* error line to me; we rename that column |
| `cannot find symbol ... record` | Java older than 17 | `java -version` must show 17+ |
| A test fails with `Status expected:<X> but was:<Y>` | a real behaviour differs from what the test expects | paste the failing test name + message; we decide whether code or test is wrong |
| `WeakKeyException` | JWT secret < 32 chars | only in tests you wrote yourself; use a longer string |

## 7. Manual API test with curl (real server, real MySQL + S3)
Start the app normally, then:
```bash
# 1. register (copy the "token" from the reply)
curl -s -X POST localhost:8080/api/auth/register -H "Content-Type: application/json" \
  -d '{"name":"Test","email":"test@example.com","password":"Password123"}'
export TOKEN=PASTE_TOKEN_HERE

# 2. upload, list, download
curl -s -X POST localhost:8080/api/files/upload -H "Authorization: Bearer $TOKEN" -F "file=@hello.txt"
curl -s localhost:8080/api/files -H "Authorization: Bearer $TOKEN"
curl -s -OJ localhost:8080/api/files/1/download -H "Authorization: Bearer $TOKEN"

# 3. same file again -> 409 "This file already exists."
curl -i -X POST localhost:8080/api/files/upload -H "Authorization: Bearer $TOKEN" -F "file=@hello.txt"

# 4. no token -> 401
curl -i localhost:8080/api/files
```
Then check in the **AWS S3 console** that the object exists, is encrypted (SSE-S3), and that opening its plain
Object URL in a browser gives **AccessDenied** (proof the bucket is private).

## 8. Phase 13 checklist
- [ ] `mvn test` → `Tests run: 74, Failures: 0`
- [ ] I can explain the difference between a unit test and an integration test
- [ ] I can explain why S3 is mocked and H2 is used in tests
- [ ] Manual curl test: register, upload, duplicate 409, no-token 401 all behave as shown
- [ ] Plain S3 object URL in a browser → AccessDenied
