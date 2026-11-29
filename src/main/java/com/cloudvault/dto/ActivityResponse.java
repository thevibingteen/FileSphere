package com.cloudvault.dto;

import com.cloudvault.entity.ActivityLog;

import java.time.LocalDateTime;

public class ActivityResponse {

    private Long id;
    private String action;
    private String description;
    private LocalDateTime createdAt;

    public static ActivityResponse from(ActivityLog log) {
        ActivityResponse dto = new ActivityResponse();
        dto.id = log.getId();
        dto.action = log.getAction().name();
        dto.description = log.getDescription();
        dto.createdAt = log.getCreatedAt();
        return dto;
    }

    public Long getId() {
        return id;
    }

    public String getAction() {
        return action;
    }

    public String getDescription() {
        return description;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
