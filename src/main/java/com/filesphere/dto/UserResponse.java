package com.filesphere.dto;

import com.filesphere.entity.User;

import java.time.LocalDateTime;

public class UserResponse {

    private Long id;
    private String name;
    private String email;
    private String role;
    private Long storageQuotaBytes;
    private LocalDateTime createdAt;

    public static UserResponse from(User user) {
        UserResponse dto = new UserResponse();
        dto.id = user.getId();
        dto.name = user.getName();
        dto.email = user.getEmail();
        dto.role = user.getRole().name();
        dto.storageQuotaBytes = user.getStorageQuotaBytes();
        dto.createdAt = user.getCreatedAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getEmail() {
        return email;
    }

    public String getRole() {
        return role;
    }

    public Long getStorageQuotaBytes() {
        return storageQuotaBytes;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
