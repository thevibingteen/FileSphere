package com.filesphere.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

public class MultipartPartUrlsRequest {

    @NotEmpty(message = "At least one part number is required")
    @Size(max = 100, message = "Cannot request more than 100 part URLs at once")
    private List<Integer> partNumbers;

    public List<Integer> getPartNumbers() {
        return partNumbers;
    }

    public void setPartNumbers(List<Integer> partNumbers) {
        this.partNumbers = partNumbers;
    }
}
