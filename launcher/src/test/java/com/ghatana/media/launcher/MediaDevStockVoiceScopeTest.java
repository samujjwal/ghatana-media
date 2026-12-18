package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevStockVoiceScopeTest {
    @TempDir Path directory;
    private static final String PURPOSE = "media.dev.speech.synthesize.v1";

    @Test
    void offeredLanguagesRequireBothVerifiedLanguageAndAnAvailableVoice() {
        var verified = java.util.Set.of("en", "es");
        assertThat(MediaDevSpeechRuntime.offeredVoiceLanguages(verified, java.util.Set.of("af_heart", "bf_emma")))
                .containsExactly("en");
        assertThat(MediaDevSpeechRuntime.offeredVoiceLanguages(verified, java.util.Set.of("af_heart", "ef_dora")))
                .containsExactly("en", "es");
        assertThat(MediaDevSpeechRuntime.offeredVoiceLanguages(java.util.Set.of("en"), java.util.Set.of("ef_dora", "xx_unknown")))
                .isEmpty();
    }

    private static MediaDevProjectRenderRuntime.RegistrationContext context(String tenant, String principal, String workspace) {
        return new MediaDevProjectRenderRuntime.RegistrationContext(
                new AuthenticatedPrincipal(tenant, principal, Instant.EPOCH), workspace, "request",
                ignored -> { throw new AssertionError("stock policy does not grant workspace membership"); });
    }

    @Test
    void genericAllowedDecisionCannotAuthorizeStockAndStaleFilesFailClosed() throws Exception {
        LocalModelInstall install = StockVoiceInstallFixture.create(directory);
        assertThat(install.usable()).isTrue();
        MediaDevSpeechRuntime.SpeechRightsGate generic = (tenant, principal, operation, source) ->
                new MediaDevSpeechRuntime.SpeechRightsGate.Decision(
                        MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED, "", "dev-lane:no-source-artifact");
        var ctx = context("tenant", "principal", "workspace");
        assertThat(MediaDevSpeechRuntime.stockVoiceDecision(ctx, generic, install, "ef_dora", "es", PURPOSE).outcome())
                .isEqualTo(MediaDevSpeechRuntime.SpeechRightsGate.Outcome.UNAVAILABLE);
        assertThat(MediaDevStockVoicePolicy.decide(true, ctx, install, "ef_dora", "es", PURPOSE).outcome())
                .isEqualTo(MediaDevSpeechRuntime.SpeechRightsGate.Outcome.UNAVAILABLE);
        assertThat(MediaDevStockVoicePolicy.decide(false, ctx, install, "ef_dora", "es", PURPOSE).outcome())
                .isEqualTo(MediaDevSpeechRuntime.SpeechRightsGate.Outcome.UNAVAILABLE);
        var testGate = StockVoiceInstallFixture.gate();
        var original = MediaDevSpeechRuntime.stockVoiceDecision(ctx, testGate, install, "ef_dora", "es", MediaDevDubbingRuntime.DUB_PURPOSE);
        assertThat(original.outcome()).isEqualTo(MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED);
        Files.writeString(directory.resolve("voices/ef_dora.pt"), "changed voice pack");
        var stale = MediaDevSpeechRuntime.stockVoiceDecision(ctx, testGate, install, "ef_dora", "es", MediaDevDubbingRuntime.DUB_PURPOSE);
        assertThatThrownBy(() -> MediaDevSpeechRuntime.requireStockDecision(stale, original.evidenceRef()))
                .isInstanceOf(MediaDevSpeechRuntime.SpeechRefusedException.class);
    }

    @Test
    void policyAcceptsOnlyPinnedLicensedPackAndPurpose() throws Exception {
        Path example = Path.of("../config/model-runtimes/kokoro-82m.manifest.example.json");
        if (!Files.exists(example)) example = Path.of("config/model-runtimes/kokoro-82m.manifest.example.json");
        LocalModelManifest manifest = LocalModelManifest.read(example);
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "af_heart", "en-US", PURPOSE)).isTrue();
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "af_heart", "en-GB", PURPOSE)).isFalse();
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "am_michael", "en_GB", PURPOSE)).isFalse();
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "am_michael", "en", MediaDevDubbingRuntime.DUB_PURPOSE)).isTrue();
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "af_heart", "es", PURPOSE)).isFalse();
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "af_heart", "en", "voice-cloning")).isFalse();
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "unknown", "en", PURPOSE)).isFalse();
        assertThat(MediaDevStockVoicePolicy.matches(manifest, "ef_dora", "es", PURPOSE)).isFalse();
        var files = new java.util.ArrayList<>(manifest.files());
        files.add(new LocalModelManifest.FileEntry(LocalModelManifest.FileRole.VOICE, "voices/ef_dora.pt",
                "d9d69b0f8a2b87a345f269d89639f89dfbd1a6c9da0c498ae36dd34afcf35530", 1));
        var spanish = new LocalModelManifest(manifest.schema(), manifest.modelKey(), manifest.modality(), manifest.modelId(),
                manifest.source(), files, manifest.license(), manifest.ownerDecision(), manifest.attribution(), manifest.admission(),
                java.util.Set.of("en", "es"), manifest.runtime(), manifest.voiceCloning(), manifest.fileSetSha256(),
                java.util.List.of(new LocalModelManifest.LanguageAdmission("es", LocalModelManifest.SPANISH_ADMISSION_DATE,
                        LocalModelManifest.SPANISH_ADMISSION_QUOTE, "docs/development/evidence/media-dev-es-roundtrip-2026-11-15.json",
                        "a9a0e4e321f6ecf3cfb4da16b49f02b1bce22537b0da0af0745717aa2868d07d")));
        assertThat(MediaDevStockVoicePolicy.matches(spanish, "ef_dora", "es-MX", MediaDevDubbingRuntime.DUB_PURPOSE)).isTrue();
        files.set(files.size() - 1, new LocalModelManifest.FileEntry(LocalModelManifest.FileRole.VOICE, "voices/ef_dora.pt",
                "0".repeat(64), 1));
        var altered = new LocalModelManifest(manifest.schema(), manifest.modelKey(), manifest.modality(), manifest.modelId(),
                manifest.source(), files, manifest.license(), manifest.ownerDecision(), manifest.attribution(), manifest.admission(),
                spanish.verifiedLanguages(), manifest.runtime(), manifest.voiceCloning(), manifest.fileSetSha256(), spanish.languageAdmissions());
        assertThat(MediaDevStockVoicePolicy.matches(altered, "ef_dora", "es", PURPOSE)).isFalse();
    }

    @Test
    void englishVoiceLocaleMatchesTheSelectedPhonemizer() {
        assertThat(MediaDevSpeechRuntime.voiceSupportsLocale("af_heart", "en-US")).isTrue();
        assertThat(MediaDevSpeechRuntime.voiceSupportsLocale("bf_emma", "en-GB")).isTrue();
        assertThat(MediaDevSpeechRuntime.voiceSupportsLocale("af_heart", "en-GB")).isFalse();
        assertThat(MediaDevSpeechRuntime.voiceSupportsLocale("bf_emma", "en_US")).isFalse();
        assertThat(MediaDevSpeechRuntime.voiceSupportsLocale("af_heart", "en")).isTrue();
        assertThat(MediaDevSpeechRuntime.voiceSupportsLocale("ef_dora", "es-MX")).isTrue();
        assertThat(MediaDevSpeechRuntime.voiceSupportsLocale("af_heart", "es")).isFalse();
    }

    @Test
    void scopeIncludesIdentityWorkspacePurposeLocaleAndExactArtifacts() {
        var ctx = context("tenant", "principal", "workspace");
        String manifest = "a".repeat(64), pack = "b".repeat(64);
        String original = MediaDevStockVoicePolicy.binding(ctx, manifest, pack, "ef_dora", "es", PURPOSE);
        assertThat(MediaDevStockVoicePolicy.binding(context("other", "principal", "workspace"), manifest, pack,
                "ef_dora", "es", PURPOSE)).isNotEqualTo(original);
        assertThat(MediaDevStockVoicePolicy.binding(context("tenant", "other", "workspace"), manifest, pack,
                "ef_dora", "es", PURPOSE)).isNotEqualTo(original);
        assertThat(MediaDevStockVoicePolicy.binding(context("tenant", "principal", "other"), manifest, pack,
                "ef_dora", "es", PURPOSE)).isNotEqualTo(original);
        for (String changed : new String[] {
                MediaDevStockVoicePolicy.binding(ctx, "c".repeat(64), pack, "ef_dora", "es", PURPOSE),
                MediaDevStockVoicePolicy.binding(ctx, manifest, "c".repeat(64), "ef_dora", "es", PURPOSE),
                MediaDevStockVoicePolicy.binding(ctx, manifest, pack, "em_alex", "es", PURPOSE),
                MediaDevStockVoicePolicy.binding(ctx, manifest, pack, "ef_dora", "es-MX", PURPOSE),
                MediaDevStockVoicePolicy.binding(ctx, manifest, pack, "ef_dora", "es", MediaDevDubbingRuntime.DUB_PURPOSE)}) {
            assertThat(changed).isNotEqualTo(original);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MEDIA_DEV_TEST_STOCK_POLICY_ROOT", matches = ".+")
    void installedPinnedPacksAreAdmittedOnlyForTheRecordedDevPurposes() {
        Path root = Path.of(System.getenv("MEDIA_DEV_TEST_STOCK_POLICY_ROOT"));
        var install = LocalModelInstall.inspect(root.resolve("models/kokoro-82m"), "kokoro-82m",
                LocalModelManifest.Modality.TEXT_TO_SPEECH);
        assertThat(install.usable()).as(install.detail()).isTrue();
        var ctx = context("tenant", "principal", "workspace");
        var english = MediaDevStockVoicePolicy.decide(false, ctx, install, "af_heart", "en", PURPOSE);
        var spanish = MediaDevStockVoicePolicy.decide(false, ctx, install, "ef_dora", "es", MediaDevDubbingRuntime.DUB_PURPOSE);
        assertThat(english.outcome()).isEqualTo(MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED);
        assertThat(spanish.outcome()).isEqualTo(MediaDevSpeechRuntime.SpeechRightsGate.Outcome.ALLOWED);
        assertThat(MediaDevStockVoicePolicy.decide(true, ctx, install, "af_heart", "en", PURPOSE).outcome())
                .isEqualTo(MediaDevSpeechRuntime.SpeechRightsGate.Outcome.UNAVAILABLE);
    }
}
