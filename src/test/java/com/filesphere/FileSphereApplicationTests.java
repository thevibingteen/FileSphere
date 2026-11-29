package com.filesphere;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * Smoke test: passes if the whole Spring application can start.
 * The "test" profile makes it use the in-memory H2 database, so this test
 * no longer needs MySQL or AWS to be available (Phase 13 change).
 */
@SpringBootTest
@ActiveProfiles("test")
class FileSphereApplicationTests {

    @Test
    void contextLoads() {
    }
}
