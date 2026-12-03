package com.ghatana.media.runtime.internal;

/** Media-internal readiness contract for a durable policy audit sink. */
public interface MediaPolicyAuditSinkHealth {
    /** True only when the required migration and policy audit table are queryable. */
    boolean auditReady();
}
