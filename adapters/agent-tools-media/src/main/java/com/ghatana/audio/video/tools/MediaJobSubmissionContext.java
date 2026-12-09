/*
 * Copyright (c) 2026 Ghatana Inc.
 * All rights reserved.
 */
package com.ghatana.audio.video.tools;

import java.util.Objects;

/**
 * Per-invocation authority supplied by a trusted host for Shared workload delegation.
 * The workspace is host-selected, and the bearer is the verified invoking user's credential.
 * This value is ephemeral and must never be stored in a job, ledger, or log.
 */
public final class MediaJobSubmissionContext {
    private final String workspaceId;
    private final String userBearerToken;

    public MediaJobSubmissionContext(String workspaceId, String userBearerToken) {
        this.workspaceId = required(workspaceId, "workspaceId", 128);
        this.userBearerToken = required(userBearerToken, "userBearerToken", 16_384);
        if (this.userBearerToken.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("userBearerToken contains control characters");
        }
    }

    public String workspaceId() { return workspaceId; }

    /** Returns the credential only for the immediate authenticated submission call. */
    public String userBearerToken() { return userBearerToken; }

    @Override
    public String toString() {
        return "MediaJobSubmissionContext[workspaceId=<redacted>, userBearerToken=<redacted>]";
    }

    private static String required(String value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || !value.equals(value.strip()) || value.length() > maxLength) {
            throw new IllegalArgumentException(name + " is invalid");
        }
        return value;
    }
}
