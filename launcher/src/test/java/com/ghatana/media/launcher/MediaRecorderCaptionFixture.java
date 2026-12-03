package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaCaptionContracts.CaptionSegment;
import com.ghatana.media.runtime.MediaCaptionContracts.LanguageDisposition;
import com.ghatana.media.runtime.MediaCaptionContracts.MediaCaptionStore;
import com.ghatana.media.runtime.MediaCaptionContracts.ParentClockLookup;
import com.ghatana.media.runtime.MediaCaptionContracts.ParentVersionKind;
import com.ghatana.media.runtime.MediaCaptionContracts.Registered;
import com.ghatana.media.runtime.MediaCaptionContracts.RegistrationAuthority;
import com.ghatana.media.runtime.MediaCaptionContracts.RegistrationRequest;
import com.ghatana.media.runtime.MediaCaptionContracts.SegmentOrigin;
import com.ghatana.media.runtime.MediaCaptureSourceContracts.CaptureFinalizationReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.UploadStatus;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class MediaRecorderCaptionFixture {
    static final String TEXT = "Recorder caption";
    private static final String PURPOSE = "fixture-purpose";
    private static final String PARENT = "fixture-transcript-version";

    private MediaRecorderCaptionFixture() { }

    record Binding(MediaRecorderCaptionSource.Candidate candidate, String uploadKey, String uploadId,
                   MediaArtifactVersionReference artifact) {
        MediaDevCaptionRuntime.CaptionUseGate currentGate(MediaArtifactStore artifacts, AuthenticatedPrincipal actor) {
            return (tenant, principal, version) -> {
                if (!actor.tenantId().equals(tenant) || !actor.principalId().equals(principal)
                        || !candidate.matchesRegisteredArtifact(version, artifact)
                        || artifacts.findUploadReceipt(tenant, principal, uploadKey)
                                .filter(receipt -> receipt.session().uploadId().equals(uploadId))
                                .flatMap(receipt -> receipt.artifact())
                                .filter(actual -> candidate.matchesRegisteredArtifact(actual, artifact)).isEmpty()) {
                    throw new SecurityException("Exact current caption artifact registration is unavailable");
                }
                try (var captions = captionOwner()) {
                    var capture = candidate.capture();
                    var currentCapture = MediaRecorderCaptureFixture.readCurrent(capture, actor, PURPOSE);
                    if (captions.version(tenant, principal, candidate.caption().captionVersionId())
                            .filter(candidate.caption()::equals).isEmpty()
                            || currentCapture.find(capture.attempt().attemptIdentity(), capture.receiptRef(),
                                    capture.exactArtifactVersionRef(), actor, PURPOSE).isEmpty()) {
                        throw new SecurityException("Exact current caption source and fixture approval are unavailable");
                    }
                } catch (RuntimeException denied) {
                    throw denied;
                } catch (Exception failure) {
                    throw new IllegalStateException("Canonical caption owner unavailable", failure);
                }
            };
        }
    }

    static Binding register(MediaArtifactStore artifacts, AuthenticatedPrincipal actor,
                            CaptureFinalizationReceipt capture, MediaCanonicalJobSubmitRequest.ProjectRevisionRef target)
            throws Exception {
        var version = capture.exactArtifactVersionRef();
        var time = capture.attempt().encodedOutput().clockMapping();
        long rate = time.encodedTimebaseOrSampleRate().numerator();
        assertThat(time.encodedTimebaseOrSampleRate().denominator()).isEqualTo(1);
        long duration = time.encodedInterval().endExclusive();
        var request = new RegistrationRequest("recorder-caption", version.artifactId(), version.versionId(),
                ParentVersionKind.TRANSCRIPT_VERSION, PARENT, time.clockDomainRef(), rate, duration,
                LanguageDisposition.DECLARED_BY_USER, Optional.of("en-US"),
                List.of(CaptionSegment.of("caption-1", TEXT, rate, rate * 2, SegmentOrigin.USER_EDITED)),
                Optional.of(PURPOSE));
        var currentCapture = MediaRecorderCaptureFixture.readCurrent(capture, actor, PURPOSE);
        var exactSource = artifacts.artifact(actor.tenantId(), version).orElseThrow();
        // The fixture supplies typed parent-clock and policy decisions. The caption and capture owners persist receipts.
        try (var captions = captionOwner()) {
            var registered = (Registered) captions.register(actor.tenantId(), actor.principalId(), request,
                    check -> check.tenantId().equals(actor.tenantId()) && check.principalId().equals(actor.principalId())
                            && check.sourceArtifactId().equals(version.artifactId())
                            && check.sourceArtifactVersionId().equals(version.versionId())
                            && check.parentVersionKind() == ParentVersionKind.TRANSCRIPT_VERSION
                            && PARENT.equals(check.parentVersionId())
                            ? RegistrationAuthority.Decision.ADMITTED : RegistrationAuthority.Decision.DENIED,
                    (kind, parent, id, exactVersion) -> kind == ParentVersionKind.TRANSCRIPT_VERSION
                            && PARENT.equals(parent) && version.artifactId().equals(id) && version.versionId().equals(exactVersion)
                            ? Optional.of(new ParentClockLookup.ParentFacts(time.clockDomainRef(), rate, duration))
                            : Optional.empty());
            var caption = captions.version(actor.tenantId(), actor.principalId(), registered.captionVersionId()).orElseThrow();
            assertThat(caption.registrationReceiptId()).isEqualTo(registered.registrationReceiptId());
            assertThatThrownBy(() -> MediaRecorderCaptionSource.prepare(caption, capture, exactSource, target,
                    (selected, encoded, source, project) -> false)).isInstanceOf(SecurityException.class);
            var candidate = MediaRecorderCaptionSource.prepare(caption, capture, exactSource, target,
                    (selected, encoded, source, project) -> caption.equals(selected) && capture.equals(encoded)
                            && exactSource.equals(source) && target.equals(project)
                            && currentCapture.find(capture.attempt().attemptIdentity(), capture.receiptRef(), version,
                                    actor, PURPOSE).isPresent());
            String key = "recorder-caption:" + caption.captionVersionId() + ":1";
            var upload = new UploadRequest(actor.tenantId(), actor.principalId(), "recorder-caption.vtt", "text/vtt",
                    candidate.bytes().length, candidate.sha256(), exactSource.classification(), Duration.ofHours(1),
                    Map.of("recorderCaption", candidate.registrationLineage(), "purpose", PURPOSE), exactSource.expiresAt());
            var session = artifacts.begin(upload, key);
            if (session.status() == UploadStatus.OPEN) {
                artifacts.append(actor.tenantId(), actor.principalId(), session.uploadId(), 0, candidate.bytes());
                artifacts.complete(actor.tenantId(), actor.principalId(), session.uploadId());
            }
            var receipt = artifacts.findUploadReceipt(actor.tenantId(), actor.principalId(), key).orElseThrow();
            assertThat(receipt.session().uploadId()).isEqualTo(session.uploadId());
            var artifact = receipt.artifact().orElseThrow();
            var exactCaption = MediaArtifactVersionReference.from(artifact);
            assertThat(candidate.matchesRegisteredArtifact(artifact, exactCaption)).isTrue();
            return new Binding(candidate, key, session.uploadId(), exactCaption);
        }
    }

    private static MediaCaptionStore captionOwner() throws ReflectiveOperationException {
        return (MediaCaptionStore) Class.forName(
                "com.ghatana.media.provider.aws.PostgresqlMediaCaptionStore").getConstructor().newInstance();
    }
}
