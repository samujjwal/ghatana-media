package com.ghatana.media.runtime;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * H-04: capture-source adapter contracts — eligibility for every declared
 * capture surface is decided per adapter through the trusted seam, never by
 * a caller flag.
 *
 * <p>A capture adapter is usable only with source identity, rights/purpose
 * and version, controlled secrets and a real frame clock producing actual
 * captured bytes. Disabled or unadmitted adapters return
 * {@link Eligibility#NOT_ADMITTED}; nothing fabricates screen pixels,
 * device availability or product success.
 *
 * @doc.type class
 * @doc.purpose Capture adapter eligibility + capture request contracts
 * @doc.layer product
 * @doc.pattern Contracts
 */
public final class MediaCaptureSourceContracts {

    public static final int MAX_CAPTURED_FRAME_BYTES = 64 * 1024 * 1024;
    private static final int MAX_REQUESTED_SIGNALS = 32;
    private static final long MAX_SAFE_TIMESTAMP_MILLIS = 9_007_199_254_740_991L;

    private MediaCaptureSourceContracts() {
    }

    /** Declared capture adapter kinds. */
    public enum CaptureSourceKind {
        BROWSER, DESKTOP, MOBILE, TERMINAL, HTTP_API, GRPC_API, CAMERA, MEDIA_FILE
    }

    /** Whether an adapter may capture for one request. */
    public enum Eligibility {
        /** Adapter qualified and admitted for this request. */
        ADMITTED,
        /** Not admitted — device rights, consent or implementation missing. */
        NOT_ADMITTED,
        /** Eligibility cannot be decided — fail closed. */
        UNAVAILABLE
    }

    /** Source-defined, observation-only result of capture.probe.v1. */
    public enum ProbeDisposition { QUALIFIED, NOT_QUALIFIED, UNAVAILABLE, DENIED }

    /** Exact capture.probe.v1 request fields; this operation cannot start capture. */
    public record ProbeRequest(
            String tenantId,
            String sourceId,
            String providerProfileId,
            java.util.List<String> requestedSignals,
            String policyRef) {
        public ProbeRequest {
            requireCaptureField(tenantId);
            requireCaptureField(sourceId);
            requireCaptureField(providerProfileId);
            requireCaptureField(policyRef);
            requestedSignals = copyRequestedSignalsBounded(requestedSignals);
            if (requestedSignals.isEmpty()) throw new IllegalArgumentException("requestedSignals must contain 1..32 entries");
            requestedSignals.forEach(MediaCaptureSourceContracts::requireCaptureField);
        }
    }

    /** Copies caller-controlled probe signals only after enforcing both declared and observed bounds. */
    private static List<String> copyRequestedSignalsBounded(List<String> requestedSignals) {
        if (requestedSignals == null) throw new IllegalArgumentException("requestedSignals must contain 1..32 entries");
        int declaredSize = requestedSignals.size();
        if (declaredSize < 1 || declaredSize > MAX_REQUESTED_SIGNALS) {
            throw new IllegalArgumentException("requestedSignals must contain 1..32 entries");
        }
        ArrayList<String> copy = new ArrayList<>(declaredSize);
        Iterator<String> iterator = requestedSignals.iterator();
        while (iterator.hasNext()) {
            if (copy.size() >= MAX_REQUESTED_SIGNALS) {
                throw new IllegalArgumentException("requestedSignals must contain 1..32 entries");
            }
            String signal = iterator.next();
            if (signal == null) throw new NullPointerException("requestedSignals contains null");
            copy.add(signal);
        }
        return List.copyOf(copy);
    }

    /** Typed probe result. Qualification is an observation and never starts capture. */
    public record ProbeResult(ProbeDisposition disposition) {
        public ProbeResult {
            Objects.requireNonNull(disposition, "disposition");
        }
    }

    /** Trusted observation seam; no implementation is admitted by default. */
    @FunctionalInterface
    public interface AdapterProbe {
        ProbeResult probe(ProbeRequest request);

        static AdapterProbe none() {
            return request -> new ProbeResult(ProbeDisposition.NOT_QUALIFIED);
        }
    }

    /** Calls the observation seam with an immutable bounded request snapshot. */
    public static ProbeResult probe(AdapterProbe adapterProbe, ProbeRequest request) {
        Objects.requireNonNull(adapterProbe, "adapterProbe");
        Objects.requireNonNull(request, "request");
        try {
            ProbeResult result = adapterProbe.probe(request);
            return result == null
                    ? new ProbeResult(ProbeDisposition.UNAVAILABLE)
                    : result;
        } catch (RuntimeException ignored) {
            // Probe error text can contain credentials or source details.
            return new ProbeResult(ProbeDisposition.UNAVAILABLE);
        }
    }

    /**
     * One capture request: the immutable identity of what may be captured,
     * for what purpose, at which source revision. Secrets are referenced,
     * never embedded.
     */
    public record CaptureRequest(
            CaptureSourceKind kind,
            String sourceIdentity,
            String purposeRef,
            String exactRightsScope,
            String sourceVersionRef,
            String secretsRef,
            String frameClockRef) {
        public CaptureRequest {
            Objects.requireNonNull(kind, "kind");
            for (String field : new String[]{
                    sourceIdentity, purposeRef, exactRightsScope, sourceVersionRef, secretsRef, frameClockRef}) {
                requireCaptureField(field);
            }
        }
    }

    /** Actual captured output — real bytes with their frame clock, or nothing. */
    public record CapturedBytes(
            String sourceIdentity,
            String purposeRef,
            String exactRightsScope,
            String sourceVersionRef,
            String frameClockRef,
            byte[] bytes,
            long capturedAtEpochMillis) {
        public CapturedBytes {
            requireCaptureField(sourceIdentity);
            requireCaptureField(purposeRef);
            requireCaptureField(exactRightsScope);
            requireCaptureField(sourceVersionRef);
            requireCaptureField(frameClockRef);
            Objects.requireNonNull(bytes, "bytes");
            if (bytes.length == 0 || bytes.length > MAX_CAPTURED_FRAME_BYTES) {
                throw new IllegalArgumentException("captured bytes must be non-empty and bounded");
            }
            if (capturedAtEpochMillis < 0 || capturedAtEpochMillis > MAX_SAFE_TIMESTAMP_MILLIS) {
                throw new IllegalArgumentException("capture timestamp must be a non-negative safe integer");
            }
            bytes = bytes.clone();
        }

        @Override public byte[] bytes() {
            return bytes.clone();
        }

        /** Output provenance must bind the full authorized request, not just its clock. */
        public boolean isBoundTo(CaptureRequest request) {
            return request != null
                    && sourceIdentity.equals(request.sourceIdentity())
                    && purposeRef.equals(request.purposeRef())
                    && exactRightsScope.equals(request.exactRightsScope())
                    && sourceVersionRef.equals(request.sourceVersionRef())
                    && frameClockRef.equals(request.frameClockRef());
        }
    }

    /** The PXD-289 reservation key is independent of the principal making the finalization request. */
    public record CaptureAttemptIdentity(String tenantId, String runId, String sourceId, String captureAttemptId) {
        public CaptureAttemptIdentity {
            requireCaptureField(tenantId);
            requireCaptureField(runId);
            requireCaptureField(sourceId);
            requireCaptureField(captureAttemptId);
        }
    }

    /** Half-open bounds in the associated source or encoded clock, with signed presentation ticks. */
    public record CaptureInterval(long startInclusive, long endExclusive) {
        public CaptureInterval {
            if (endExclusive <= startInclusive) throw new IllegalArgumentException("capture interval must be nonempty");
        }
    }

    /**
     * An owner's source-to-encoded clock declaration. The two rates and origins are kept separately.
     * Discontinuity, uncertainty and rounding declarations retain owner-provided values without interpreting
     * them as a supported mapping or substituting a wall clock.
     */
    public record CaptureClockMapping(
            String clockDomainRef,
            MediaTimebase sourceTimebaseOrSampleRate, long sourceOrigin, CaptureInterval sourceInterval,
            MediaTimebase encodedTimebaseOrSampleRate, long encodedOrigin, CaptureInterval encodedInterval,
            List<String> discontinuities, String uncertainty, String roundingAndIntervalPolicy) {
        public CaptureClockMapping {
            requireCaptureField(clockDomainRef);
            Objects.requireNonNull(sourceTimebaseOrSampleRate, "sourceTimebaseOrSampleRate");
            Objects.requireNonNull(sourceInterval, "sourceInterval");
            Objects.requireNonNull(encodedTimebaseOrSampleRate, "encodedTimebaseOrSampleRate");
            Objects.requireNonNull(encodedInterval, "encodedInterval");
            discontinuities = List.copyOf(discontinuities);
            discontinuities.forEach(MediaCaptureSourceContracts::requireCaptureField);
            requireCaptureField(uncertainty);
            requireCaptureField(roundingAndIntervalPolicy);
        }
    }

    /** Exact encoded-byte identity. The encoder-profile owner supplies the supported codec, container and size bound. */
    public record EncodedCaptureOutput(
            String encoderProfileRef, String encoderProfileVersion, String container, String codec,
            long byteLength, String contentSha256, CaptureClockMapping clockMapping) {
        public EncodedCaptureOutput {
            requireCaptureField(encoderProfileRef);
            requireCaptureField(encoderProfileVersion);
            requireCaptureField(container);
            requireCaptureField(codec);
            if (byteLength < 1 || contentSha256 == null || !contentSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("encoded capture requires a positive byte length and a SHA-256 digest");
            }
            Objects.requireNonNull(clockMapping, "clockMapping");
        }

        /** Compares actual bytes against the declared identity without claiming codec, clock or rights verification. */
        public boolean matchesBytes(byte[] bytes) {
            if (bytes == null || bytes.length != byteLength) return false;
            try {
                return contentSha256.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
        }
    }

    /**
     * Evidence supplied by the capture owner from its completed-attempt record, for use in finalization reservations.
     * Constructing this value does not resolve an owner record or confer current source-use authority.
     */
    public record CompletedCaptureAttempt(
            CaptureAttemptIdentity attemptIdentity, String principalId, String captureSessionRef,
            String captureFenceRef, String authorizedAdapterRef, String sourceVersion, String purposeRef,
            List<String> rightsDecisionRefs, EncodedCaptureOutput encodedOutput) {
        public CompletedCaptureAttempt {
            Objects.requireNonNull(attemptIdentity, "attemptIdentity");
            requireCaptureField(principalId);
            requireCaptureField(captureSessionRef);
            requireCaptureField(captureFenceRef);
            requireCaptureField(authorizedAdapterRef);
            requireCaptureField(sourceVersion);
            if (!MediaRuntimeContracts.requireOpaqueArtifactVersionId(sourceVersion).equals(sourceVersion)) {
                throw new IllegalArgumentException("source version must be exact");
            }
            requireCaptureField(purposeRef);
            rightsDecisionRefs = List.copyOf(rightsDecisionRefs);
            if (rightsDecisionRefs.isEmpty()) throw new IllegalArgumentException("capture rights decision references are required");
            rightsDecisionRefs.forEach(MediaCaptureSourceContracts::requireCaptureField);
            Objects.requireNonNull(encodedOutput, "encodedOutput");
        }
    }

    /** Owner-internal reservation material for one completed attempt and one canonical upload request. */
    public record CaptureUploadReservation(
            CompletedCaptureAttempt attempt, String uploadIdempotencyKey,
            MediaRuntimeContracts.UploadRequest canonicalUploadRequest) {
        public CaptureUploadReservation {
            Objects.requireNonNull(attempt, "attempt");
            requireCaptureField(uploadIdempotencyKey);
            if (uploadIdempotencyKey.length() > 255) throw new IllegalArgumentException("upload key exceeds the canonical bound");
            Objects.requireNonNull(canonicalUploadRequest, "canonicalUploadRequest");
            EncodedCaptureOutput output = attempt.encodedOutput();
            if (!attempt.attemptIdentity().tenantId().equals(canonicalUploadRequest.tenantId())
                    || canonicalUploadRequest.tenantId().length() > 255
                    || !attempt.principalId().equals(canonicalUploadRequest.principalId())
                    || canonicalUploadRequest.principalId().length() > 255
                    || !attempt.purposeRef().equals(canonicalUploadRequest.purpose())
                    || output.byteLength() != canonicalUploadRequest.expectedSizeBytes()
                    || output.byteLength() > MediaRuntimeContracts.MAX_ARTIFACT_SIZE_BYTES
                    || !output.contentSha256().equals(canonicalUploadRequest.expectedSha256())) {
                throw new IllegalArgumentException("capture upload request must match the exact owner, purpose and byte identity");
            }
        }

        public String uploadRequestFingerprint() {
            return MediaUploadRequestFingerprint.compute(canonicalUploadRequest);
        }
    }

    /** Owner-internal capture receipt, tied to the completed attempt and the authoritative upload registration. */
    public record CaptureFinalizationReceipt(
            String receiptRef, CompletedCaptureAttempt attempt, MediaArtifactVersionReference exactArtifactVersionRef,
            MediaRecorderRenderContracts.UploadReceiptIdentity registrationReceiptRef) {
        public CaptureFinalizationReceipt {
            requireCaptureField(receiptRef);
            Objects.requireNonNull(attempt, "attempt");
            Objects.requireNonNull(exactArtifactVersionRef, "exactArtifactVersionRef");
            Objects.requireNonNull(registrationReceiptRef, "registrationReceiptRef");
        }
    }

    private static void requireCaptureField(String field) {
        if (field == null || field.isBlank() || field.length() > 384 || !field.equals(field.strip())) {
            throw new IllegalArgumentException("capture field is required, canonical and bounded");
        }
    }

    /** Trusted adapter eligibility seam; caller assertions are not inputs. */
    @FunctionalInterface
    public interface AdapterEligibility {
        Eligibility check(CaptureRequest request);

        /** No adapter admitted — every kind fails closed. */
        static AdapterEligibility none() {
            return request -> Eligibility.NOT_ADMITTED;
        }
    }

    /**
     * Evaluates a capture request against the eligibility seam. Only an
     * ADMITTED adapter may produce bytes; every other outcome is denied.
     */
    public static boolean mayCapture(AdapterEligibility eligibility, CaptureRequest request) {
        Objects.requireNonNull(eligibility, "eligibility");
        Objects.requireNonNull(request, "request");
        try {
            return eligibility.check(request) == Eligibility.ADMITTED;
        } catch (RuntimeException ignored) {
            // A failed trusted decision cannot authorize capture. Do not expose
            // adapter error details, which may contain source or credential data.
            return false;
        }
    }
}
