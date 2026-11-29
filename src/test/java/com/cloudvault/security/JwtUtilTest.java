package com.cloudvault.security;

import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UserDetails;

import static org.junit.jupiter.api.Assertions.*;

class JwtUtilTest {

    private static final String SECRET = "unit-test-secret-that-is-long-enough-for-hs256-abc";

    private final JwtUtil jwtUtil = new JwtUtil(SECRET, 60_000);

    private UserDetails userDetails(String email) {
        return org.springframework.security.core.userdetails.User
                .withUsername(email).password("ignored").roles("USER").build();
    }

    @Test
    void tokenContainsEmailAndUserId() {
        String token = jwtUtil.generateToken("a@b.com", 7L, "USER");
        assertEquals("a@b.com", jwtUtil.extractEmail(token));
        assertEquals(7L, jwtUtil.extractUserId(token));
    }

    @Test
    void validToken_isAcceptedForTheRightUser() {
        String token = jwtUtil.generateToken("a@b.com", 7L, "USER");
        assertTrue(jwtUtil.validateToken(token, userDetails("a@b.com")));
    }

    @Test
    void validToken_isRejectedForADifferentUser() {
        String token = jwtUtil.generateToken("a@b.com", 7L, "USER");
        assertFalse(jwtUtil.validateToken(token, userDetails("someone-else@b.com")));
    }

    @Test
    void tokenSignedWithAnotherSecret_isRejected() {
        JwtUtil attacker = new JwtUtil("a-completely-different-secret-key-of-32-plus-chars", 60_000);
        String forged = attacker.generateToken("a@b.com", 7L, "ADMIN");
        assertThrows(JwtException.class, () -> jwtUtil.extractEmail(forged));
    }

    @Test
    void expiredToken_isRejected() {
        JwtUtil shortLived = new JwtUtil(SECRET, -1000); // already expired when created
        String token = shortLived.generateToken("a@b.com", 7L, "USER");
        assertThrows(JwtException.class, () -> jwtUtil.extractEmail(token));
    }

    @Test
    void garbageToken_isRejected() {
        assertThrows(RuntimeException.class, () -> jwtUtil.extractEmail("not.a.jwt"));
    }

    @Test
    void tooShortSecret_isRefusedAtStartup() {
        assertThrows(RuntimeException.class, () -> new JwtUtil("short", 60_000));
    }
}
