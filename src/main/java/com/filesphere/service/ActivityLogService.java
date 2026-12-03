package com.filesphere.service;

import com.filesphere.entity.ActivityAction;
import com.filesphere.entity.ActivityLog;
import com.filesphere.entity.User;
import com.filesphere.repository.ActivityLogRepository;
import org.springframework.stereotype.Service;

/**
 * Every feature (auth, files, folders, sharing...) needs to record what
 * happened in the activity_logs table. Instead of duplicating that
 * three-line insert everywhere, every service calls this one shared method.
 */
@Service
public class ActivityLogService {

    private final ActivityLogRepository activityLogRepository;

    public ActivityLogService(ActivityLogRepository activityLogRepository) {
        this.activityLogRepository = activityLogRepository;
    }

    public void log(User user, ActivityAction action, String description) {
        ActivityLog log = new ActivityLog();
        log.setUser(user);
        log.setAction(action);
        log.setDescription(description);
        activityLogRepository.save(log);
    }
}
