package com.filesphere.entity;

/**
 * Every trackable action in the system, used by ActivityLog.
 * Keeping this as an enum (instead of free-text strings) means the
 * Activity dashboard can filter/group reliably later.
 */
public enum ActivityAction {
    REGISTER,
    LOGIN,
    LOGOUT,
    UPLOAD,
    DOWNLOAD,
    DELETE,
    RESTORE,
    PERMANENT_DELETE,
    SHARE,
    UNSHARE,
    FOLDER_CREATE,
    FOLDER_RENAME,
    FOLDER_DELETE,
    FILE_RENAME,
    FILE_MOVE,
    VERSION_RESTORE,
    PASSWORD_CHANGE,
    INTEGRITY_VERIFIED,
    INTEGRITY_CORRUPTION_DETECTED,
    CHECKPOINT_CREATED,
    RECOVERY_RESTORE,
    BASELINE_ESTABLISHED
}
