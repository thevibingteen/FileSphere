package com.filesphere.dto;

import java.util.List;

public class MultipartPartUrlsResponse {

    public record PartUrl(int partNumber, String url) {
    }

    private String sessionId;
    private long expiresInSeconds;
    private List<PartUrl> urls;

    public MultipartPartUrlsResponse(String sessionId, long expiresInSeconds, List<PartUrl> urls) {
        this.sessionId = sessionId;
        this.expiresInSeconds = expiresInSeconds;
        this.urls = urls;
    }

    public String getSessionId() {
        return sessionId;
    }

    public long getExpiresInSeconds() {
        return expiresInSeconds;
    }

    public List<PartUrl> getUrls() {
        return urls;
    }
}
