package com.ghatana.media.launcher;

import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;

import java.util.Map;

import static com.ghatana.media.runtime.localmodel.LocalModelManifest.FileRole;
import static com.ghatana.media.launcher.MediaDevSpeechRuntime.SpeechRightsGate;

/**
 * The recorded local owner decision permits these pinned Kokoro stock packs in DEV only. This policy
 * does not assert a person's consent, authorize source media, or qualify the model for production.
 */
final class MediaDevStockVoicePolicy {
    private static final String SOURCE = "https://huggingface.co/hexgrad/Kokoro-82M";
    private static final String REVISION = "f3ff3571791e39611d31c381e3a41a3af07b4987";
    private static final String WEIGHTS = "496dba118d1a58f5f3db2efc88dbdc216e0483fc89fe6e47ee1f2c53f18ad1e4";
    private static final String LICENSE = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30";
    private static final String MODEL_CARD = "91dcabced89db6f109b8786642f50402d3ee87450e8189589b6f85520e7f4d78";
    private static final String SPANISH_EVIDENCE = "a9a0e4e321f6ecf3cfb4da16b49f02b1bce22537b0da0af0745717aa2868d07d";
    // Observed in the pinned local install and inventoried by install-local-manifests.sh.
    private static final Map<String, String> PACKS = Map.of(
            "af_heart", "0ab5709b8ffab19bfd849cd11d98f75b60af7733253ad0d67b12382a102cb4ff",
            "am_michael", "9a443b79a4b22489a5b0ab7c651a0bcd1a30bef675c28333f06971abbd47bd37",
            "ef_dora", "d9d69b0f8a2b87a345f269d89639f89dfbd1a6c9da0c498ae36dd34afcf35530",
            "em_alex", "5eac53f767c3f31a081918ba531969aea850bed18fe56419b804d642c6973431",
            "em_santa", "aa8620cb96cec705823efca0d956a63e158e09ad41aca934d354b7f0778f63cb");

    private MediaDevStockVoicePolicy() { }

    static SpeechRightsGate.Decision decide(boolean disabled, MediaDevProjectRenderRuntime.RegistrationContext context,
                                             LocalModelInstall install, String voice, String locale, String purpose) {
        if (disabled || context == null || install == null || !install.usable() || !install.stillCurrent()
                || !matches(install.manifest(), voice, locale, purpose)) {
            return SpeechRightsGate.Decision.unavailable();
        }
        String binding = binding(context, install.manifestSha256(), PACKS.get(voice), voice, locale, purpose);
        return new SpeechRightsGate.Decision(SpeechRightsGate.Outcome.ALLOWED, "DEV_STOCK_POLICY", "dev-stock-policy:" + binding);
    }

    static boolean matches(LocalModelManifest manifest, String voice, String locale, String purpose) {
        if (manifest == null || voice == null || locale == null || purpose == null || !PACKS.containsKey(voice)
                || !(purpose.equals("media.dev.speech.synthesize.v1") || purpose.equals(MediaDevDubbingRuntime.DUB_PURPOSE))) {
            return false;
        }
        String language = MediaDevSpeechRuntime.voiceLanguage(voice);
        if (!locale.matches("[a-zA-Z]{2,3}([_-][a-zA-Z0-9]{2,8})*") || language.isEmpty()
                || !MediaDevSpeechRuntime.voiceSupportsLocale(voice, locale)
                || !manifest.verifiedLanguages().contains(language)) return false;
        if ("es".equals(language) && manifest.languageAdmissions().stream().noneMatch(admission ->
                "es".equals(admission.language())
                        && LocalModelManifest.SPANISH_ADMISSION_DATE.equals(admission.ownerDecisionDate())
                        && LocalModelManifest.SPANISH_ADMISSION_QUOTE.equals(admission.ownerDecisionQuote())
                        && SPANISH_EVIDENCE.equals(admission.evidenceSha256()))) return false;
        return manifest.modality() == LocalModelManifest.Modality.TEXT_TO_SPEECH
                && "kokoro-82m".equals(manifest.modelKey()) && "hexgrad/Kokoro-82M".equals(manifest.modelId())
                && SOURCE.equals(manifest.source().url()) && REVISION.equals(manifest.source().revision())
                && "Apache-2.0".equals(manifest.license().spdx())
                && (SOURCE + "/blob/" + REVISION + "/README.md").equals(manifest.license().licenseSourceUrl())
                && LocalModelManifest.OWNER_DECISION_DATE.equals(manifest.ownerDecision().date())
                && LocalModelManifest.OWNER_DECISION_QUOTE.equals(manifest.ownerDecision().quote())
                && LocalModelManifest.OWNER_LICENSE_STATEMENT.equals(manifest.ownerDecision().licenseStatement())
                && !manifest.admission().productionEligible() && "NOT_SUPPORTED".equals(manifest.voiceCloning())
                && file(manifest, FileRole.WEIGHTS, "kokoro-v1_0.pth", WEIGHTS)
                && file(manifest, FileRole.LICENSE, "LICENSE-Apache-2.0.txt", LICENSE)
                && file(manifest, FileRole.MODEL_CARD, "README.md", MODEL_CARD)
                && file(manifest, FileRole.VOICE, "voices/" + voice + ".pt", PACKS.get(voice));
    }

    private static boolean file(LocalModelManifest manifest, FileRole role, String path, String digest) {
        return manifest.files().stream().filter(entry -> entry.role() == role && entry.path().equals(path)
                && entry.sha256().equals(digest)).count() == 1;
    }

    static String binding(MediaDevProjectRenderRuntime.RegistrationContext context, String manifest, String pack,
                          String voice, String locale, String purpose) {
        return MediaDevRequestLedger.fingerprint("media.dev.stock-voice-policy.v1", context.tenantId(),
                context.principalId(), context.workspaceId(), purpose, voice, locale, manifest, pack);
    }
}
