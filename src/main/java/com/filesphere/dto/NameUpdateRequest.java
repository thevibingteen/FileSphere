package com.filesphere.dto;

import jakarta.validation.constraints.NotBlank;

/** Used for both "rename folder" and "rename file" -- both just need a new name. */
public class NameUpdateRequest {

    @NotBlank(message = "Name is required")
    private String name;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }
}
