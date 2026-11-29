package com.cloudvault.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * This is our very first REST API endpoint.
 * Its only job right now is to prove that:
 *   1. The Spring Boot server started successfully.
 *   2. It can respond to HTTP requests.
 *
 * @RestController tells Spring: "methods in this class return data (JSON),
 * not HTML page names."
 *
 * @RequestMapping("/api") means every endpoint in this class starts with /api
 * so the full URL for the method below is: GET http://localhost:8080/api/health
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "UP");
        response.put("service", "CloudVault");
        response.put("message", "CloudVault backend is running successfully!");
        response.put("timestamp", LocalDateTime.now());
        return response;
    }

}
