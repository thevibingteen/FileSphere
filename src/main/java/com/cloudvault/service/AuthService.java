package com.cloudvault.service;

import com.cloudvault.dto.AuthResponse;
import com.cloudvault.dto.LoginRequest;
import com.cloudvault.dto.RegisterRequest;
import com.cloudvault.entity.ActivityAction;
import com.cloudvault.entity.Role;
import com.cloudvault.entity.User;
import com.cloudvault.exception.EmailAlreadyExistsException;
import com.cloudvault.repository.UserRepository;
import com.cloudvault.security.JwtUtil;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtUtil jwtUtil;
    private final ActivityLogService activityLogService;

    public AuthService(UserRepository userRepository,
                        PasswordEncoder passwordEncoder,
                        AuthenticationManager authenticationManager,
                        JwtUtil jwtUtil,
                        ActivityLogService activityLogService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.authenticationManager = authenticationManager;
        this.jwtUtil = jwtUtil;
        this.activityLogService = activityLogService;
    }

    public AuthResponse register(RegisterRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();

        if (userRepository.existsByEmail(normalizedEmail)) {
            throw new EmailAlreadyExistsException("An account with this email already exists.");
        }

        User user = new User();
        user.setName(request.getName().trim());
        user.setEmail(normalizedEmail);
        // NEVER store request.getPassword() directly -- always hash it first.
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setRole(Role.USER);

        User saved = userRepository.save(user);
        activityLogService.log(saved, ActivityAction.REGISTER, "Account created");

        String token = jwtUtil.generateToken(saved.getEmail(), saved.getId(), saved.getRole().name());
        return new AuthResponse(token, saved.getId(), saved.getName(), saved.getEmail(), saved.getRole().name());
    }

    public AuthResponse login(LoginRequest request) {
        String normalizedEmail = request.getEmail().trim().toLowerCase();

        // This line does the actual password check. Internally, Spring
        // Security calls our CustomUserDetailsService to load the user,
        // then compares the given password against the stored BCrypt hash.
        // It throws BadCredentialsException automatically if they don't match.
        authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(normalizedEmail, request.getPassword())
        );

        User user = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new BadCredentialsException("Invalid email or password"));

        activityLogService.log(user, ActivityAction.LOGIN, "User logged in");

        String token = jwtUtil.generateToken(user.getEmail(), user.getId(), user.getRole().name());
        return new AuthResponse(token, user.getId(), user.getName(), user.getEmail(), user.getRole().name());
    }

    public void logLogout(User user) {
        activityLogService.log(user, ActivityAction.LOGOUT, "User logged out");
    }
}
