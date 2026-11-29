package com.cloudvault.entity;

/**
 * What a person a file was shared with is allowed to do.
 * VIEWER -> can only view/download.
 * EDITOR -> can also upload a new version of the file.
 */
public enum SharePermission {
    VIEWER,
    EDITOR
}
