package com.filesphere.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Registers ransomware detection properties and an injectable UTC {@link Clock}
 * for deterministic rolling-window evaluation across production and tests.
 */
@Configuration
@EnableConfigurationProperties({
        RansomwareDetectionProperties.class,
        ProtectionProperties.class,
        IntegrityProperties.class
})
public class SecurityDetectionConfig {

    @Bean
    @ConditionalOnMissingBean
    public Clock filesphereClock() {
        return Clock.systemUTC();
    }
}
