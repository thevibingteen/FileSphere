package com.filesphere.entity;

/**
 * Operations evaluated against an account's protective mode policy.
 */
public enum ProtectedOperation {
    MOVE_TO_TRASH,
    PERMANENT_DELETE,
    DELETE_FOLDER,
    BULK_DESTRUCTIVE_FOLDER_OP,
    UPLOAD_NEW_VERSION,
    NEW_FILE_UPLOAD
}
