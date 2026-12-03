package com.filesphere.entity;

/**
 * Rule categories triggered when evaluating user file behaviour inside a monitoring window.
 */
public enum RansomwareRuleCategory {
    MASS_DELETION,
    RAPID_MODIFICATION,
    UNUSUAL_UPLOAD_BURST,
    COMBINED_SUSPICIOUS_BEHAVIOUR
}
