package com.cloudvault;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * This is the entry point of the entire CloudVault backend.
 * When you run this class, Spring Boot starts an embedded web server (Tomcat)
 * on port 8080 and loads all our REST controllers, services, and configuration.
 */
@SpringBootApplication
public class CloudVaultApplication {

    public static void main(String[] args) {
        SpringApplication.run(CloudVaultApplication.class, args);
    }

}
