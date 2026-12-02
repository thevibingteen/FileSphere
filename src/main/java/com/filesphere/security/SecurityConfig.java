package com.filesphere.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;

/**
 * This class is the central security rulebook for the whole application.
 *
 * Key decisions explained:
 *  - CSRF protection is disabled: CSRF attacks exploit browsers automatically
 *    attaching cookies to requests. We don't use cookies for authentication
 *    (we use a Bearer token the client attaches manually), so that attack
 *    doesn't apply here the same way it does to cookie/session-based apps.
 *  - SessionCreationPolicy.STATELESS: Spring Security will NEVER create an
 *    HttpSession. Every request must prove who it is via the JWT, every time.
 *  - BCryptPasswordEncoder: industry-standard password hashing with a
 *    built-in random "salt" per password, so two users with the same
 *    password get completely different hashes in the database.
 *  - Every *.html page is public. This looks wrong at first glance, but
 *    it's correct: the HTML/JS file itself contains no secrets, and a
 *    plain browser navigation to it sends no Authorization header at all
 *    -- if we required auth here, the page could never even load far
 *    enough to run its own "redirect to login if not signed in" script.
 *    The REAL protection is on the /api/** endpoints that page calls.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final CustomUserDetailsService userDetailsService;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter,
                           CustomUserDetailsService userDetailsService) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.userDetailsService = userDetailsService;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationProvider authenticationProvider() {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder());
        return provider;
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    /** Called when an unauthenticated request hits a protected endpoint -- returns clean JSON instead of an empty 401. */
    @Bean
    public AuthenticationEntryPoint authenticationEntryPoint() {
        return (request, response, authException) -> {
            response.setStatus(401);
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"status\":401,\"message\":\"Authentication required. Please log in.\"}");
        };
    }

    /** Called when a logged-in user is denied by a role check (e.g. @PreAuthorize) -- returns clean JSON instead of an empty 403. */
    @Bean
    public AccessDeniedHandler accessDeniedHandler() {
        return (request, response, accessDeniedException) -> {
            response.setStatus(403);
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"status\":403,\"message\":\"You do not have permission to perform this action.\"}");
        };
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .headers(headers -> headers
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                )
                .authorizeHttpRequests(auth -> auth
                        // Public: every static frontend page/asset. See the
                        // class-level comment above for why this is correct.
                        .requestMatchers(
                                "/", "/*.html", "/css/**", "/js/**", "/favicon.ico"
                        ).permitAll()
                        // Public: health check + auth endpoints (you can't
                        // log in if logging in requires already being logged in!)
                        .requestMatchers("/api/health", "/api/auth/register", "/api/auth/login").permitAll()
                        // Public: opening a share link needs no account --
                        // its security comes from the token itself, checked
                        // for expiry/revocation on every open (see ShareController).
                        .requestMatchers("/api/shared/links/**").permitAll()
                        // Everything else requires a valid JWT
                        .anyRequest().authenticated()
                )
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authenticationProvider(authenticationProvider())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint())
                        .accessDeniedHandler(accessDeniedHandler())
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
