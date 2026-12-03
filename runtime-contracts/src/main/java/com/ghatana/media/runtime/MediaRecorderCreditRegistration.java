package com.ghatana.media.runtime;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** Internal DEV artifact-owner handoff. An authorization callback must be supplied by the actual host owner. */
public final class MediaRecorderCreditRegistration {
    public static final String OPERATION = "media.operation.artifact.output.register.v1";

    private MediaRecorderCreditRegistration() { }

    public record TextInput(String editId, String layerRef, String versionRef, String approvalRef) {
        public TextInput {
            require(editId, layerRef, versionRef, approvalRef);
        }
    }

    public record Request(String tenantId, String principalId, String requestId, String workspaceId,
                          String projectId, String revisionId, String timelineId, String timelineVersion,
                          String candidateRef, String digest, long byteLength, String originRef,
                          String layoutRef, String typographyRef, MediaArtifactVersionReference font,
                          String fontDigest, List<TextInput> textInputs, String purpose,
                          List<String> rightsRefs, String consentRef, String retentionRef, String policyRef,
                          String classification, Instant artifactExpiresAt) {
        public Request {
            require(tenantId, principalId, requestId, workspaceId, projectId, revisionId, timelineId,
                    timelineVersion, candidateRef, originRef, layoutRef, typographyRef, purpose, consentRef,
                    retentionRef, policyRef, classification);
            if (requestId.length() > 128 || byteLength < 1 || byteLength > 1024 * 1024
                    || digest == null || !digest.matches("[a-f0-9]{64}")
                    || fontDigest == null || !fontDigest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid credit registration candidate identity or bounds");
            }
            Objects.requireNonNull(font);
            Objects.requireNonNull(artifactExpiresAt);
            textInputs = List.copyOf(textInputs);
            rightsRefs = List.copyOf(rightsRefs);
            if (textInputs.isEmpty() || textInputs.size() > 9 || rightsRefs.isEmpty()
                    || rightsRefs.stream().anyMatch(String::isBlank)) {
                throw new IllegalArgumentException("Credit registration requires exact text and rights evidence");
            }
        }
    }

    @FunctionalInterface
    public interface Authority {
        /** Revalidate current artifact registration authority for the complete exact request, including on replay. */
        boolean permits(Request request, Instant observedAt);
    }

    public record Receipt(String receiptRef, Request request, MediaArtifactVersionReference artifact, Instant committedAt) {
        public Receipt {
            require(receiptRef);
            Objects.requireNonNull(request);
            Objects.requireNonNull(artifact);
            Objects.requireNonNull(committedAt);
        }
    }

    private static void require(String... values) {
        for (String value : values) {
            if (value == null || value.isBlank() || value.length() > 384 || !value.equals(value.strip())
                    || value.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Credit registration identity must be exact and bounded");
            }
        }
    }
}
