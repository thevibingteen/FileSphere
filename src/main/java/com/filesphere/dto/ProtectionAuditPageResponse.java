package com.filesphere.dto;

import java.util.List;

public class ProtectionAuditPageResponse {

    private Long accountId;
    private List<ProtectionAuditResponse> content;
    private int page;
    private int size;
    private long totalElements;
    private int totalPages;

    public Long getAccountId() {
        return accountId;
    }

    public void setAccountId(Long accountId) {
        this.accountId = accountId;
    }

    public List<ProtectionAuditResponse> getContent() {
        return content;
    }

    public void setContent(List<ProtectionAuditResponse> content) {
        this.content = content;
    }

    public int getPage() {
        return page;
    }

    public void setPage(int page) {
        this.page = page;
    }

    public int getSize() {
        return size;
    }

    public void setSize(int size) {
        this.size = size;
    }

    public long getTotalElements() {
        return totalElements;
    }

    public void setTotalElements(long totalElements) {
        this.totalElements = totalElements;
    }

    public int getTotalPages() {
        return totalPages;
    }

    public void setTotalPages(int totalPages) {
        this.totalPages = totalPages;
    }
}
