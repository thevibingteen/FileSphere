package com.filesphere.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * JSON shape for POST /api/auth/login:
 * { "email": "...", "password": "..." }
 */
public class LoginRequest {

    @NotBlank(message = "Email is required")
    private String email;

    @NotBlank(message = "Password is required")
    private String password;

    public LoginRequest() {
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }
}
