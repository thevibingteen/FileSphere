package com.filesphere.service;

import com.filesphere.dto.UserResponse;
import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.User;
import com.filesphere.exception.InvalidRequestException;
import com.filesphere.exception.ResourceNotFoundException;
import com.filesphere.repository.UserRepository;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@Service
public class UserService {

    private static final Pattern SIMPLE_EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final ActivityLogService activityLogService;

    public UserService(UserRepository userRepository,
                        PasswordEncoder passwordEncoder,
                        ActivityLogService activityLogService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.activityLogService = activityLogService;
    }

    @Transactional(readOnly = true)
    public UserResponse getProfile(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        return UserResponse.from(user);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> lookupRecipientByEmail(Long requestingUserId, String rawEmail) {
        if (rawEmail == null || rawEmail.isBlank()) {
            throw new InvalidRequestException("Recipient email is required.");
        }
        String normalizedEmail = rawEmail.trim().toLowerCase();
        if (!SIMPLE_EMAIL.matcher(normalizedEmail).matches()) {
            throw new InvalidRequestException("Recipient email must be a valid email address.");
        }

        Optional<User> targetOpt = userRepository.findByEmail(normalizedEmail);
        Map<String, Object> result = new LinkedHashMap<>();
        if (targetOpt.isEmpty()) {
            result.put("exists", false);
            result.put("selfShare", false);
            result.put("email", normalizedEmail);
            result.put("message", "No FileSphere account found with that email.");
            return result;
        }

        User target = targetOpt.get();
        boolean selfShare = target.getId().equals(requestingUserId);
        result.put("exists", true);
        result.put("selfShare", selfShare);
        result.put("name", target.getName());
        result.put("email", target.getEmail());
        if (selfShare) {
            result.put("message", "You cannot share a file with yourself.");
        }
        return result;
    }

    @Transactional
    public UserResponse updateName(Long userId, String newName) {
        if (newName == null || newName.trim().isBlank()) {
            throw new InvalidRequestException("Name cannot be blank.");
        }
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        user.setName(newName.trim());
        User saved = userRepository.save(user);
        return UserResponse.from(saved);
    }

    @Transactional
    public void changePassword(Long userId, String currentPassword, String newPassword) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        // Must prove you know the CURRENT password before setting a new
        // one -- otherwise anyone who steals a still-valid JWT (e.g. from
        // an unlocked laptop) could lock the real owner out permanently.
        if (!passwordEncoder.matches(currentPassword, user.getPassword())) {
            throw new BadCredentialsException("Current password is incorrect.");
        }

        user.setPassword(passwordEncoder.encode(newPassword));
        userRepository.save(user);

        activityLogService.log(user, ActivityAction.PASSWORD_CHANGE, "Password changed");
    }
}
