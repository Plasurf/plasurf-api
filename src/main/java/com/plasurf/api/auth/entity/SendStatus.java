package com.plasurf.api.auth.entity;

/** email_verifications.send_status. 근거: plasurf-docs design/data-model.md email_verifications */
public enum SendStatus {
    PENDING,
    ACCEPTED,
    FAILED,
    UNKNOWN
}
