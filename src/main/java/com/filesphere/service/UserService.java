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

@Service
public class UserService {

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
