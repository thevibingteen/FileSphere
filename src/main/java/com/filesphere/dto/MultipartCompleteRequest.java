package com.filesphere.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public class MultipartCompleteRequest {

    public static class CompletedPartDto {
        @NotNull(message = "partNumber is required")
        @Min(value = 1, message = "partNumber must be >= 1")
        private Integer partNumber;

        @NotBlank(message = "eTag is required")
        @JsonProperty("eTag")
        @JsonAlias({"etag", "ETag"})
        private String eTag;

        public Integer getPartNumber() {
            return partNumber;
        }

        public void setPartNumber(Integer partNumber) {
            this.partNumber = partNumber;
        }

        public String getETag() {
            return eTag;
        }

        public void setETag(String eTag) {
            this.eTag = eTag;
        }
    }

    @NotEmpty(message = "Completed parts list is required")
    @Valid
    private List<CompletedPartDto> parts;

    @Size(max = 64, message = "Expected checksum must be at most 64 characters")
    private String expectedChecksum;

    public List<CompletedPartDto> getParts() {
        return parts;
    }

    public void setParts(List<CompletedPartDto> parts) {
        this.parts = parts;
    }

    public String getExpectedChecksum() {
        return expectedChecksum;
    }

    public void setExpectedChecksum(String expectedChecksum) {
        this.expectedChecksum = expectedChecksum;
    }
}
