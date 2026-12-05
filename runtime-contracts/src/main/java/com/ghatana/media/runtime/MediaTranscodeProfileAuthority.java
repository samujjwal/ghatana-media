package com.ghatana.media.runtime;

import java.time.Instant;
import java.util.Objects;

/**
 * Owner port for resolving and rechecking an immutable delivery-profile and private destination approval.
 * The contract carries no default or fixture authority; an absent implementation keeps typed transcode admission
 * closed. Implementations must bind the exact profile configuration and destination in each returned decision.
 */
public interface MediaTranscodeProfileAuthority extends AutoCloseable {
    record Decision(
            String profileId,
            String profileVersion,
            String providerProfileRef,
            String providerProfileVersion,
            String profileVersionRef,
            String configurationDigest,
            String targetSchemaDigest,
            String destinationRef,
            String destinationClassification,
            String decisionRef,
            Instant validUntil,
            long maximumInputBytes,
            long maximumOutputBytes,
            int maximumAttempts,
            long maximumCostUnits,
            long maximumDurationMs) {
        public Decision {
            Objects.requireNonNull(profileId, "profileId");
            Objects.requireNonNull(profileVersion, "profileVersion");
            Objects.requireNonNull(providerProfileRef, "providerProfileRef");
            Objects.requireNonNull(providerProfileVersion, "providerProfileVersion");
            Objects.requireNonNull(profileVersionRef, "profileVersionRef");
            if (configurationDigest == null || !configurationDigest.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Profile authority must bind a configuration digest");
            }
            if (targetSchemaDigest == null || !targetSchemaDigest.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Profile authority must bind the target schema digest");
            }
            Objects.requireNonNull(destinationRef, "destinationRef");
            Objects.requireNonNull(destinationClassification, "destinationClassification");
            Objects.requireNonNull(decisionRef, "decisionRef");
            Objects.requireNonNull(validUntil, "validUntil");
            if (maximumInputBytes < 1 || maximumOutputBytes < 1 || maximumAttempts < 1
                    || maximumCostUnits < 0 || maximumDurationMs < 1) {
                throw new IllegalArgumentException("Profile authority budget is invalid");
            }
            if (profileId.isBlank() || profileVersion.isBlank() || providerProfileRef.isBlank()
                    || providerProfileVersion.isBlank()
                    || profileVersionRef.isBlank()
                    || destinationRef.isBlank() || destinationClassification.isBlank() || decisionRef.isBlank()) {
                throw new IllegalArgumentException("Profile authority decision is incomplete");
            }
        }

        public boolean binds(MediaTranscodeSubmissionSnapshot.Inputs inputs, Instant at) {
            return inputs != null && at != null && validUntil.isAfter(at)
                    && profileId.equals(inputs.profileId()) && profileVersion.equals(inputs.profileVersion())
                    && destinationRef.equals(inputs.destinationRef())
                    && inputs.deliveryProfileRef().equals("delivery-profile:" + profileId + ":" + profileVersion);
        }

        public boolean admitsBudget(long inputBytes, long outputBytes, int attempts,
                                    long costUnits, long durationMs) {
            return inputBytes > 0 && inputBytes <= maximumInputBytes
                    && outputBytes > 0 && outputBytes <= maximumOutputBytes
                    && attempts > 0 && attempts <= maximumAttempts
                    && costUnits >= 0 && costUnits <= maximumCostUnits
                    && durationMs > 0 && durationMs <= maximumDurationMs;
        }
    }

    boolean ready();

    /** Resolves current owner approval for the exact request and authenticated host identity. */
    Decision resolve(MediaTranscodeSubmissionSnapshot.Inputs inputs,
                     MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated);

    /** Rechecks the exact historical owner decision; old acceptance is provenance, never current authority. */
    Decision revalidate(Decision expected,
                        MediaTranscodeSubmissionSnapshot.Inputs inputs,
                        MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated);

    @Override default void close() { }
}
