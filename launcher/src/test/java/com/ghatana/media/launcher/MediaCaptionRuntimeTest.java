package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaCaptionContracts.CaptionSegment;
import com.ghatana.media.runtime.MediaCaptionContracts.CaptionVersionSnapshot;
import com.ghatana.media.runtime.MediaCaptionContracts.LanguageDisposition;
import com.ghatana.media.runtime.MediaCaptionContracts.MediaCaptionStore;
import com.ghatana.media.runtime.MediaCaptionContracts.ParentClockLookup;
import com.ghatana.media.runtime.MediaCaptionContracts.ParentVersionKind;
import com.ghatana.media.runtime.MediaCaptionContracts.Registered;
import com.ghatana.media.runtime.MediaCaptionContracts.RegistrationAuthority;
import com.ghatana.media.runtime.MediaCaptionContracts.RegistrationError;
import com.ghatana.media.runtime.MediaCaptionContracts.RegistrationRequest;
import com.ghatana.media.runtime.MediaCaptionContracts.RegistrationResult;
import com.ghatana.media.runtime.MediaCaptionContracts.Rejected;
import com.ghatana.media.runtime.MediaCaptionContracts.SegmentOrigin;
import com.ghatana.media.runtime.MediaSourceRightsAdministration;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.SourceRecord;
import com.ghatana.media.runtime.MediaTranscriptContracts.MediaTranscriptStore;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptDraft;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptRevision;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptSegment;
import com.ghatana.media.runtime.MediaTranscriptContracts.TranscriptSegmentTiming;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Registration authority, parent-clock and runtime wiring coverage for caption versions. */
class MediaCaptionRuntimeTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-30T12:00:00Z"), ZoneOffset.UTC);

    private static SourceRecord record(String version, String principal, boolean revoked, boolean expired,
                                       java.util.Set<String> operations) {
        return record("tenant-1", "artifact-1", version, principal, revoked, expired, operations);
    }

    private static SourceRecord record(String tenantId, String artifactId, String version, String principal,
                                       boolean revoked, boolean expired, java.util.Set<String> operations) {
        String digest = version != null && version.matches("sha256:[0-9a-f]{64}")
                ? version.substring("sha256:".length()) : "a".repeat(64);
        return new SourceRecord(tenantId, artifactId, version, digest, principal, principal,
                com.ghatana.media.runtime.MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                com.ghatana.media.runtime.MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", operations, Set.of("captions"), Set.of("local"),
                Set.of(com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.NONE),
                "clock-evidence", "provenance", principal, Instant.parse("2026-10-29T00:00:00Z"),
                expired ? Instant.parse("2026-10-30T00:00:00Z") : Instant.parse("2027-01-01T00:00:00Z"),
                1, revoked ? Instant.parse("2026-10-30T01:00:00Z") : null);
    }

    private static MediaSourceRightsAdministration rights(List<SourceRecord> records) {
        return new MediaSourceRightsAdministration() {
            @Override public String administrationId() { return "test-rights"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return true; }
            @Override public SourceRecord register(RegisterRequest request,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<SourceRecord> record(String tenantId, String artifactId, String sourceVersion) {
                return records.stream().filter(r -> r.sourceVersion().equals(sourceVersion)).findFirst();
            }
            @Override public List<SourceRecord> currentRecords(String tenantId, String artifactId) { return records; }
            @Override public Optional<SourceRecord> revoke(String tenantId, String artifactId, String sourceVersion,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
                    String correlationId) { return Optional.empty(); }
        };
    }

    private static RegistrationRequest request(String id, ParentVersionKind kind, String parent) {
        return new RegistrationRequest(id, "artifact-1", "sha256:" + "a".repeat(64), kind, parent,
                "clock.v1", 90_000, 9_000_000, LanguageDisposition.DECLARED_BY_USER, Optional.of("en"),
                List.of(CaptionSegment.of("seg-1", "hi", 10, 900, SegmentOrigin.USER_EDITED)), Optional.empty());
    }

    @Test
    void authorityAdmitsOnlyCurrentScopedRecordWithOperation() {
        var admitted = new MediaCaptionRegistrationAuthority(
                rights(List.of(record("sha256:" + "a".repeat(64), "principal-1", false, false,
                        Set.of("caption_version_write")))), CLOCK);
        var check = new RegistrationAuthority.AuthorityCheck("tenant-1", "principal-1", "artifact-1",
                "sha256:" + "a".repeat(64), ParentVersionKind.TRANSCRIPT_VERSION, "transcript-1");
        assertThat(admitted.check(check)).isEqualTo(RegistrationAuthority.Decision.ADMITTED);

        var deniedScope = new MediaCaptionRegistrationAuthority(
                rights(List.of(record("sha256:" + "a".repeat(64), "principal-1", false, false,
                        Set.of("speech_to_text")))), CLOCK);
        assertThat(deniedScope.check(check)).isEqualTo(RegistrationAuthority.Decision.DENIED);

        var deniedPrincipal = new MediaCaptionRegistrationAuthority(
                rights(List.of(record("sha256:" + "a".repeat(64), "other", false, false,
                        Set.of("caption_version_write")))), CLOCK);
        assertThat(deniedPrincipal.check(check)).isEqualTo(RegistrationAuthority.Decision.DENIED);

        var revoked = new MediaCaptionRegistrationAuthority(
                rights(List.of(record("sha256:" + "a".repeat(64), "principal-1", true, false,
                        Set.of("caption_version_write")))), CLOCK);
        assertThat(revoked.check(check)).isEqualTo(RegistrationAuthority.Decision.DENIED);

        var staleVersion = new MediaCaptionRegistrationAuthority(
                rights(List.of(record("sha256:" + "b".repeat(64), "principal-1", false, false,
                        Set.of("caption_version_write")))), CLOCK);
        assertThat(staleVersion.check(check)).isEqualTo(RegistrationAuthority.Decision.DENIED);

        var wrongTenant = new MediaCaptionRegistrationAuthority(rights(List.of(record(
                "tenant-other", "artifact-1", "sha256:" + "a".repeat(64), "principal-1", false, false,
                Set.of("caption_version_write")))), CLOCK);
        assertThat(wrongTenant.check(check)).isEqualTo(RegistrationAuthority.Decision.DENIED);

        var wrongArtifact = new MediaCaptionRegistrationAuthority(rights(List.of(record(
                "tenant-1", "artifact-other", "sha256:" + "a".repeat(64), "principal-1", false, false,
                Set.of("caption_version_write")))), CLOCK);
        assertThat(wrongArtifact.check(check)).isEqualTo(RegistrationAuthority.Decision.DENIED);

        var unavailable = new MediaCaptionRegistrationAuthority(new MediaSourceRightsAdministration() {
            @Override public String administrationId() { return "down"; }
            @Override public boolean ready() { return false; }
            @Override public boolean productionEligible() { return false; }
            @Override public SourceRecord register(RegisterRequest r,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal a) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<SourceRecord> record(String t, String a, String v) { return Optional.empty(); }
            @Override public Optional<SourceRecord> revoke(String t, String a, String v,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal au,
                    String c) { return Optional.empty(); }
        }, CLOCK);
        assertThat(unavailable.check(check)).isEqualTo(RegistrationAuthority.Decision.UNAVAILABLE);
    }

    @Test
    void transcriptParentClockRequiresExactBoundVersionInScope() {
        MediaTranscriptStore transcripts = new MediaTranscriptStore() {
            @Override public TranscriptRevision append(TranscriptDraft draft) { throw new UnsupportedOperationException(); }
            @Override public List<TranscriptRevision> revisions(String t, String i) { return List.of(); }
            @Override public List<TranscriptRevision> revisions(String t, String p, String i) { return List.of(); }
            @Override public Optional<TranscriptRevision> revisionByVersionRef(String t, String p, String ref) {
                if (!Set.of("transcript:v1:exact", "transcript:v1:wrong-tenant",
                        "transcript:v1:wrong-principal").contains(ref)) return Optional.empty();
                String returnedTenant = "transcript:v1:wrong-tenant".equals(ref) ? "tenant-other" : t;
                String returnedPrincipal = "transcript:v1:wrong-principal".equals(ref) ? "principal-other" : p;
                var draft = new TranscriptDraft(returnedTenant, returnedPrincipal, "transcript-1", "artifact-1", "sha256:" + "a".repeat(64), "a".repeat(64),
                        "job-1", "profile-1", "provider-1", "model-1", "en", "SOURCE_TICKS", "hello",
                        "consent-1", "rights-1", "policy-1", "purpose-1", "captions",
                        List.of(new TranscriptSegment("s1", "hello", "RECOGNIZED",
                                TranscriptSegmentTiming.sourceTicks(10, 900, "clock.v1", 90_000, 9_000_000))));
                return Optional.of(new TranscriptRevision(draft, 3, 0, "ADMITTED"));
            }
            @Override public boolean productionEligible() { return true; }
            @Override public boolean ready() { return true; }
            @Override public void close() { }
        };
        var lookup = new MediaCaptionParentClockLookup("tenant-1", "principal-1", transcripts,
                new MediaCaptionRuntimeTest.FakeCaptionStore());
        var facts = lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact",
                "artifact-1", "sha256:" + "a".repeat(64));
        assertThat(facts).isPresent();
        assertThat(facts.get().sourceClockId()).isEqualTo("clock.v1");
        assertThat(facts.get().ticksPerSecond()).isEqualTo(90_000);
        // The transcript aggregate id is not a version identity and never resolves a parent.
        assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript-1",
                "artifact-1", "sha256:" + "a".repeat(64))).isEmpty();
        assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact",
                "artifact-1", "sha256:" + "b".repeat(64))).isEmpty();
        assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:other",
                "artifact-1", "sha256:" + "a".repeat(64))).isEmpty();
        assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:wrong-tenant",
                "artifact-1", "sha256:" + "a".repeat(64))).isEmpty();
        assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:wrong-principal",
                "artifact-1", "sha256:" + "a".repeat(64))).isEmpty();
    }

    @Test
    void transcriptParentClockFailsClosedWhenStoreCannotProveExactVersion() {
        MediaTranscriptStore transcripts = new MediaTranscriptStore() {
            @Override public TranscriptRevision append(TranscriptDraft draft) { throw new UnsupportedOperationException(); }
            @Override public List<TranscriptRevision> revisions(String t, String i) { return List.of(); }
            @Override public boolean productionEligible() { return true; }
            @Override public boolean ready() { return true; }
            @Override public void close() { }
        };
        var lookup = new MediaCaptionParentClockLookup("tenant-1", "principal-1", transcripts,
                new MediaCaptionRuntimeTest.FakeCaptionStore());
        assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact",
                "artifact-1", "sha256:" + "a".repeat(64))).isEmpty();
        var noStore = new MediaCaptionParentClockLookup("tenant-1", "principal-1", null,
                new MediaCaptionRuntimeTest.FakeCaptionStore());
        assertThat(noStore.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact",
                "artifact-1", "sha256:" + "a".repeat(64))).isEmpty();
    }

    @Test
    void transcriptParentReadFailureRejectsCaptionRegistrationAsSourceNotReady() {
        MediaTranscriptStore unavailable = new MediaTranscriptStore() {
            @Override public TranscriptRevision append(TranscriptDraft draft) {
                throw new UnsupportedOperationException();
            }
            @Override public List<TranscriptRevision> revisions(String t, String i) { return List.of(); }
            @Override public Optional<TranscriptRevision> revisionByVersionRef(String t, String p, String ref) {
                throw new IllegalStateException("transcript store unavailable");
            }
            @Override public boolean productionEligible() { return true; }
            @Override public boolean ready() { return true; }
            @Override public void close() { }
        };
        var store = new FakeCaptionStore();
        var runtime = new MediaCaptionRuntime(store,
                rights(List.of(record("sha256:" + "a".repeat(64), "principal-1", false, false,
                        Set.of("caption_version_write")))), unavailable, CLOCK);

        RegistrationResult result = runtime.register("tenant-1", "principal-1",
                request("parent-read-failure", ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact"));

        assertThat(result).isInstanceOf(Rejected.class);
        assertThat(((Rejected) result).error()).isEqualTo(RegistrationError.SOURCE_NOT_READY);
        assertThat(((Rejected) result).retryable()).isTrue();
    }

    @Test
    void transcriptParentClockRequiresAdmittedImmutableRevision() {
        String sourceVersion = "sha256:" + "a".repeat(64);
        var draft = new TranscriptDraft("tenant-1", "principal-1", "transcript-1", "artifact-1",
                sourceVersion, "a".repeat(64), "job-1", "profile-1", "provider-1", "model-1", "en",
                "SOURCE_TICKS", "hello", "consent-1", "rights-1", "policy-1", "purpose-1", "captions",
                List.of(new TranscriptSegment("s1", "hello", "RECOGNIZED",
                        TranscriptSegmentTiming.sourceTicks(10, 900, "clock.v1", 90_000, 9_000_000))));
        for (String status : List.of("CANDIDATE", "NOT_ADMITTED", "UNKNOWN", "FUTURE_STATUS")) {
            MediaTranscriptStore transcripts = new MediaTranscriptStore() {
                @Override public TranscriptRevision append(TranscriptDraft ignored) {
                    throw new UnsupportedOperationException();
                }
                @Override public List<TranscriptRevision> revisions(String t, String i) { return List.of(); }
                @Override public Optional<TranscriptRevision> revisionByVersionRef(String t, String p, String ref) {
                    return Optional.of(new TranscriptRevision(draft, 1, 0, status));
                }
                @Override public boolean productionEligible() { return true; }
                @Override public boolean ready() { return true; }
                @Override public void close() { }
            };
            var lookup = new MediaCaptionParentClockLookup("tenant-1", "principal-1", transcripts,
                    new FakeCaptionStore());

            assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact",
                    "artifact-1", sourceVersion)).as(status).isEmpty();
        }

        MediaTranscriptStore admitted = new MediaTranscriptStore() {
            @Override public TranscriptRevision append(TranscriptDraft ignored) {
                throw new UnsupportedOperationException();
            }
            @Override public List<TranscriptRevision> revisions(String t, String i) { return List.of(); }
            @Override public Optional<TranscriptRevision> revisionByVersionRef(String t, String p, String ref) {
                return Optional.of(new TranscriptRevision(draft, 1, 0, "ADMITTED"));
            }
            @Override public boolean productionEligible() { return true; }
            @Override public boolean ready() { return true; }
            @Override public void close() { }
        };
        var lookup = new MediaCaptionParentClockLookup("tenant-1", "principal-1", admitted,
                new FakeCaptionStore());
        assertThat(lookup.resolve(ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact",
                "artifact-1", sourceVersion)).isPresent();
    }

    @Test
    void correctionCannotRegisterAgainstExactTranscriptVersionWithMixedSourceClocks() {
        String sourceVersion = "sha256:" + "a".repeat(64);
        MediaTranscriptStore transcripts = new MediaTranscriptStore() {
            @Override public TranscriptRevision append(TranscriptDraft draft) {
                throw new UnsupportedOperationException();
            }
            @Override public List<TranscriptRevision> revisions(String t, String i) { return List.of(); }
            @Override public List<TranscriptRevision> revisions(String t, String p, String i) { return List.of(); }
            @Override public Optional<TranscriptRevision> revisionByVersionRef(String t, String p, String ref) {
                if (!"transcript:v1:exact".equals(ref)) return Optional.empty();
                var draft = new TranscriptDraft(t, p, "transcript-1", "artifact-1", sourceVersion,
                        "a".repeat(64), "job-1", "profile-1", "provider-1", "model-1", "en",
                        "SOURCE_TICKS", "hello world", "consent-1", "rights-1", "policy-1",
                        "purpose-1", "captions", List.of(
                                new TranscriptSegment("s1", "hello", "RECOGNIZED",
                                        TranscriptSegmentTiming.sourceTicks(10, 400, "clock.v1", 90_000, 9_000_000)),
                                new TranscriptSegment("s2", "world", "RECOGNIZED",
                                        TranscriptSegmentTiming.sourceTicks(500, 900, "clock.v2", 90_000, 9_000_000))));
                return Optional.of(new TranscriptRevision(draft, 2, 0, "ADMITTED"));
            }
            @Override public boolean productionEligible() { return true; }
            @Override public boolean ready() { return true; }
            @Override public void close() { }
        };
        var store = new FakeCaptionStore();
        var runtime = new MediaCaptionRuntime(store,
                rights(List.of(record(sourceVersion, "principal-1", false, false,
                        Set.of("caption_version_write")))), transcripts, CLOCK);
        RegistrationRequest correction = new RegistrationRequest("correction-1", "artifact-1", sourceVersion,
                ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact", "clock.v1", 90_000, 9_000_000,
                LanguageDisposition.DECLARED_BY_USER, Optional.of("en"),
                List.of(CaptionSegment.of("s1", "corrected text", 10, 900, SegmentOrigin.USER_EDITED)),
                Optional.empty());

        RegistrationResult result = runtime.register("tenant-1", "principal-1", correction);

        assertThat(result).isInstanceOf(Rejected.class);
        assertThat(((Rejected) result).error()).isEqualTo(RegistrationError.SOURCE_NOT_READY);
        assertThat(((Rejected) result).retryable()).isTrue();
        assertThat(store.lastAuthority.parentVersionId()).isEqualTo("transcript:v1:exact");
    }

    @Test
    void captionSegmentCannotExtendPastBoundSourceDuration() {
        RegistrationRequest atSourceEnd = new RegistrationRequest(
                "source-end-boundary", "artifact-1", "sha256:" + "a".repeat(64),
                ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact", "clock.v1",
                90_000, 9_000_000, LanguageDisposition.DECLARED_BY_USER, Optional.of("en"),
                List.of(CaptionSegment.of("seg-end", "last word", 8_999_000, 9_000_000,
                        SegmentOrigin.USER_EDITED)), Optional.empty());

        assertThat(atSourceEnd.captionSegments().getFirst().endTick()).isEqualTo(9_000_000);
        assertThatThrownBy(() -> new RegistrationRequest(
                "past-source-end", "artifact-1", "sha256:" + "a".repeat(64),
                ParentVersionKind.TRANSCRIPT_VERSION, "transcript:v1:exact", "clock.v1",
                90_000, 9_000_000, LanguageDisposition.DECLARED_BY_USER, Optional.of("en"),
                List.of(CaptionSegment.of("seg-past-end", "out of range", 8_999_000, 9_000_001,
                        SegmentOrigin.USER_EDITED)), Optional.empty()))
                .isInstanceOf(com.ghatana.media.runtime.MediaCaptionContracts.CaptionRegistrationException.class)
                .hasMessageContaining("CAPTION_ALIGNMENT_REQUIRED");
    }

    @Test
    void optionalTranscriptParentStoreMustBeUnambiguousAndProductionEligible() {
        MediaTranscriptStore unavailable = new TestTranscriptStore(false, true);
        MediaTranscriptStore development = new TestTranscriptStore(true, false);
        MediaTranscriptStore canonical = new TestTranscriptStore(true, true);

        assertThat(MediaCaptionRuntime.selectOptionalTranscriptStore(
                List.of(unavailable, development), false)).isSameAs(development);
        assertThat(MediaCaptionRuntime.selectOptionalTranscriptStore(
                List.of(development), true)).isNull();
        assertThat(MediaCaptionRuntime.selectOptionalTranscriptStore(
                List.of(development, canonical), true)).isSameAs(canonical);
        assertThatThrownBy(() -> MediaCaptionRuntime.selectOptionalTranscriptStore(
                List.of(development, canonical), false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at most one eligible Media caption transcript store");
    }

    @Test
    void captionVersionParentClockReadsOwnStoreAndRegistrationPassesThrough() {
        var store = new FakeCaptionStore();
        var runtime = new MediaCaptionRuntime(store,
                rights(List.of(record("sha256:" + "a".repeat(64), "principal-1", false, false,
                        Set.of("caption_version_write")))), null, CLOCK);
        RegistrationResult result = runtime.register("tenant-1", "principal-1",
                request("req-1", ParentVersionKind.CAPTION_VERSION, "capv-parent"));
        assertThat(result).isInstanceOf(Registered.class);
        assertThat(store.lastLookup).isNotNull();
        assertThat(store.lastLookup.kind).isEqualTo(ParentVersionKind.CAPTION_VERSION);
        assertThat(store.lastAuthority).isNotNull();
    }

    @Test
    void rejectedOutcomesPropagateTypedErrors() {
        var store = new FakeCaptionStore();
        store.next = new Rejected("req-9", "f".repeat(64), RegistrationError.IDEMPOTENCY_CONFLICT, false);
        var runtime = new MediaCaptionRuntime(store,
                rights(List.of(record("sha256:" + "a".repeat(64), "principal-1", false, false,
                        Set.of("caption_version_write")))), null, CLOCK);
        RegistrationResult result = runtime.register("tenant-1", "principal-1",
                request("req-9", ParentVersionKind.CAPTION_VERSION, "capv-parent"));
        assertThat(((Rejected) result).error()).isEqualTo(RegistrationError.IDEMPOTENCY_CONFLICT);
    }

    @Test
    void captionVersionListingRechecksCurrentSourceRightsAfterRevocation() {
        var current = new ArrayList<>(List.of(record("sha256:" + "a".repeat(64), "principal-1",
                false, false, Set.of("caption_version_write"))));
        var store = new FakeCaptionStore();
        var runtime = new MediaCaptionRuntime(store, rights(current), null, CLOCK);

        assertThat(runtime.versions("tenant-1", "principal-1", "artifact-1", "sha256:" + "a".repeat(64)))
                .isEmpty();
        current.clear();
        current.add(record("sha256:" + "a".repeat(64), "principal-1", true, false,
                Set.of("caption_version_write")));

        assertThatThrownBy(() -> runtime.versions("tenant-1", "principal-1", "artifact-1",
                "sha256:" + "a".repeat(64)))
                .isInstanceOfSatisfying(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(
                                com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED));
    }

    @Test
    void exactCaptionVersionReadRechecksRevocationAndFailsClosedOnAmbiguousOrUnavailableRights() {
        var current = new ArrayList<>(List.of(record("sha256:" + "a".repeat(64), "principal-1",
                false, false, Set.of("caption_version_write"))));
        var store = new FakeCaptionStore();
        store.exactVersion = versionSnapshot();
        var runtime = new MediaCaptionRuntime(store, rights(current), null, CLOCK);

        assertThat(runtime.version("tenant-1", "principal-1", "capv-1")).contains(store.exactVersion);

        current.clear();
        current.add(record("sha256:" + "a".repeat(64), "principal-1",
                true, false, Set.of("caption_version_write")));
        assertThatThrownBy(() -> runtime.version("tenant-1", "principal-1", "capv-1"))
                .isInstanceOfSatisfying(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(
                                com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.Reason.POLICY_DENIED));

        var admitted = record("sha256:" + "a".repeat(64), "principal-1", false, false,
                Set.of("caption_version_write"));
        current.clear();
        current.add(admitted);
        current.add(admitted);
        assertThatThrownBy(() -> runtime.version("tenant-1", "principal-1", "capv-1"))
                .isInstanceOfSatisfying(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(
                                com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE));

        MediaSourceRightsAdministration unavailable = new MediaSourceRightsAdministration() {
            @Override public String administrationId() { return "unavailable-rights"; }
            @Override public boolean ready() { return false; }
            @Override public boolean productionEligible() { return false; }
            @Override public SourceRecord register(RegisterRequest request,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated) {
                throw new UnsupportedOperationException();
            }
            @Override public Optional<SourceRecord> record(String tenantId, String artifactId, String sourceVersion) {
                return Optional.empty();
            }
            @Override public List<SourceRecord> currentRecords(String tenantId, String artifactId) {
                throw new IllegalStateException("unavailable authority must not be read");
            }
            @Override public Optional<SourceRecord> revoke(String tenantId, String artifactId, String sourceVersion,
                    com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal authenticated,
                    String correlationId) { return Optional.empty(); }
        };
        var unavailableRuntime = new MediaCaptionRuntime(store, unavailable, null, CLOCK);
        assertThatThrownBy(() -> unavailableRuntime.version("tenant-1", "principal-1", "capv-1"))
                .isInstanceOfSatisfying(com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(
                                com.ghatana.media.runtime.MediaCapabilityNotAdmittedException.Reason.PROVIDER_UNAVAILABLE));
    }

    private static CaptionVersionSnapshot versionSnapshot() {
        return new CaptionVersionSnapshot("req-1", "f".repeat(64), "capv-1", "capreg-1", "artifact-1",
                "sha256:" + "a".repeat(64), ParentVersionKind.CAPTION_VERSION, "capv-parent", "clock.v1",
                90_000, 9_000_000, LanguageDisposition.DECLARED_BY_USER, Optional.of("en"),
                List.of(CaptionSegment.of("seg-1", "caption text", 10, 900, SegmentOrigin.USER_EDITED)),
                Optional.empty(), 1);
    }

    static final class FakeCaptionStore implements MediaCaptionStore {
        RegistrationResult next = new Registered("req-1", "f".repeat(64), "capv-1", "capreg-1",
                "artifact-1", "sha256:" + "a".repeat(64), ParentVersionKind.CAPTION_VERSION,
                "capv-parent", LanguageDisposition.DECLARED_BY_USER, "clock.v1", 1);
        RegistrationAuthority.AuthorityCheck lastAuthority;
        LookupCall lastLookup;
        List<Registered> stored = new ArrayList<>();
        CaptionVersionSnapshot exactVersion;

        record LookupCall(ParentVersionKind kind, String parentId, String sourceId, String versionId) { }

        @Override public RegistrationResult register(String t, String p, RegistrationRequest request,
                RegistrationAuthority authority, ParentClockLookup parentLookup) {
            lastAuthority = new RegistrationAuthority.AuthorityCheck(t, p, request.sourceArtifactId(),
                    request.sourceArtifactVersionId(), request.parentVersionKind(), request.parentVersionId());
            var facts = parentLookup.resolve(request.parentVersionKind(), request.parentVersionId(),
                    request.sourceArtifactId(), request.sourceArtifactVersionId());
            if (facts.isEmpty()) {
                return new Rejected(request.requestId(), null, RegistrationError.SOURCE_NOT_READY, true);
            }
            return next;
        }
        @Override public List<Registered> versions(String t, String p, String a, String v) { return stored; }
        @Override public Optional<CaptionVersionSnapshot> version(String t, String p, String id) {
            return Optional.ofNullable(exactVersion);
        }
        @Override public Optional<ParentClockLookup.ParentFacts> parentClock(String t, String p,
                String captionVersionId, String sourceArtifactId, String sourceArtifactVersionId) {
            lastLookup = new LookupCall(ParentVersionKind.CAPTION_VERSION, captionVersionId,
                    sourceArtifactId, sourceArtifactVersionId);
            return Optional.of(new ParentClockLookup.ParentFacts("clock.v1", 90_000, 9_000_000));
        }
        @Override public boolean ready() { return true; }
        @Override public boolean productionEligible() { return true; }
        @Override public void close() { }
    }

    private static final class TestTranscriptStore implements MediaTranscriptStore {
        private final boolean ready;
        private final boolean productionEligible;

        private TestTranscriptStore(boolean ready, boolean productionEligible) {
            this.ready = ready;
            this.productionEligible = productionEligible;
        }

        @Override public TranscriptRevision append(TranscriptDraft draft) {
            throw new UnsupportedOperationException();
        }
        @Override public List<TranscriptRevision> revisions(String tenantId, String transcriptId) {
            return List.of();
        }
        @Override public boolean ready() { return ready; }
        @Override public boolean productionEligible() { return productionEligible; }
        @Override public void close() { }
    }
}
