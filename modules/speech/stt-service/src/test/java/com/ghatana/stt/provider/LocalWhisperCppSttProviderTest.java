package com.ghatana.stt.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.ArtifactContentReadReceipt;
import com.ghatana.media.runtime.MediaRuntimeContracts.Cancellation;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJobRequest;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSpeechToTextAdmission;
import com.ghatana.media.runtime.MediaSpeechToTextAdmission.Reason;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import com.ghatana.stt.local.LocalSpeechTestSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Synthetic install fixtures: proves profile/readiness/admission wiring, not real ASR quality. */
class LocalWhisperCppSttProviderTest {
    @TempDir Path dir;

    private static MediaArtifact artifact() {
        return new MediaArtifact("tenant-a", "principal-a", "artifact-a", "source.wav", "audio/wav", 1,
                "a".repeat(64), "local://source", "CONFIDENTIAL", Instant.now(),
                Instant.now().plusSeconds(60), Map.of());
    }

    private static MediaSpeechToTextAdmission.Request request(MediaSpeechToTextAdmission.Profile profile) {
        return new MediaSpeechToTextAdmission.Request(artifact().version().value(), profile.profileId(),
                profile.profileVersion(), profile.configurationDigest(),
                MediaSpeechToTextAdmission.LanguageMode.EXPLICIT, "en");
    }

    private LocalWhisperCppSttProvider provider(boolean pinExe) throws Exception {
        Path cli = LocalSpeechTestSupport.fakeCli(dir, "{\"transcription\":[]}", 0, "");
        Path modelDir = LocalSpeechTestSupport.syntheticWhisperInstall(dir, cli, pinExe);
        return new LocalWhisperCppSttProvider(
                LocalModelInstall.inspect(modelDir, LocalWhisperCppSttProvider.MODEL_KEY,
                        LocalModelManifest.Modality.SPEECH_TO_TEXT), cli, 1);
    }

    @Test
    void absentManifestLeavesTheProviderUnreadyWithNoProfileAndAdmissionStaysFailClosed() {
        var provider = new LocalWhisperCppSttProvider(LocalModelInstall.absent("test"), null, 1);
        assertThat(provider.ready()).isFalse();
        assertThat(provider.productionEligible()).isFalse();
        assertThat(provider.speechToTextProfile()).isEmpty();
        var fakeProfile = new MediaSpeechToTextAdmission.Request(artifact().version().value(), "p", "v",
                "sha256:" + "0".repeat(64), MediaSpeechToTextAdmission.LanguageMode.EXPLICIT, "en");
        var decision = MediaSpeechToTextAdmission.evaluate(fakeProfile, artifact(), null, null, null, null, true,
                true, Clock.systemUTC());
        assertThat(decision.reasons()).contains(Reason.PROFILE_ABSENT, Reason.RIGHTS_AUTHORITY_UNAVAILABLE);
    }

    @Test
    void verifiedManifestDoesNotEstablishQualityOrBypassRightsAndConsent() throws Exception {
        var provider = provider(true);
        assertThat(provider.ready()).isTrue();
        assertThat(provider.capabilities()).containsExactly(JobType.SPEECH_TO_TEXT);
        var profile = provider.speechToTextProfile().orElseThrow();
        assertThat(profile.qualification()).isEqualTo(MediaSpeechToTextAdmission.ProfileQualification.NOT_QUALIFIED);
        assertThat(profile.qualificationEvidenceRef()).isEmpty();
        assertThat(profile.timingDisposition()).isEqualTo(MediaSpeechToTextAdmission.TimingDisposition.PROVIDER_TIME_UNQUALIFIED);
        assertThat(profile.supportedLanguageTags()).containsExactly("en");
        // Artifact identity alone is not production eligibility.
        assertThat(provider.productionEligible()).isFalse();

        var decision = MediaSpeechToTextAdmission.evaluate(request(profile), artifact(), profile, null, null, null,
                true, true, Clock.systemUTC());
        assertThat(decision.disposition()).isEqualTo(MediaSpeechToTextAdmission.Disposition.NOT_ADMITTED);
        assertThat(decision.reasons()).contains(Reason.RIGHTS_AUTHORITY_UNAVAILABLE, Reason.CONSENT_NOT_ADMITTED)
                .contains(Reason.PROFILE_NOT_QUALIFIED, Reason.LANGUAGE_SUPPORT_UNVERIFIED,
                        Reason.TIMING_NOT_QUALIFIED, Reason.SOURCE_CLOCK_NOT_QUALIFIED)
                .doesNotContain(Reason.PROFILE_ABSENT, Reason.PROFILE_IDENTITY_MISMATCH, Reason.LANGUAGE_UNSUPPORTED);
    }

    @Test
    void unsupportedLanguageRemainsUnverifiedWithoutQualifiedProfile() throws Exception {
        var profile = provider(true).speechToTextProfile().orElseThrow();
        var hindi = new MediaSpeechToTextAdmission.Request(artifact().version().value(), profile.profileId(),
                profile.profileVersion(), profile.configurationDigest(),
                MediaSpeechToTextAdmission.LanguageMode.EXPLICIT, "hi");
        assertThat(MediaSpeechToTextAdmission.evaluate(hindi, artifact(), profile, null, null, null, true, true,
                Clock.systemUTC()).reasons()).contains(Reason.PROFILE_NOT_QUALIFIED, Reason.LANGUAGE_SUPPORT_UNVERIFIED);
        var auto = new MediaSpeechToTextAdmission.Request(artifact().version().value(), profile.profileId(),
                profile.profileVersion(), profile.configurationDigest(),
                MediaSpeechToTextAdmission.LanguageMode.AUTO_REQUESTED, "");
        assertThat(MediaSpeechToTextAdmission.evaluate(auto, artifact(), profile, null, null, null, true, true,
                Clock.systemUTC()).reasons()).contains(Reason.LANGUAGE_SUPPORT_UNVERIFIED);
    }

    @Test
    void weightsSwappedAfterStartupWithdrawTheProfile() throws Exception {
        var provider = provider(true);
        assertThat(provider.speechToTextProfile()).isPresent();
        Files.write(dir.resolve("whisper-large-v3-turbo/weights.bin"), "x".getBytes(),
                StandardOpenOption.APPEND);
        assertThat(provider.ready()).isFalse();
        assertThat(provider.speechToTextProfile()).isEmpty();

        byte[] source = LocalSpeechTestSupport.tinyWav16k();
        String digest = LocalSpeechTestSupport.sha(source);
        var artifact = new MediaArtifact("tenant-a", "principal-a", "artifact-a", "source.wav", "audio/wav",
                source.length, digest, "local://source", "CONFIDENTIAL", Instant.now(),
                Instant.now().plusSeconds(60), Map.of());
        var request = new ProcessingJobRequest("request-a", "tenant-a", "principal-a", "correlation-a",
                "artifact-a", artifact.version().value(), JobType.SPEECH_TO_TEXT, provider.providerId(),
                Map.of("languageIntent", Map.of("languageTag", "en")));
        Instant now = Instant.now();
        var authorization = new MediaSourceAuthorizationContracts.Evidence("rights", "decision", "tenant-a",
                "principal-a", "owner-a", "artifact-a", artifact.version(), digest, "speech_to_text",
                "transcription", provider.providerId(), provider.providerVersion(), ProcessingBoundary.LOCAL,
                "local", ProviderDataRetention.NONE, Set.of("speech_to_text"), Set.of("local"),
                Set.of(ProviderDataRetention.NONE), "rights-1", "policy-1", "policy-v1",
                MediaSourceAuthorizationContracts.SourceKind.ORIGINAL_NONHUMAN,
                MediaSourceAuthorizationContracts.HumanConsentDisposition.NOT_APPLICABLE_HUMAN_CONSENT,
                "", "source-clock-1", 0, now, now.plusSeconds(60));
        AtomicInteger sourceReads = new AtomicInteger();
        var context = new ProcessingContext(request, artifact, new Cancellation(), null, (target, maxBytes) -> {
            sourceReads.incrementAndGet();
            target.write(source);
            return new ArtifactContentReadReceipt(artifact.version(), digest, source.length);
        }, authorization);

        assertThatThrownBy(() -> provider.processAttempt(context, null).join())
                .hasMessageContaining("local whisper.cpp profile is no longer verified");
        assertThat(sourceReads).hasValue(0);
        provider.close();
    }

    @Test
    void executableThatDoesNotMatchThePinnedDigestIsNotUsable() throws Exception {
        Path cli = LocalSpeechTestSupport.fakeCli(dir, "{}", 0, "");
        Path modelDir = LocalSpeechTestSupport.syntheticWhisperInstall(dir, cli, true);
        Files.writeString(cli, "#!/bin/bash\necho tampered\n");
        var provider = new LocalWhisperCppSttProvider(
                LocalModelInstall.inspect(modelDir, LocalWhisperCppSttProvider.MODEL_KEY,
                        LocalModelManifest.Modality.SPEECH_TO_TEXT), cli, 1);
        assertThat(provider.ready()).isFalse();
        assertThat(provider.speechToTextProfile()).isEmpty();
    }

    @Test
    void executablePinIsRequiredAndReplacementWithdrawsLiveAndRestartedProfiles() throws Exception {
        var unpinned = provider(false);
        assertThat(unpinned.ready()).isFalse();
        assertThat(unpinned.speechToTextProfile()).isEmpty();

        Path cli = LocalSpeechTestSupport.fakeCli(dir, "{}", 0, "");
        Path modelDir = LocalSpeechTestSupport.syntheticWhisperInstall(dir, cli, true);
        var install = LocalModelInstall.inspect(modelDir, LocalWhisperCppSttProvider.MODEL_KEY,
                LocalModelManifest.Modality.SPEECH_TO_TEXT);
        var running = new LocalWhisperCppSttProvider(install, cli, 1);
        assertThat(running.ready()).isTrue();
        Files.writeString(cli, "#!/bin/bash\necho replaced-runtime\n");

        assertThat(running.ready()).isFalse();
        assertThat(running.speechToTextProfile()).isEmpty();
        var restarted = new LocalWhisperCppSttProvider(
                LocalModelInstall.inspect(modelDir, LocalWhisperCppSttProvider.MODEL_KEY,
                        LocalModelManifest.Modality.SPEECH_TO_TEXT), cli, 1);
        assertThat(restarted.ready()).isFalse();
        assertThat(restarted.speechToTextProfile()).isEmpty();
        running.close();
        restarted.close();
        unpinned.close();
    }

    @Test
    void environmentCompositionWithoutAModelRootIsUnavailable() {
        var provider = new LocalWhisperCppSttProvider(Map.of());
        assertThat(provider.ready()).isFalse();
        assertThat(provider.providerVersion()).isEqualTo("unavailable");
        provider.close();
    }

    @Test
    void tinySelectionIsExplicitAndRestrictedToDevelopment() throws Exception {
        String root = dir.toString();
        String key = LocalModelManifest.DEV_TINY_MODEL_KEY;
        for (String model : Set.of(LocalWhisperCppSttProvider.MODEL_KEY, key)) {
            Path modelDir = Files.createDirectories(dir.resolve("models").resolve(model));
            Files.writeString(modelDir.resolve("manifest.json"), "{}");
        }
        try (var normal = LocalWhisperCppSttProvider.fromEnvironment(Map.of("MEDIA_LOCAL_MODEL_ROOT", root));
             var tiny = LocalWhisperCppSttProvider.fromEnvironment(Map.of("MEDIA_LOCAL_MODEL_ROOT", root,
                     "MEDIA_WHISPER_DEV_MODEL_KEY", key, "MEDIA_RUNTIME_ENVIRONMENT", "dev"));
             var production = LocalWhisperCppSttProvider.fromEnvironment(Map.of("MEDIA_LOCAL_MODEL_ROOT", root,
                     "MEDIA_WHISPER_DEV_MODEL_KEY", key, "MEDIA_RUNTIME_ENVIRONMENT", "production", "MEDIA_PROFILE", "dev"));
             var unknown = LocalWhisperCppSttProvider.fromEnvironment(Map.of("MEDIA_LOCAL_MODEL_ROOT", root,
                     "MEDIA_WHISPER_DEV_MODEL_KEY", "../other", "MEDIA_PROFILE", "dev"))) {
            assertThat(normal.install().modelDir()).isEqualTo(dir.resolve("models/whisper-large-v3-turbo"));
            assertThat(tiny.install().modelDir()).isEqualTo(dir.resolve("models/" + key));
            assertThat(tiny.ready()).isFalse();
            assertThat(tiny.speechToTextProfile()).isEmpty();
            assertThat(production.install().detail()).contains("non-development");
            assertThat(unknown.install().detail()).contains("unknown");
        }
    }

    @Test
    void smallSelectionIsExplicitAndRestrictedToDevelopment() throws Exception {
        String key = LocalModelManifest.DEV_SMALL_MODEL_KEY;
        Path modelDir = Files.createDirectories(dir.resolve("models").resolve(key));
        Files.writeString(modelDir.resolve("manifest.json"), "{}");
        try (var dev = LocalWhisperCppSttProvider.fromEnvironment(Map.of("MEDIA_LOCAL_MODEL_ROOT", dir.toString(),
                     "MEDIA_WHISPER_DEV_MODEL_KEY", key, "MEDIA_RUNTIME_ENVIRONMENT", "dev"));
             var production = LocalWhisperCppSttProvider.fromEnvironment(Map.of("MEDIA_LOCAL_MODEL_ROOT", dir.toString(),
                     "MEDIA_WHISPER_DEV_MODEL_KEY", key, "MEDIA_RUNTIME_ENVIRONMENT", "production", "MEDIA_PROFILE", "dev"))) {
            assertThat(dev.install().modelDir()).isEqualTo(modelDir);
            assertThat(dev.ready()).isFalse();
            assertThat(dev.speechToTextProfile()).isEmpty();
            assertThat(production.install().detail()).contains("non-development");
        }
    }

    @Test
    void streamBindingIncludesTheVerifiedInstallAndExecutionConfiguration() throws Exception {
        Path cli = LocalSpeechTestSupport.fakeCli(dir, "{\"transcription\":[]}", 0, "");
        Path modelDir = LocalSpeechTestSupport.syntheticWhisperInstall(dir, cli, true);
        var install = LocalModelInstall.inspect(modelDir, LocalWhisperCppSttProvider.MODEL_KEY,
                LocalModelManifest.Modality.SPEECH_TO_TEXT);
        try (var first = new LocalWhisperCppSttProvider(install, cli, 1);
             var same = new LocalWhisperCppSttProvider(install, cli, 1);
             var changed = new LocalWhisperCppSttProvider(install, cli, 2)) {
            assertThat(first.streamConfigurationDigest()).matches("[0-9a-f]{64}")
                    .isEqualTo(same.streamConfigurationDigest()).isNotEqualTo(changed.streamConfigurationDigest());
            Files.writeString(cli, "changed executable");
            assertThat(first.streamConfigurationDigest()).isEmpty();
        }
    }
}
