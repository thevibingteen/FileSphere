package com.filesphere;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Entry point of the FileSphere backend.
 */
@SpringBootApplication
@EnableScheduling
public class FileSphereApplication {

    public static void main(String[] args) {
        SpringApplication.run(FileSphereApplication.class, args);
    }
}
