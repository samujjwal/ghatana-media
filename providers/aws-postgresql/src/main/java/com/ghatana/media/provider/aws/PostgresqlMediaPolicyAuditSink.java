package com.ghatana.media.provider.aws;

import com.ghatana.governance.PolicyAuditSink;
import com.ghatana.governance.PolicyDecisionRecord;
import com.ghatana.governance.PolicyEvaluationContext;
import com.ghatana.media.runtime.internal.MediaPolicyAuditSinkHealth;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/** Durable, insert-only Media receipt with bounded typed scope metadata for Shared policy decisions. */
public final class PostgresqlMediaPolicyAuditSink
        implements PolicyAuditSink, MediaPolicyAuditSinkHealth, AutoCloseable {
    private static final String INSERT = """
            INSERT INTO media_policy_decision_audit
                (decision_id,tenant_id,principal_id,workspace_id,correlation_id,outcome,policy_version,
                 operation_id,subject_ref_sha256,source_version,source_sha256,purpose,processing_region,
                 provider_retention,consent_reference,consent_disposition,revocation_epoch,
                 provider_id,provider_version,processing_boundary,provenance_ref_sha256,
                 policy_refs_json,matched_rules_json,reason_codes_json,action_class,target_type,
                 tool_id,criticality,reversibility,context_timestamp,
                 identity_verified,identity_verified_at,attributes_sha256,decision_fingerprint,
                 decided_at,expires_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (decision_id) DO NOTHING
            """;

    private final MediaAwsPostgresqlRuntimeState state;
    private final AtomicBoolean closed = new AtomicBoolean();

    /** ServiceLoader composition. The runtime owns this acquired state reference until close. */
    public PostgresqlMediaPolicyAuditSink() {
        this(MediaAwsPostgresqlRuntimeState.acquire());
    }

    PostgresqlMediaPolicyAuditSink(MediaAwsPostgresqlRuntimeState state) {
        this.state = Objects.requireNonNull(state, "state");
    }

    public boolean ready() {
        return auditReady();
    }

    @Override
    public boolean auditReady() {
        return !closed.get() && state.policyAuditReady();
    }

    @Override
    public CompletionStage<Void> record(PolicyDecisionRecord decision) {
        if (decision == null || closed.get()) return failed();
        try {
            persist(decision);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException | SQLException failure) {
            return failed();
        }
    }

    private void persist(PolicyDecisionRecord decision) throws SQLException {
        PolicyEvaluationContext context = decision.context();
        String attributesDigest = attributesDigest(context.attributes());
        String targetDigest = digestNullable(context.targetId());
        String fingerprint = decisionFingerprint(decision, attributesDigest);
        String refsJson = json(decision.policyRefsApplied());
        String rulesJson = json(decision.matchedRules());
        String codesJson = json(decision.reasonCodes().stream().map(Enum::name).toList());
        Map<String, Object> scope = boundedScope(context);

        try (Connection connection = state.connection();
             PreparedStatement insert = connection.prepareStatement(INSERT)) {
            int index = 1;
            insert.setString(index++, decision.decisionId());
            insert.setString(index++, context.tenantId());
            insert.setString(index++, context.principalId());
            insert.setString(index++, (String) scope.get("workspaceId"));
            insert.setString(index++, context.correlationId());
            insert.setString(index++, decision.outcome().name());
            insert.setString(index++, decision.policyVersion());
            insert.setString(index++, (String) scope.get("operation"));
            insert.setString(index++, targetDigest);
            insert.setString(index++, (String) scope.get("sourceVersion"));
            insert.setString(index++, (String) scope.get("sourceSha256"));
            insert.setString(index++, (String) scope.get("purpose"));
            insert.setString(index++, (String) scope.get("processingRegion"));
            insert.setString(index++, (String) scope.get("providerRetention"));
            insert.setString(index++, (String) scope.get("consentReference"));
            insert.setString(index++, (String) scope.get("consentDisposition"));
            Long revocationEpoch = (Long) scope.get("revocationEpoch");
            if (revocationEpoch == null) insert.setNull(index++, java.sql.Types.BIGINT);
            else insert.setLong(index++, revocationEpoch);
            insert.setString(index++, (String) scope.get("providerId"));
            insert.setString(index++, (String) scope.get("providerVersion"));
            insert.setString(index++, (String) scope.get("processingBoundary"));
            insert.setString(index++, digestNullable((String) scope.get("provenanceRef")));
            insert.setString(index++, refsJson);
            insert.setString(index++, rulesJson);
            insert.setString(index++, codesJson);
            insert.setString(index++, context.actionClass());
            insert.setString(index++, context.targetType());
            insert.setString(index++, context.toolId());
            insert.setString(index++, context.criticality());
            insert.setString(index++, context.reversibility());
            insert.setLong(index++, context.timestamp().toEpochMilli());
            boolean verified = context.isTrusted();
            insert.setBoolean(index++, verified);
            Instant verifiedAt = verified ? context.verifiedContext().identity().verifiedAt() : null;
            if (verifiedAt == null) insert.setNull(index++, java.sql.Types.BIGINT);
            else insert.setLong(index++, verifiedAt.toEpochMilli());
            insert.setString(index++, attributesDigest);
            insert.setString(index++, fingerprint);
            insert.setLong(index++, decision.decidedAt().toEpochMilli());
            if (decision.expiresAt() == null) insert.setNull(index, java.sql.Types.BIGINT);
            else insert.setLong(index, decision.expiresAt().toEpochMilli());

            if (insert.executeUpdate() == 0) verifyReplay(connection, decision.decisionId(), fingerprint);
        }
    }

    /** Persist only decision-scope labels; arbitrary policy attributes remain represented by a digest. */
    private static Map<String, Object> boundedScope(PolicyEvaluationContext context) {
        Map<String, ? extends Object> attributes = context.attributes();
        Map<String, Object> scope = new java.util.LinkedHashMap<>();
        copyAttribute(scope, attributes, "workspaceId", 255);
        copyAttribute(scope, attributes, "operation", 128);
        copyAttribute(scope, attributes, "sourceVersion", 512);
        copyAttribute(scope, attributes, "sourceSha256", 64);
        copyAttribute(scope, attributes, "purpose", 128);
        copyAttribute(scope, attributes, "processingRegion", 128);
        copyAttribute(scope, attributes, "providerRetention", 32);
        copyAttribute(scope, attributes, "consentReference", 256);
        copyAttribute(scope, attributes, "consentDisposition", 128);
        copyAttribute(scope, attributes, "providerId", 256);
        copyAttribute(scope, attributes, "providerVersion", 256);
        copyAttribute(scope, attributes, "processingBoundary", 64);
        copyAttribute(scope, attributes, "provenanceRef", 512);
        String epoch = stringAttribute(attributes, "revocationEpoch", 20);
        if (epoch != null) {
            try {
                long parsed = Long.parseLong(epoch);
                if (parsed < 0) throw new NumberFormatException();
                scope.put("revocationEpoch", parsed);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("policy audit scope field is invalid");
            }
        }
        String sourceSha256 = (String) scope.get("sourceSha256");
        if (sourceSha256 != null && !sourceSha256.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("policy audit source digest is invalid");
        }
        if (context.targetId() != null && context.targetId().length() > 1024) {
            throw new IllegalArgumentException("policy audit subject reference exceeds bound");
        }
        return Map.copyOf(scope);
    }

    private static void copyAttribute(
            Map<String, Object> target, Map<String, ? extends Object> attributes, String name, int maxLength) {
        String value = stringAttribute(attributes, name, maxLength);
        if (value != null) target.put(name, value);
    }

    private static String stringAttribute(
            Map<String, ? extends Object> attributes, String name, int maxLength) {
        Object raw = attributes.get(name);
        if (raw == null) return null;
        if (!(raw instanceof String value) || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException("policy audit scope field is invalid");
        }
        return value;
    }

    private static void verifyReplay(Connection connection, String decisionId, String fingerprint)
            throws SQLException {
        try (PreparedStatement read = connection.prepareStatement(
                "SELECT decision_fingerprint FROM media_policy_decision_audit WHERE decision_id=?")) {
            read.setString(1, decisionId);
            try (ResultSet row = read.executeQuery()) {
                if (!row.next() || !fingerprint.equals(row.getString(1))) {
                    throw new AuditConflictException();
                }
            }
        }
    }

    private String json(List<String> values) {
        try {
            String encoded = state.mapper().writeValueAsString(values);
            if (encoded.length() > 1_100_000) throw new IllegalArgumentException("audit metadata exceeds bound");
            return encoded;
        } catch (Exception failure) {
            throw new IllegalArgumentException("audit metadata could not be encoded");
        }
    }

    private static String attributesDigest(Map<String, ? extends Object> attributes) {
        MessageDigest digest = sha256();
        updateValue(digest, attributes);
        return hex(digest.digest());
    }

    private static String decisionFingerprint(PolicyDecisionRecord decision, String attributesDigest) {
        MessageDigest digest = sha256();
        updateString(digest, "media-policy-decision-audit-v1");
        updateString(digest, decision.decisionId());
        updateString(digest, decision.outcome().name());
        updateStrings(digest, decision.policyRefsApplied());
        updateStrings(digest, decision.matchedRules());
        updateStrings(digest, decision.reasons());
        updateStrings(digest, decision.reasonCodes().stream().map(Enum::name).toList());
        updateString(digest, decision.policyVersion());
        PolicyEvaluationContext context = decision.context();
        updateString(digest, context.principalId());
        updateString(digest, context.tenantId());
        updateString(digest, context.actionClass());
        updateString(digest, context.targetType());
        updateString(digest, context.targetId());
        updateString(digest, context.toolId());
        updateString(digest, context.criticality());
        updateString(digest, context.reversibility());
        updateString(digest, context.timestamp().toString());
        updateString(digest, context.correlationId());
        updateString(digest, attributesDigest);
        if (context.verifiedContext() == null) {
            updateString(digest, null);
        } else {
            var identity = context.verifiedContext().identity();
            updateString(digest, identity.tenantId());
            updateString(digest, identity.principalId());
            updateString(digest, identity.spiffeId());
            updateString(digest, identity.verifiedAt().toString());
            updateStrings(digest, identity.scopes().stream().sorted().toList());
            updateString(digest, context.verifiedContext().correlationId());
        }
        updateString(digest, decision.decidedAt().toString());
        updateString(digest, decision.expiresAt() == null ? null : decision.expiresAt().toString());
        return hex(digest.digest());
    }

    private static void updateValue(MessageDigest digest, Object value) {
        if (value == null) {
            updateString(digest, "null");
        } else if (value instanceof Map<?, ?> map) {
            updateString(digest, "map");
            List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
            entries.sort(Comparator.comparing(entry -> String.valueOf(entry.getKey())));
            updateInt(digest, entries.size());
            for (Map.Entry<?, ?> entry : entries) {
                updateString(digest, String.valueOf(entry.getKey()));
                updateValue(digest, entry.getValue());
            }
        } else if (value instanceof Set<?> set) {
            updateString(digest, "set");
            List<String> values = set.stream().map(PostgresqlMediaPolicyAuditSink::valueFingerprint).sorted().toList();
            updateStrings(digest, values);
        } else if (value instanceof Collection<?> collection) {
            updateString(digest, "collection");
            updateInt(digest, collection.size());
            for (Object child : collection) updateValue(digest, child);
        } else if (value instanceof Enum<?> valueEnum) {
            updateString(digest, value.getClass().getName());
            updateString(digest, valueEnum.name());
        } else if (value instanceof Instant instant) {
            updateString(digest, "instant");
            updateString(digest, instant.toString());
        } else if (value instanceof Number || value instanceof Boolean || value instanceof Character) {
            updateString(digest, value.getClass().getName());
            updateString(digest, value.toString());
        } else if (value instanceof String string) {
            updateString(digest, "string");
            updateString(digest, string);
        } else {
            updateString(digest, value.getClass().getName());
            updateString(digest, value.toString());
        }
    }

    private static String valueFingerprint(Object value) {
        MessageDigest digest = sha256();
        updateValue(digest, value);
        return hex(digest.digest());
    }

    private static String digestNullable(String value) {
        if (value == null) return null;
        MessageDigest digest = sha256();
        updateString(digest, value);
        return hex(digest.digest());
    }

    private static void updateStrings(MessageDigest digest, List<String> values) {
        updateInt(digest, values.size());
        for (String value : values) updateString(digest, value);
    }

    private static void updateString(MessageDigest digest, String value) {
        if (value == null) {
            updateInt(digest, -1);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        updateInt(digest, bytes.length);
        digest.update(bytes);
    }

    private static void updateInt(MessageDigest digest, int value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    private static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    private static CompletionStage<Void> failed() {
        return CompletableFuture.failedFuture(new IllegalStateException(
                "policy decision audit was not durably accepted"));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) state.release();
    }

    private static final class AuditConflictException extends IllegalStateException {
        private AuditConflictException() {
            super("policy decision audit ID conflicts with an immutable receipt");
        }
    }
}
