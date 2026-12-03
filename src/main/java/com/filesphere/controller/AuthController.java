package com.filesphere.controller;

import com.filesphere.dto.AuthResponse;
import com.filesphere.dto.LoginRequest;
import com.filesphere.dto.RegisterRequest;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.AuthService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    // POST /api/auth/register
    // Body: { "name": "...", "email": "...", "password": "..." }
    // Auth required: No
    // Response: 201 Created + AuthResponse (includes a ready-to-use JWT)
    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(@Valid @RequestBody RegisterRequest request) {
        AuthResponse response = authService.register(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // POST /api/auth/login
    // Body: { "email": "...", "password": "..." }
    // Auth required: No
    // Response: 200 OK + AuthResponse
    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(@Valid @RequestBody LoginRequest request) {
        AuthResponse response = authService.login(request);
        return ResponseEntity.ok(response);
    }

    // GET /api/auth/me
    // Auth required: Yes (Authorization: Bearer <token>)
    // Response: the currently logged-in user's own details.
    // This endpoint is a great way to test that your JWT is working.
    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me(@AuthenticationPrincipal CustomUserDetails principal) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", principal.getUser().getId());
        body.put("name", principal.getUser().getName());
        body.put("email", principal.getUser().getEmail());
        body.put("role", principal.getUser().getRole());
        return ResponseEntity.ok(body);
    }

    // POST /api/auth/logout
    // Auth required: Yes
    // Response: simple confirmation message.
    //
    // IMPORTANT CONCEPT: with stateless JWT, the SERVER has no session to
    // destroy -- the token stays technically valid until it expires. Real
    // "logout" happens on the CLIENT by deleting the stored token
    // (see js/auth.js: clearSession()). We still record the activity here
    // for the audit log.
    @PostMapping("/logout")
    public ResponseEntity<Map<String, String>> logout(@AuthenticationPrincipal CustomUserDetails principal) {
        authService.logLogout(principal.getUser());
        return ResponseEntity.ok(Map.of("message", "Logged out. Please discard your token on the client."));
    }
}
