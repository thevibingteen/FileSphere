package com.filesphere.controller;

import com.filesphere.dto.ChangePasswordRequest;
import com.filesphere.dto.NameUpdateRequest;
import com.filesphere.dto.UserResponse;
import com.filesphere.security.CustomUserDetails;
import com.filesphere.service.UserService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/users")
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    // GET /api/users/me
    @GetMapping("/me")
    public ResponseEntity<UserResponse> me(@AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(userService.getProfile(principal.getId()));
    }

    // GET /api/users/lookup?email=teammate@example.com
    @GetMapping("/lookup")
    public ResponseEntity<Map<String, Object>> lookupRecipient(@RequestParam("email") String email,
                                                               @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(userService.lookupRecipientByEmail(principal.getId(), email));
    }

    // PUT /api/users/me   Body: { "name": "New Name" }
    @PutMapping("/me")
    public ResponseEntity<UserResponse> updateName(@Valid @RequestBody NameUpdateRequest request,
                                                     @AuthenticationPrincipal CustomUserDetails principal) {
        return ResponseEntity.ok(userService.updateName(principal.getId(), request.getName()));
    }

    // PUT /api/users/me/password   Body: { "currentPassword": "...", "newPassword": "..." }
    @PutMapping("/me/password")
    public ResponseEntity<Map<String, String>> changePassword(@Valid @RequestBody ChangePasswordRequest request,
                                                                 @AuthenticationPrincipal CustomUserDetails principal) {
        userService.changePassword(principal.getId(), request.getCurrentPassword(), request.getNewPassword());
        return ResponseEntity.ok(Map.of("message", "Password changed successfully."));
    }
}
