package com.filesphere.entity;

/**
 * A user's role determines what they're allowed to do.
 * USER  -> can only manage their own files/folders.
 * ADMIN -> can additionally view system-wide stats (Phase 12+).
 *
 * We store this as a STRING in the database (see @Enumerated(EnumType.STRING)
 * on the User entity) instead of a number, so the "roles" table stays
 * human-readable if you ever open it directly in MySQL Workbench.
 */
public enum Role {
    USER,
    ADMIN
}
