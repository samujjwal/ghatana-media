package com.ghatana.media.provider.aws;

import tools.jackson.databind.ObjectMapper;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaAttemptId;
import com.ghatana.media.runtime.MediaLifecycleEvent;
import com.ghatana.media.runtime.MediaLifecycleEventIntent;
import com.ghatana.media.runtime.MediaLifecycleIdentifierRedactor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;

/** Writes one immutable Media lifecycle intent on the caller's transaction. */
final class PostgresqlMediaLifecycleOutboxWriter {
    private static final String NATIVE_FAMILY = "media.lifecycle.v1";
    private static final java.util.Set<String> NATIVE_AGGREGATE_TYPES = java.util.Set.of(
            "processing-job", "job", "upload", "artifact", "stream-session", "stream");
    private static final java.util.Set<String> NATIVE_EVENT_TYPES = java.util.Set.of(
            "media.upload.started", "media.artifact.completed", "media.job.accepted",
            "media.job.cancelled", "media.job.cancel_requested", "media.stream.opened",
            "media.stream.closed", "media.job.completed", "media.job.failed");

    private PostgresqlMediaLifecycleOutboxWriter() { }

    static void insert(Connection connection, ObjectMapper mapper, MediaLifecycleEvent event)
            throws SQLException {
        insert(connection, mapper, event, null);
    }

    static void insert(Connection connection, ObjectMapper mapper, MediaLifecycleEvent event,
                       MediaLifecycleIdentifierRedactor redactor) throws SQLException {
        insert(connection, mapper, event, redactor, 0);
    }

    static void insert(Connection connection, ObjectMapper mapper, MediaLifecycleEvent event,
                       MediaLifecycleIdentifierRedactor redactor, int expectedAttemptNumber) throws SQLException {
        insert(connection, mapper, event, redactor, expectedAttemptNumber, null);
    }

    static void insert(Connection connection, ObjectMapper mapper, MediaLifecycleEvent event,
                       MediaLifecycleIdentifierRedactor redactor, int expectedAttemptNumber,
                       String workspaceId) throws SQLException {
        event = bindTerminalOrigin(connection, mapper, event, expectedAttemptNumber);
        String persistedWorkspaceId = sourceWorkspace(connection, event.tenantId(), event.eventType(),
                event.aggregateType(), event.aggregateId(), workspaceId);
        insert(connection, mapper, event.eventId(), event.eventType(), event.tenantId(), event.aggregateType(),
                event.aggregateId(), event.aggregateVersion(), event.classification(), event.occurredAt(),
                json(mapper, event), redactor, persistedWorkspaceId);
    }

    private static MediaLifecycleEvent bindTerminalOrigin(
            Connection connection, ObjectMapper mapper, MediaLifecycleEvent event, int expectedAttemptNumber)
            throws SQLException {
        String originType = switch (event.eventType()) {
            case "media.job.completed", "media.job.failed" -> "media.job.accepted";
            case "media.job.cancelled" -> "media.job.cancel_requested";
            default -> null;
        };
        if (originType == null) return event;
        if (expectedAttemptNumber < 0 || !("job".equals(event.aggregateType())
                || "processing-job".equals(event.aggregateType()))) {
            throw new SQLException("terminal P1 lifecycle envelope has an unsupported aggregate identity");
        }
        PersistedTerminalJob job = persistedTerminalJob(connection, event);
        String expectedState = switch (event.eventType()) {
            case "media.job.completed" -> "COMPLETED";
            case "media.job.failed" -> "FAILED";
            case "media.job.cancelled" -> "CANCELLED";
            default -> throw new SQLException("unsupported terminal Media lifecycle event type");
        };
        if (!expectedState.equals(job.status()) || job.completedAt() == null) {
            throw new SQLException("terminal P1 lifecycle event does not match persisted terminal job state");
        }

        MediaLifecycleEvent origin = findOrigin(connection, mapper, event.tenantId(), originType,
                "processing-job", event.aggregateId(), true);
        if (!origin.tenantId().equals(job.tenantId()) || !origin.aggregateId().equals(job.jobId())
                || !origin.aggregateType().equals("processing-job")
                || !origin.principalId().equals(job.principalId())) {
            throw new SQLException("terminal P1 lifecycle origin does not match the persisted job");
        }
        PersistedAttempt attempt = latestTerminalAttempt(
                connection, job.tenantId(), job.jobId(), expectedAttemptNumber, event.eventType(), job.failureCode());

        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("jobId", job.jobId());
        if (attempt != null) payload.put("attemptId", MediaAttemptId.fromPersistedKey(
                job.tenantId(), job.jobId(), attempt.attemptNumber()));
        switch (event.eventType()) {
            case "media.job.completed" -> {
                payload.put("jobState", job.status());
                java.util.List<String> outputRefs = persistedOutputRefs(
                        connection, job.tenantId(), job.jobId(), attempt);
                payload.put("outputVersionRefs", outputRefs);
                if ("TRANSCODE".equals(job.jobType())) {
                    payload.put("transcodeResult", persistedTranscodeResult(mapper, job, outputRefs,
                            MediaAttemptId.fromPersistedKey(job.tenantId(), job.jobId(), attempt.attemptNumber())));
                }
            }
            case "media.job.failed" -> {
                if (job.failureCode() == null || !job.failureCode().matches("^[A-Z][A-Z0-9_]{0,127}$")) {
                    throw new SQLException("failed P1 lifecycle event has no canonical persisted failure code");
                }
                payload.put("jobState", job.status());
                payload.put("failureCode", job.failureCode());
            }
            case "media.job.cancelled" -> {
                if (!"CANCELLED".equals(job.failureCode()) || !confirmedCancellation(mapper, job.resultJson())) {
                    throw new SQLException("cancelled P1 lifecycle event lacks a persisted confirmed cancellation");
                }
                payload.put("cancellationDisposition", "CONFIRMED_CANCELLED");
            }
            default -> throw new SQLException("unsupported terminal Media lifecycle event type");
        }
        return new MediaLifecycleEvent(event.eventId(), event.eventType(), job.tenantId(), origin.principalId(),
                origin.correlationId(), origin.eventId(), origin.aggregateType(), job.jobId(), job.version(),
                origin.classification(), java.time.Instant.ofEpochMilli(job.completedAt()), payload);
    }

    private static PersistedTerminalJob persistedTerminalJob(Connection connection, MediaLifecycleEvent event)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT principal_id,job_type,status,failure_code,version,completed_at,result_json "
                        + "FROM media_processing_jobs WHERE tenant_id=? AND job_id=? FOR UPDATE")) {
            query.setString(1, event.tenantId());
            query.setString(2, event.aggregateId());
            try (java.sql.ResultSet row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("terminal P1 lifecycle job does not exist");
                long completedAt = row.getLong("completed_at");
                Long completed = row.wasNull() ? null : completedAt;
                PersistedTerminalJob result = new PersistedTerminalJob(event.tenantId(), event.aggregateId(),
                        row.getString("principal_id"), row.getString("job_type"), row.getString("status"),
                        row.getString("failure_code"), row.getLong("version"), completed,
                        row.getString("result_json"));
                if (row.next() || result.version() != event.aggregateVersion()) {
                    throw new SQLException("terminal P1 lifecycle job identity/version is ambiguous");
                }
                return result;
            }
        }
    }

    private static PersistedAttempt latestTerminalAttempt(
            Connection connection, String tenantId, String jobId, int expectedAttemptNumber,
            String eventType, String failureCode) throws SQLException {
        java.util.List<PersistedAttempt> attempts = new java.util.ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT attempt_number,state,outputs_recorded FROM media_processing_attempts "
                        + "WHERE tenant_id=? AND job_id=? ORDER BY attempt_number DESC FOR UPDATE")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (java.sql.ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    attempts.add(new PersistedAttempt(rows.getInt("attempt_number"), rows.getString("state"),
                            rows.getBoolean("outputs_recorded")));
                }
            }
        }
        if (attempts.isEmpty()) {
            if ("media.job.completed".equals(eventType)) {
                throw new SQLException("completed P1 lifecycle event requires a persisted attempt");
            }
            if (hasLegacyAttemptHistory(connection, tenantId, jobId)) {
                throw new SQLException(
                        "terminal P1 lifecycle event cannot assert no attempt while legacy V011 attempt history exists");
            }
            return null;
        }
        PersistedAttempt latest = attempts.getFirst();
        if (expectedAttemptNumber > 0 && latest.attemptNumber() != expectedAttemptNumber) {
            throw new SQLException("terminal P1 lifecycle attempt does not match the finalizer attempt key");
        }
        for (int index = 1; index < attempts.size(); index++) {
            String priorState = attempts.get(index).state();
            if (!("FAILED".equals(priorState) || "NO_EFFECT_PROVEN".equals(priorState))) {
                throw new SQLException("terminal P1 lifecycle attempt history is ambiguous");
            }
        }
        boolean validState = switch (eventType) {
            case "media.job.completed" -> "SUCCEEDED".equals(latest.state()) && latest.outputsRecorded();
            case "media.job.failed" -> "FAILED".equals(latest.state()) || "NO_EFFECT_PROVEN".equals(latest.state())
                    || (providerSuccessFinalizationFailure(failureCode) && "SUCCEEDED".equals(latest.state()));
            case "media.job.cancelled" -> "NO_EFFECT_PROVEN".equals(latest.state());
            default -> false;
        };
        if (!validState || (!"media.job.completed".equals(eventType) && latest.outputsRecorded())) {
            throw new SQLException("terminal P1 lifecycle attempt state is inconsistent with the persisted job");
        }
        return latest;
    }

    private static boolean providerSuccessFinalizationFailure(String failureCode) {
        return java.util.Set.of("RESULT_GOVERNANCE_FAILED", "TTS_OUTPUT_REGISTRATION_FAILED",
                "DELIVERY_PACKAGE_REGISTRATION_FAILED").contains(failureCode);
    }

    private static boolean hasLegacyAttemptHistory(Connection connection, String tenantId, String jobId)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT attempt_number FROM media_processing_job_attempts WHERE tenant_id=? AND job_id=? "
                        + "ORDER BY attempt_number DESC LIMIT 1 FOR UPDATE")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            try (java.sql.ResultSet row = query.executeQuery()) {
                return row.next();
            }
        }
    }

    private static java.util.List<String> persistedOutputRefs(
            Connection connection, String tenantId, String jobId, PersistedAttempt attempt) throws SQLException {
        if (attempt == null || !attempt.outputsRecorded()) {
            throw new SQLException("completed P1 lifecycle output manifest was not explicitly recorded");
        }
        java.util.List<String> outputs = new java.util.ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT artifact_id,artifact_version_id FROM media_processing_attempt_outputs WHERE tenant_id=? "
                        + "AND job_id=? AND attempt_number=?")) {
            query.setString(1, tenantId);
            query.setString(2, jobId);
            query.setInt(3, attempt.attemptNumber());
            try (java.sql.ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    outputs.add(new MediaArtifactVersionReference(
                            rows.getString("artifact_id"), rows.getString("artifact_version_id")).canonicalRef());
                    if (outputs.size() > 64) throw new SQLException("completed P1 lifecycle output manifest exceeds its bound");
                }
            }
        }
        outputs.sort(String::compareTo);
        return java.util.List.copyOf(outputs);
    }

    private static java.util.Map<String, Object> persistedTranscodeResult(
            ObjectMapper mapper, PersistedTerminalJob job, java.util.List<String> outputRefs,
            String attemptId) throws SQLException {
        try {
            @SuppressWarnings("unchecked") java.util.Map<String, Object> terminalResult =
                    mapper.readValue(job.resultJson(), java.util.Map.class);
            Object raw = terminalResult.get("transcodeResult");
            if (!(raw instanceof java.util.Map<?, ?> transcode)
                    || !transcode.keySet().equals(java.util.Set.of("operationRef", "artifactType", "result"))
                    || !"media.deliver.transcode".equals(transcode.get("operationRef"))) {
                throw new SQLException("TRANSCODE-v1 completion has no persisted typed result");
            }
            Object rawResult = transcode.get("result");
            if (!(rawResult instanceof java.util.Map<?, ?> result)) {
                throw new SQLException("TRANSCODE-v1 result has no typed variant");
            }
            String artifactType = transcode.get("artifactType") instanceof String text ? text : "";
            if ("DELIVERY_PACKAGE".equals(artifactType)) {
                if (outputRefs.size() != 1
                        || !result.keySet().equals(java.util.Set.of("kind", "artifactVersionRef"))
                        || !"DELIVERY_PACKAGE".equals(result.get("kind"))
                        || !outputRefs.getFirst().equals(result.get("artifactVersionRef"))) {
                    throw new SQLException("TRANSCODE-v1 package result does not match its exact artifact manifest");
                }
                return java.util.Map.of("operationRef", "media.deliver.transcode", "artifactType", artifactType,
                        "result", java.util.Map.of("kind", "DELIVERY_PACKAGE",
                                "artifactVersionRef", outputRefs.getFirst()));
            }
            String expectedReference = "media-transcode-no-package:v1:" + attemptId;
            if ("EXPLICIT_DELIVERY_OUTCOME".equals(artifactType)) {
                if (!outputRefs.isEmpty()
                        || !result.keySet().equals(java.util.Set.of("kind", "reference", "disposition"))
                        || !"EXPLICIT_DELIVERY_OUTCOME".equals(result.get("kind"))
                        || !expectedReference.equals(result.get("reference"))
                        || !"NO_RECONSTRUCTION_OR_INFERENCE".equals(result.get("disposition"))) {
                    throw new SQLException("TRANSCODE-v1 no-package result does not match its exact empty attempt manifest");
                }
                return java.util.Map.of("operationRef", "media.deliver.transcode", "artifactType", artifactType,
                        "result", java.util.Map.of("kind", "EXPLICIT_DELIVERY_OUTCOME",
                                "reference", expectedReference, "disposition", "NO_RECONSTRUCTION_OR_INFERENCE"));
            }
            throw new SQLException("TRANSCODE-v1 result has an unknown typed variant");
        } catch (SQLException invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw new SQLException("persisted TRANSCODE-v1 result is invalid", invalid);
        }
    }

    private static boolean confirmedCancellation(ObjectMapper mapper, String resultJson) throws SQLException {
        try {
            @SuppressWarnings("unchecked") java.util.Map<String, Object> result = mapper.readValue(resultJson, java.util.Map.class);
            Object requestValue = result.get("cancellationRequest");
            if (!(requestValue instanceof java.util.Map<?, ?> request)) return false;
            return "media.operation-slice.cancel-job".equals(request.get("operationRef"))
                    && request.get("requestId") instanceof String requestId && !requestId.isBlank()
                    && request.get("requestFingerprint") instanceof String fingerprint
                    && fingerprint.matches("[0-9a-f]{64}")
                    && "CANCELLED".equals(request.get("state"));
        } catch (Exception invalid) {
            throw new SQLException("terminal P1 lifecycle cancellation result is invalid", invalid);
        }
    }

    private record PersistedTerminalJob(
            String tenantId, String jobId, String principalId, String jobType, String status, String failureCode,
            long version, Long completedAt, String resultJson) { }

    private record PersistedAttempt(int attemptNumber, String state, boolean outputsRecorded) { }

    static void insertIntent(Connection connection, ObjectMapper mapper, MediaLifecycleEventIntent event)
            throws SQLException {
        insertIntent(connection, mapper, event, null);
    }

    static void insertIntent(Connection connection, ObjectMapper mapper, MediaLifecycleEventIntent event,
                             MediaLifecycleIdentifierRedactor redactor) throws SQLException {
        insertIntent(connection, mapper, event, redactor, null);
    }

    static void insertIntent(Connection connection, ObjectMapper mapper, MediaLifecycleEventIntent event,
                             MediaLifecycleIdentifierRedactor redactor, String workspaceId) throws SQLException {
        String persistedWorkspaceId = sourceWorkspace(connection, event.tenantId(), event.eventType(),
                event.aggregateType(), event.aggregateId(), workspaceId);
        insert(connection, mapper, event.eventId(), event.eventType(), event.tenantId(), event.aggregateType(),
                event.aggregateId(), event.aggregateVersion(), event.dataClassification(), event.occurredAt(),
                json(mapper, event.toPayload()), redactor, persistedWorkspaceId);
    }

    /** Reads the committed origin envelope inside the caller's owning transition transaction. */
    static MediaLifecycleEvent findOrigin(
            Connection connection, ObjectMapper mapper, String tenantId, String eventType,
            String aggregateType, String aggregateId) throws SQLException {
        return findOrigin(connection, mapper, tenantId, eventType, aggregateType, aggregateId, false);
    }

    private static MediaLifecycleEvent findOrigin(
            Connection connection, ObjectMapper mapper, String tenantId, String eventType,
            String aggregateType, String aggregateId, boolean requireUnique) throws SQLException {
        // Read the terminal origin and prove uniqueness in the same statement snapshot.
        // Other callers still need the earliest envelope, even when there are multiple versions.
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT payload_json FROM media_processing_lifecycle_outbox WHERE tenant_id=? "
                        + "AND event_type=? AND aggregate_type=? AND aggregate_id=? "
                        + (requireUnique ? "LIMIT 2" : "ORDER BY aggregate_version LIMIT 1"))) {
            query.setString(1, tenantId);
            query.setString(2, eventType);
            query.setString(3, aggregateType);
            query.setString(4, aggregateId);
            try (java.sql.ResultSet row = query.executeQuery()) {
                if (!row.next()) {
                    if (requireUnique) throw new SQLException("terminal P1 lifecycle origin is missing or ambiguous");
                    return null;
                }
                String stored = row.getString(1);
                if (requireUnique && row.next()) {
                    throw new SQLException("terminal P1 lifecycle origin is missing or ambiguous");
                }
                try {
                    @SuppressWarnings("unchecked") java.util.Map<String, Object> envelope =
                            mapper.readValue(stored, java.util.Map.class);
                    if (envelope.containsKey("eventVersion")) {
                        Object payload = envelope.get("payload");
                        if (!(payload instanceof java.util.Map<?, ?> attributes)) {
                            throw new SQLException("native lifecycle origin has no payload object");
                        }
                        return new MediaLifecycleEvent(
                                text(envelope, "eventId"), text(envelope, "eventType"), text(envelope, "tenantId"),
                                text(envelope, "principalRef"), text(envelope, "correlationId"),
                                optionalText(envelope, "causationId"), text(envelope, "aggregateType"),
                                text(envelope, "aggregateId"), number(envelope, "aggregateVersion"),
                                text(envelope, "dataClassification"),
                                java.time.Instant.parse(text(envelope, "occurredAt")), stringMap(attributes));
                    }
                    return mapper.readValue(stored, MediaLifecycleEvent.class);
                } catch (SQLException invalid) {
                    throw invalid;
                } catch (Exception invalid) {
                    throw new SQLException("native lifecycle origin envelope is invalid", invalid);
                }
            }
        }
    }

    private static String text(java.util.Map<String, Object> envelope, String key) throws SQLException {
        Object value = envelope.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new SQLException("native lifecycle origin is missing " + key);
        }
        return text;
    }

    private static String optionalText(java.util.Map<String, Object> envelope, String key) {
        Object value = envelope.get(key);
        return value instanceof String text ? text : "";
    }

    private static long number(java.util.Map<String, Object> envelope, String key) throws SQLException {
        Object value = envelope.get(key);
        if (value instanceof Number number) return number.longValue();
        throw new SQLException("native lifecycle origin is missing " + key);
    }

    private static java.util.Map<String, Object> stringMap(java.util.Map<?, ?> map) throws SQLException {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new SQLException("native lifecycle origin payload key is invalid");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static void insert(
            Connection connection, ObjectMapper mapper, String eventId, String eventType, String tenantId,
            String aggregateType, String aggregateId, long aggregateVersion, String classification,
            java.time.Instant occurredAt, String payload, MediaLifecycleIdentifierRedactor redactor) throws SQLException {
        insert(connection, mapper, eventId, eventType, tenantId, aggregateType, aggregateId, aggregateVersion,
                classification, occurredAt, payload, redactor, null);
    }

    private static void insert(
            Connection connection, ObjectMapper mapper, String eventId, String eventType, String tenantId,
            String aggregateType, String aggregateId, long aggregateVersion, String classification,
            java.time.Instant occurredAt, String payload, MediaLifecycleIdentifierRedactor redactor,
            String workspaceId) throws SQLException {
        if (NATIVE_EVENT_TYPES.contains(eventType) && connection.getAutoCommit()) {
            throw new SQLException("native lifecycle intent requires the owning transition transaction");
        }
        boolean nativeEvent = NATIVE_EVENT_TYPES.contains(eventType);
        if (nativeEvent && !NATIVE_AGGREGATE_TYPES.contains(aggregateType)) {
            throw new SQLException("native lifecycle aggregate type is unmapped");
        }
        Long workspacePosition = nativeEvent && workspaceId != null
                ? allocateWorkspacePosition(connection, tenantId, workspaceId) : null;
        String workspaceFamily = workspacePosition == null ? null : NATIVE_FAMILY;
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO media_processing_lifecycle_outbox (event_id,tenant_id,aggregate_type,aggregate_id,aggregate_version,"
                        + "event_type,payload_json,classification,created_at,published_at,attempts,last_error,native_position,"
                        + "workspace_id,workspace_family_key,workspace_native_position) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,NULL,0,NULL,?,?,?,?)")) {
            statement.setString(1, eventId);
            statement.setString(2, tenantId);
            statement.setString(3, aggregateType);
            statement.setString(4, aggregateId);
            statement.setLong(5, aggregateVersion);
            statement.setString(6, eventType);
            statement.setString(7, payload);
            statement.setString(8, classification);
            statement.setLong(9, occurredAt.toEpochMilli());
            statement.setNull(10, java.sql.Types.BIGINT);
            statement.setString(11, workspaceId);
            statement.setString(12, workspaceFamily);
            if (workspacePosition == null) statement.setNull(13, java.sql.Types.BIGINT);
            else statement.setLong(13, workspacePosition);
            statement.executeUpdate();
        }
        if (nativeEvent && redactor != null) {
            String publicType = switch (aggregateType) {
                case "processing-job" -> "job";
                case "stream-session" -> "stream";
                case "upload", "artifact", "job", "stream" -> aggregateType;
                default -> throw new SQLException("native lifecycle aggregate type is unmapped");
            };
            if ("job".equals(publicType)) {
                insertAlias(connection, tenantId, publicType,
                        redactor.redact("aggregate", aggregateId), aggregateId, "media.job.accepted".equals(eventType));
            }
        }
        if (workspacePosition != null && redactor != null) {
            advanceWorkspaceAliasIndex(connection, tenantId, workspaceId, workspacePosition);
        }
    }

    /** Resolves only the source owner's persisted attribution; a supplied workspace cannot repair a null owner. */
    private static String sourceWorkspace(
            Connection connection, String tenantId, String eventType, String aggregateType, String aggregateId,
            String suppliedWorkspaceId) throws SQLException {
        String ownerTable = switch (aggregateType) {
            case "processing-job", "job" -> "media_processing_jobs";
            case "upload" -> "media_upload_sessions";
            case "artifact" -> "media_artifacts";
            case "stream-session", "stream" -> "media_stream_sessions";
            default -> {
                if (NATIVE_EVENT_TYPES.contains(eventType)) {
                    throw new SQLException("native lifecycle aggregate type has no source-owner mapping");
                }
                yield null;
            }
        };
        if (ownerTable == null) return suppliedWorkspaceId;
        String idColumn = switch (ownerTable) {
            case "media_processing_jobs" -> "job_id";
            case "media_upload_sessions" -> "upload_id";
            case "media_artifacts" -> "artifact_id";
            case "media_stream_sessions" -> "session_id";
            default -> throw new SQLException("unsupported Media lifecycle source owner");
        };
        String ownerWorkspace = null;
        boolean ownerFound = false;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT workspace_id FROM " + ownerTable + " WHERE tenant_id=? AND " + idColumn + "=?")) {
            query.setString(1, tenantId);
            query.setString(2, aggregateId);
            try (java.sql.ResultSet row = query.executeQuery()) {
                if (row.next()) {
                    ownerFound = true;
                    ownerWorkspace = row.getString(1);
                    if (row.next()) throw new SQLException("Media lifecycle source owner is ambiguous");
                }
            }
        }
        if (ownerFound) {
            if (suppliedWorkspaceId != null && !suppliedWorkspaceId.equals(ownerWorkspace)) {
                throw new SQLException("supplied lifecycle workspace does not match immutable source owner");
            }
            if (NATIVE_EVENT_TYPES.contains(eventType)
                    && (ownerWorkspace == null || ownerWorkspace.isBlank())) {
                throw new SQLException(
                        "workspace-native lifecycle event requires persisted source-owner workspace attribution");
            }
            return ownerWorkspace;
        }
        if (NATIVE_EVENT_TYPES.contains(eventType)) {
            throw new SQLException("native lifecycle event has no persisted source owner");
        }
        return suppliedWorkspaceId;
    }

    private static boolean aliasExists(Connection connection, String tenantId, String aggregateType,
                                       String alias, String aggregateId) throws SQLException {
        try (PreparedStatement find = connection.prepareStatement(
                "SELECT aggregate_id FROM media_lifecycle_native_aliases WHERE tenant_id=? "
                        + "AND aggregate_type=? AND aggregate_alias=?")) {
            find.setString(1, tenantId); find.setString(2, aggregateType); find.setString(3, alias);
            try (java.sql.ResultSet row = find.executeQuery()) {
                if (!row.next()) return false;
                if (!aggregateId.equals(row.getString(1))) throw new SQLException("lifecycle alias collision detected");
                return true;
            }
        }
    }

    private static void insertAlias(Connection connection, String tenantId, String aggregateType,
                                    String alias, String aggregateId, boolean acceptedJob) throws SQLException {
        String sql = "INSERT INTO media_lifecycle_native_aliases (tenant_id,aggregate_type,aggregate_alias,aggregate_id) "
                + "VALUES (?,?,?,?)";
        // Acceptance normally creates the alias. Keep the read-first path for later job events.
        if (acceptedJob && "PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
            try (PreparedStatement insert = connection.prepareStatement(sql
                    + " ON CONFLICT (tenant_id,aggregate_type,aggregate_alias) DO NOTHING")) {
                insert.setString(1, tenantId); insert.setString(2, aggregateType);
                insert.setString(3, alias); insert.setString(4, aggregateId);
                if (insert.executeUpdate() == 1) return;
            }
            // A concurrent insert may only become visible in the next statement snapshot.
            if (!aliasExists(connection, tenantId, aggregateType, alias, aggregateId)) {
                throw new SQLException("conflicting lifecycle alias could not be verified");
            }
            return;
        }
        if (aliasExists(connection, tenantId, aggregateType, alias, aggregateId)) return;
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setString(1, tenantId); insert.setString(2, aggregateType);
            insert.setString(3, alias); insert.setString(4, aggregateId);
            insert.executeUpdate();
        } catch (SQLException duplicate) {
            connection.rollback(savepoint);
            if (!aliasExists(connection, tenantId, aggregateType, alias, aggregateId)) throw duplicate;
        } finally {
            try { connection.releaseSavepoint(savepoint); } catch (SQLException ignored) { }
        }
    }

    static void advanceWorkspaceAliasIndex(
            Connection connection, String tenantId, String workspaceId, long nativePosition) throws SQLException {
        // The normal case advances a contiguous index. The conditional update takes the row
        // lock and rechecks the predicate after concurrent updates, in one round trip.
        // Keep the existing locked path for initialization and gaps.
        if (nativePosition > 0) {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE media_lifecycle_workspace_alias_index_state SET indexed_through_position=? "
                            + "WHERE tenant_id=? AND workspace_id=? AND family_key=? "
                            + "AND indexed_through_position=?")) {
                update.setLong(1, nativePosition);
                update.setString(2, tenantId);
                update.setString(3, workspaceId);
                update.setString(4, NATIVE_FAMILY);
                update.setLong(5, nativePosition - 1);
                if (update.executeUpdate() == 1) return;
            }
        }
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT indexed_through_position FROM media_lifecycle_workspace_alias_index_state "
                        + "WHERE tenant_id=? AND workspace_id=? AND family_key=? FOR UPDATE")) {
            lock.setString(1, tenantId);
            lock.setString(2, workspaceId);
            lock.setString(3, NATIVE_FAMILY);
            try (java.sql.ResultSet row = lock.executeQuery()) {
                if (row.next()) {
                    long current = row.getLong(1);
                    if (nativePosition == current + 1) {
                        try (PreparedStatement update = connection.prepareStatement(
                                "UPDATE media_lifecycle_workspace_alias_index_state SET indexed_through_position=? "
                                        + "WHERE tenant_id=? AND workspace_id=? AND family_key=?")) {
                            update.setLong(1, nativePosition);
                            update.setString(2, tenantId);
                            update.setString(3, workspaceId);
                            update.setString(4, NATIVE_FAMILY);
                            update.executeUpdate();
                        }
                    }
                    return;
                }
            }
        }
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO media_lifecycle_workspace_alias_index_state "
                        + "(tenant_id,workspace_id,family_key,indexed_through_position) VALUES (?,?,?,?)")) {
            insert.setString(1, tenantId);
            insert.setString(2, workspaceId);
            insert.setString(3, NATIVE_FAMILY);
            insert.setLong(4, nativePosition == 1 ? 1 : 0);
            insert.executeUpdate();
        } catch (SQLException concurrentCreate) {
            connection.rollback(savepoint);
            try (PreparedStatement lock = connection.prepareStatement(
                    "SELECT indexed_through_position FROM media_lifecycle_workspace_alias_index_state "
                            + "WHERE tenant_id=? AND workspace_id=? AND family_key=? FOR UPDATE")) {
                lock.setString(1, tenantId);
                lock.setString(2, workspaceId);
                lock.setString(3, NATIVE_FAMILY);
                try (java.sql.ResultSet row = lock.executeQuery()) {
                    if (!row.next()) throw concurrentCreate;
                    long current = row.getLong(1);
                    if (nativePosition == current + 1) {
                        try (PreparedStatement update = connection.prepareStatement(
                                "UPDATE media_lifecycle_workspace_alias_index_state SET indexed_through_position=? "
                                        + "WHERE tenant_id=? AND workspace_id=? AND family_key=?")) {
                            update.setLong(1, nativePosition);
                            update.setString(2, tenantId);
                            update.setString(3, workspaceId);
                            update.setString(4, NATIVE_FAMILY);
                            update.executeUpdate();
                        }
                    }
                }
            }
        } finally {
            try { connection.releaseSavepoint(savepoint); } catch (SQLException ignored) { }
        }
    }

    /** Allocates a contiguous position under the exact tenant/workspace/family source transaction. */
    static long allocateWorkspacePosition(
            Connection connection, String tenantId, String workspaceId) throws SQLException {
        if ("PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
            // The conflicting row remains locked until the owning event transaction ends.
            // Initialization and increment share that lock and roll back with the event.
            try (PreparedStatement allocate = connection.prepareStatement("""
                    INSERT INTO media_lifecycle_workspace_heads
                        (tenant_id, workspace_id, family_key, last_position, retained_from_position)
                    VALUES (?, ?, ?, 1, 1)
                    ON CONFLICT (tenant_id, workspace_id, family_key) DO UPDATE
                    SET last_position = media_lifecycle_workspace_heads.last_position + 1
                    RETURNING last_position
                    """)) {
                allocate.setString(1, tenantId);
                allocate.setString(2, workspaceId);
                allocate.setString(3, NATIVE_FAMILY);
                try (java.sql.ResultSet row = allocate.executeQuery()) {
                    if (!row.next()) throw new SQLException("workspace native lifecycle head was not allocated");
                    return row.getLong(1);
                }
            }
        }
        return allocateWorkspacePositionWithLock(connection, tenantId, workspaceId);
    }

    /** Portable path for the H2 fixtures. */
    private static long allocateWorkspacePositionWithLock(
            Connection connection, String tenantId, String workspaceId) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT last_position FROM media_lifecycle_workspace_heads "
                        + "WHERE tenant_id=? AND workspace_id=? AND family_key=? FOR UPDATE")) {
            select.setString(1, tenantId);
            select.setString(2, workspaceId);
            select.setString(3, NATIVE_FAMILY);
            try (java.sql.ResultSet row = select.executeQuery()) {
                if (row.next()) {
                    long next = Math.addExact(row.getLong(1), 1);
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE media_lifecycle_workspace_heads SET last_position=? "
                                    + "WHERE tenant_id=? AND workspace_id=? AND family_key=?")) {
                        update.setLong(1, next);
                        update.setString(2, tenantId);
                        update.setString(3, workspaceId);
                        update.setString(4, NATIVE_FAMILY);
                        if (update.executeUpdate() != 1) throw new SQLException("workspace native lifecycle head disappeared");
                    }
                    return next;
                }
            }
        }
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO media_lifecycle_workspace_heads "
                        + "(tenant_id,workspace_id,family_key,last_position,retained_from_position) VALUES (?,?,?,1,1)")) {
            insert.setString(1, tenantId);
            insert.setString(2, workspaceId);
            insert.setString(3, NATIVE_FAMILY);
            insert.executeUpdate();
            return 1;
        } catch (SQLException concurrentCreate) {
            connection.rollback(savepoint);
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT last_position FROM media_lifecycle_workspace_heads "
                            + "WHERE tenant_id=? AND workspace_id=? AND family_key=? FOR UPDATE")) {
                select.setString(1, tenantId);
                select.setString(2, workspaceId);
                select.setString(3, NATIVE_FAMILY);
                try (java.sql.ResultSet row = select.executeQuery()) {
                    if (!row.next()) throw concurrentCreate;
                    long next = Math.addExact(row.getLong(1), 1);
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE media_lifecycle_workspace_heads SET last_position=? "
                                    + "WHERE tenant_id=? AND workspace_id=? AND family_key=?")) {
                        update.setLong(1, next);
                        update.setString(2, tenantId);
                        update.setString(3, workspaceId);
                        update.setString(4, NATIVE_FAMILY);
                        if (update.executeUpdate() != 1) throw new SQLException("workspace native lifecycle head disappeared");
                    }
                    return next;
                }
            }
        } finally {
            try { connection.releaseSavepoint(savepoint); } catch (SQLException ignored) { }
        }
    }

    private static String json(ObjectMapper mapper, Object event) {
        try {
            return mapper.writeValueAsString(event);
        } catch (Exception failure) {
            throw new IllegalArgumentException("Media lifecycle event is not serializable", failure);
        }
    }
}
