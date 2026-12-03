package com.filesphere.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

public class MultipartPartConfirmRequest {

    @NotBlank(message = "eTag is required")
    @JsonProperty("eTag")
    @JsonAlias({"etag", "ETag"})
    private String eTag;

    @Min(value = 1, message = "sizeBytes must be greater than zero")
    private Long sizeBytes;

    public String getETag() {
        return eTag;
    }

    public void setETag(String eTag) {
        this.eTag = eTag;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }
}
