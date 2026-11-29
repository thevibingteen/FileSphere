package com.cloudvault.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * This filter runs ONCE for every single incoming HTTP request, BEFORE it
 * reaches any controller. Its job:
 *   1. Look for an "Authorization: Bearer <token>" header.
 *   2. If present and valid, tell Spring Security "this request is from
 *      user X" by populating the SecurityContext.
 *   3. If missing/invalid, do nothing here -- Spring Security's own rules
 *      (see SecurityConfig) will then reject the request with 401/403
 *      if the endpoint requires authentication.
 *
 * We never throw an exception directly in this filter for a bad token;
 * we simply leave the user "unauthenticated" and let the normal security
 * rules decide what happens next. This keeps error handling consistent.
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtUtil jwtUtil;
    private final CustomUserDetailsService userDetailsService;

    public JwtAuthenticationFilter(JwtUtil jwtUtil, CustomUserDetailsService userDetailsService) {
        this.jwtUtil = jwtUtil;
        this.userDetailsService = userDetailsService;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                     @NonNull HttpServletResponse response,
                                     @NonNull FilterChain filterChain) throws ServletException, IOException {

        String authHeader = request.getHeader("Authorization");
        String token = null;
        String email = null;

        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            token = authHeader.substring(7);
            try {
                email = jwtUtil.extractEmail(token);
            } catch (Exception ex) {
                // Malformed, tampered, or expired token -- treat as anonymous.
                // We deliberately don't log the raw token itself for security.
            }
        }

        // Only attempt authentication if we found an email AND the user
        // isn't already authenticated for this request.
        if (email != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            try {
                UserDetails userDetails = userDetailsService.loadUserByUsername(email);

                if (jwtUtil.validateToken(token, userDetails)) {
                    UsernamePasswordAuthenticationToken authToken =
                            new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());
                    authToken.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    SecurityContextHolder.getContext().setAuthentication(authToken);
                }
            } catch (Exception ex) {
                // e.g. the account was deleted after the token was issued.
                // Stay anonymous; the security rules will answer with 401.
            }
        }

        filterChain.doFilter(request, response);
    }
}
