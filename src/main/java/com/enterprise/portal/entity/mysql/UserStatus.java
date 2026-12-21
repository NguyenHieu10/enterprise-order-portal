package com.enterprise.portal.entity.mysql;

/**
 * Lifecycle status of an application user account persisted in {@code users.status}.
 */
public enum UserStatus {
    ACTIVE,
    LOCKED,
    DISABLED
}
