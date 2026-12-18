package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaTranscodeProfileAuthority;
import com.ghatana.media.runtime.MediaTranscodeSubmissionSnapshot;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Read-only PostgreSQL owner-record resolver for qualified private transcode profiles. */
public final class PostgresqlMediaTranscodeProfileAuthority implements MediaTranscodeProfileAuthority {
    private static final String CURRENT_APPROVAL_SQL = """
            SELECT decision_ref, profile_approval_ref, qualification_ref, destination_approval_ref,
                   profile_id, profile_version, provider_profile_ref, provider_profile_version,
                   profile_version_ref, configuration_digest, target_schema_digest, destination_ref,
                   destination_classification, approved_by_principal_id, approved_at, valid_from, valid_until,
                   maximum_input_bytes, maximum_output_bytes, maximum_attempts, maximum_cost_units,
                   maximum_duration_ms
              FROM media_transcode_profile_approvals
             WHERE profile_id = ? AND profile_version = ? AND destination_ref = ?
               AND approval_state = 'APPROVED' AND qualification_state = 'QUALIFIED'
               AND destination_state = 'APPROVED' AND approved_at <= ?
               AND valid_from <= ? AND valid_until > ?
               AND NOT EXISTS (SELECT 1 FROM media_transcode_profile_approval_events e
                                WHERE e.decision_ref = media_transcode_profile_approvals.decision_ref
                                  AND e.event_kind = 'REVOKED')
             ORDER BY decision_ref
             LIMIT 2
            """;

    private final MediaAwsPostgresqlRuntimeState state;
    private final Clock clock;
    private final AtomicBoolean closed = new AtomicBoolean();

    /** ServiceLoader entry point. The profile owner is optional and must not prevent other runtime surfaces starting. */
    public PostgresqlMediaTranscodeProfileAuthority() {
        this(acquireOptionalState(), Clock.systemUTC());
    }

    PostgresqlMediaTranscodeProfileAuthority(MediaAwsPostgresqlRuntimeState state, Clock clock) {
        this.state = state;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public boolean ready() {
        if (closed.get() || state == null || !state.postgresqlConfigured()) return false;
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT decision_ref FROM media_transcode_profile_approvals WHERE 1=0")) {
            statement.executeQuery().close();
            return true;
        } catch (SQLException | RuntimeException unavailable) {
            return false;
        }
    }

    @Override
    public Decision resolve(MediaTranscodeSubmissionSnapshot.Inputs inputs,
                             MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        // The query below verifies the current approval, qualification and destination together.
        // Readiness probes are for health reporting and would duplicate a connection per request.
        if (closed.get() || state == null || !state.postgresqlConfigured()) {
            throw new IllegalStateException("Media transcode profile authority is unavailable");
        }
        if (!bindsExactSource(inputs) || authenticated == null) return null;
        Instant now = clock.instant();
        try (Connection connection = state.connection();
             PreparedStatement statement = connection.prepareStatement(CURRENT_APPROVAL_SQL)) {
            statement.setString(1, inputs.profileId());
            statement.setString(2, inputs.profileVersion());
            statement.setString(3, inputs.destinationRef());
            statement.setTimestamp(4, Timestamp.from(now));
            statement.setTimestamp(5, Timestamp.from(now));
            statement.setTimestamp(6, Timestamp.from(now));
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                Decision decision = decision(rows, inputs, now);
                // Overlapping current decisions are ambiguous, even if one happens to match a caller's profile hint.
                if (rows.next()) return null;
                return decision;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Media transcode profile authority is unavailable", failure);
        }
    }

    @Override
    public Decision revalidate(Decision expected, MediaTranscodeSubmissionSnapshot.Inputs inputs,
                               MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
        if (expected == null) return null;
        Decision current = resolve(inputs, authenticated);
        return expected.equals(current) ? current : null;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && state != null) state.release();
    }

    private static boolean bindsExactSource(MediaTranscodeSubmissionSnapshot.Inputs inputs) {
        if (inputs == null || !"accepted-media-artifact".equals(inputs.sourceKind()) || inputs.sourceRef() == null) {
            return false;
        }
        String exactSource = inputs.source().canonicalRef();
        return exactSource.equals(inputs.sourceRef())
                && inputs.expectedSourceVersionRefs().equals(List.of(exactSource));
    }

    private static Decision decision(ResultSet row, MediaTranscodeSubmissionSnapshot.Inputs inputs, Instant now)
            throws SQLException {
        String decisionRef = required(row.getString("decision_ref"));
        // These references remain in the persisted owner record even though the runtime port exposes one
        // consolidated decision reference for the accepted snapshot.
        required(row.getString("profile_approval_ref"));
        required(row.getString("qualification_ref"));
        required(row.getString("destination_approval_ref"));
        required(row.getString("approved_by_principal_id"));
        String profileId = required(row.getString("profile_id"));
        String profileVersion = required(row.getString("profile_version"));
        String destinationRef = required(row.getString("destination_ref"));
        Instant approvedAt = requiredInstant(row, "approved_at");
        Instant validFrom = requiredInstant(row, "valid_from");
        Instant validUntil = requiredInstant(row, "valid_until");
        if (!profileId.equals(inputs.profileId()) || !profileVersion.equals(inputs.profileVersion())
                || !destinationRef.equals(inputs.destinationRef()) || approvedAt.isAfter(now)
                || validFrom.isBefore(approvedAt) || !validFrom.isBefore(validUntil)
                || !validUntil.isAfter(now)) {
            return null;
        }
        return new Decision(profileId, profileVersion,
                required(row.getString("provider_profile_ref")),
                required(row.getString("provider_profile_version")),
                required(row.getString("profile_version_ref")),
                required(row.getString("configuration_digest")),
                required(row.getString("target_schema_digest")), destinationRef,
                required(row.getString("destination_classification")), decisionRef, validUntil,
                row.getLong("maximum_input_bytes"), row.getLong("maximum_output_bytes"),
                row.getInt("maximum_attempts"), row.getLong("maximum_cost_units"),
                row.getLong("maximum_duration_ms"));
    }

    private static String required(String value) throws SQLException {
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new SQLException("Persisted transcode profile approval contains incomplete owner data");
        }
        return value;
    }

    private static Instant requiredInstant(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        if (value == null) throw new SQLException("Persisted transcode profile approval has no " + column);
        return value.toInstant();
    }

    private static MediaAwsPostgresqlRuntimeState acquireOptionalState() {
        try {
            return MediaAwsPostgresqlRuntimeState.acquire();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
