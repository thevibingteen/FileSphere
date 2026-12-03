package com.filesphere.integration;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Phase 13 "security testing": can someone get in who should not? */
class SecurityIntegrationTest extends AbstractIntegrationTest {

    @Test
    void healthEndpoint_isPublic() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk());
    }

    @Test
    void protectedEndpoints_withoutToken_return401() throws Exception {
        mvc.perform(get("/api/files")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/folders")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/dashboard")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/activity")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/shared")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/files/1/download")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/security/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/security/alerts")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/security/alerts/1")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/security/alerts/1/acknowledge")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/security/alerts/1/resolve")).andExpect(status().isUnauthorized());
    }

    @Test
    void arbitraryBrowserSuppliedAlertCreationEndpoint_doesNotExist() throws Exception {
        TestUser user = registerUser("NoCreateAlert");
        mvc.perform(post("/api/security/alerts")
                        .header("Authorization", user.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riskScore\":100}"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void garbageToken_returns401() throws Exception {
        mvc.perform(get("/api/files").header("Authorization", "Bearer not.a.real.token"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void tamperedToken_returns401() throws Exception {
        TestUser user = registerUser("Tamper");
        // Change the FIRST character of the signature part (header.payload.signature),
        // so the signature no longer matches the content.
        String[] parts = user.token().split("\\.");
        char first = parts[2].charAt(0);
        String tampered = parts[0] + "." + parts[1] + "." + (first == 'A' ? 'B' : 'A') + parts[2].substring(1);

        mvc.perform(get("/api/files").header("Authorization", "Bearer " + tampered))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void register_duplicateEmail_returns409() throws Exception {
        TestUser user = registerUser("First");
        String body = objectMapper.writeValueAsString(
                Map.of("name", "Second", "email", user.email(), "password", "Password123"));

        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("already exists")));
    }

    @Test
    void register_shortPassword_returns400() throws Exception {
        String body = objectMapper.writeValueAsString(
                Map.of("name", "X", "email", "short@test.com", "password", "123"));

        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void register_invalidEmail_returns400() throws Exception {
        String body = objectMapper.writeValueAsString(
                Map.of("name", "X", "email", "not-an-email", "password", "Password123"));

        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void login_wrongPassword_returns401_withGenericMessage() throws Exception {
        TestUser user = registerUser("Login");
        String body = objectMapper.writeValueAsString(Map.of("email", user.email(), "password", "WrongPassword"));

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password"));
    }

    @Test
    void login_unknownEmail_returnsSameGenericError() throws Exception {
        // Same message as a wrong password, so attackers cannot discover which emails are registered.
        String body = objectMapper.writeValueAsString(Map.of("email", "nobody@test.com", "password", "Password123"));

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password"));
    }

    @Test
    void login_withCorrectPassword_returnsToken() throws Exception {
        TestUser user = registerUser("Good");
        String body = objectMapper.writeValueAsString(Map.of("email", user.email(), "password", "Password123"));

        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isNotEmpty());
    }

    @Test
    void passwordIsNeverReturnedInApiResponses() throws Exception {
        TestUser user = registerUser("NoPw");
        mvc.perform(get("/api/users/me").header("Authorization", user.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.password").doesNotExist());
    }

    @Test
    void unknownShareLink_returns410() throws Exception {
        mvc.perform(get("/api/shared/links/this-token-does-not-exist"))
                .andExpect(status().isGone());
    }

    @Test
    void errorResponses_doNotLeakStackTraces() throws Exception {
        TestUser user = registerUser("Leak");
        mvc.perform(get("/api/files/999999").header("Authorization", user.bearer()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("File not found"))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.exception").doesNotExist());
    }

    @Test
    void faviconAndAllStaticPages_areAccessibleAndFreeOfOldBranding() throws Exception {
        mvc.perform(get("/favicon.ico")).andExpect(status().isOk());
        mvc.perform(get("/")).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl("index.html"));

        String[] pages = {
                "/index.html", "/login.html", "/register.html", "/dashboard.html",
                "/files.html", "/shared.html", "/trash.html", "/activity.html",
                "/security.html", "/recovery.html", "/profile.html"
        };
        for (String page : pages) {
            String html = mvc.perform(get(page))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            org.junit.jupiter.api.Assertions.assertTrue(html.contains("FileSphere"), "Missing FileSphere branding in " + page);
            org.junit.jupiter.api.Assertions.assertFalse(html.toLowerCase().contains("cloudvault"), "Unexpected old brand in " + page);
        }

        String secJs = mvc.perform(get("/js/security-monitor.js")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.junit.jupiter.api.Assertions.assertFalse(secJs.contains("#67E8F9"),
                "security-monitor.js should not hardcode unreadable light-cyan link text on light surface");

        String landingHtml = mvc.perform(get("/index.html")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        org.junit.jupiter.api.Assertions.assertTrue(landingHtml.contains("Your Files. Your Space. Your Control."));
    }

    @Test
    void responsesIncludeHardenedSecurityHeaders() throws Exception {
        mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
    }
}
