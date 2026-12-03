package com.filesphere.service;

import com.filesphere.entity.SecurityEventCategory;
import com.filesphere.security.CustomUserDetails;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Resolves and validates the server-side actor identity and publishes committed
 * file-operation telemetry signals without interrupting caller transactions.
 */
@Component
public class SecurityBehaviorEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(SecurityBehaviorEventPublisher.class);

    private final ApplicationEventPublisher eventPublisher;

    public SecurityBehaviorEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    public void publishFileAction(String eventKey,
                                  Long actorUserId,
                                  Long fileOwnerUserId,
                                  SecurityEventCategory category,
                                  Long resourceId,
                                  long sizeBytes,
                                  boolean backgroundJob) {
        SecurityBehaviorSignal signal = buildValidatedSignal(
                eventKey, actorUserId, fileOwnerUserId, category, resourceId, sizeBytes, backgroundJob);
        publishPreparedSignal(signal);
    }

    public SecurityBehaviorSignal buildValidatedSignal(String eventKey,
                                                       Long actorUserId,
                                                       Long fileOwnerUserId,
                                                       SecurityEventCategory category,
                                                       Long resourceId,
                                                       long sizeBytes,
                                                       boolean backgroundJob) {
        if (backgroundJob || eventKey == null || resourceId == null || category == null) {
            return null;
        }
        Long resolvedActorId = resolveServerSideActorId(actorUserId);
        if (resolvedActorId == null) {
            log.debug("Skipping security behavior signal {} because no actor identity was available", eventKey);
            return null;
        }
        long ownerId = fileOwnerUserId != null ? fileOwnerUserId : resolvedActorId;
        long safeSize = Math.max(0L, sizeBytes);
        return new SecurityBehaviorSignal(
                eventKey,
                resolvedActorId,
                ownerId,
                category,
                resourceId,
                safeSize,
                false);
    }

    public void publishPreparedSignal(SecurityBehaviorSignal signal) {
        if (signal == null || signal.backgroundJob()) {
            return;
        }
        try {
            eventPublisher.publishEvent(signal);
        } catch (RuntimeException ex) {
            log.warn("Failed to publish security behavior signal '{}' safely", signal.eventKey(), ex);
        }
    }

    /**
     * When running inside an authenticated HTTP request thread, prefers the JWT-verified
     * {@link CustomUserDetails#getId()} and prevents caller identity spoofing.
     * Async completion executors spawned from authenticated requests supply the pre-verified actor ID.
     */
    private Long resolveServerSideActorId(Long fallbackActorId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof CustomUserDetails principal) {
            if (fallbackActorId != null && !principal.getId().equals(fallbackActorId)) {
                log.warn("Actor mismatch between SecurityContext ({}) and service actor ({}); using SecurityContext identity",
                        principal.getId(), fallbackActorId);
            }
            return principal.getId();
        }
        return fallbackActorId;
    }
}
