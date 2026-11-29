package com.cloudvault.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * This is the JSON shape the client must send to POST /api/auth/register:
 * { "name": "...", "email": "...", "password": "..." }
 *
 * The annotations below are enforced automatically by Spring when the
 * controller method is annotated with @Valid -- if validation fails,
 * Spring throws MethodArgumentNotValidException, which our
 * GlobalExceptionHandler turns into a clean 400 response.
 */
public class RegisterRequest {

    @NotBlank(message = "Name is required")
    private String name;

    @NotBlank(message = "Email is required")
    @Email(message = "Email must be a valid email address")
    private String email;

    @NotBlank(message = "Password is required")
    @Size(min = 8, message = "Password must be at least 8 characters long")
    private String password;

    public RegisterRequest() {
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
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
