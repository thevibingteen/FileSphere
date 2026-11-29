package com.filesphere;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * This is the entry point of the entire FileSphere backend.
 * When you run this class, Spring Boot starts an embedded web server (Tomcat)
 * on port 8080 and loads all our REST controllers, services, and configuration.
 */
@SpringBootApplication
public class FileSphereApplication {

    public static void main(String[] args) {
        SpringApplication.run(FileSphereApplication.class, args);
    }

}
