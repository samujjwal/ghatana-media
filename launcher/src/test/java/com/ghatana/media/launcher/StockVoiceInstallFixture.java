package com.ghatana.media.launcher;

import com.ghatana.media.runtime.localmodel.LocalModelInstall;
import com.ghatana.media.runtime.localmodel.LocalModelManifest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Synthetic verified installation for wiring tests. It cannot pass the real pinned stock policy. */
final class StockVoiceInstallFixture {
    private StockVoiceInstallFixture() { }

    static LocalModelInstall create(Path root) throws Exception {
        Files.createDirectories(root.resolve("voices"));
        byte[] weights = "fixture weights".getBytes(StandardCharsets.UTF_8);
        byte[] voice = "fixture voice".getBytes(StandardCharsets.UTF_8);
        byte[] license = "fixture license".getBytes(StandardCharsets.UTF_8);
        Files.write(root.resolve("kokoro-v1_0.pth"), weights);
        Files.write(root.resolve("voices/ef_dora.pt"), voice);
        Files.write(root.resolve("voices/em_alex.pt"), voice);
        Files.write(root.resolve("LICENSE.txt"), license);
        String json = """
                {"schema":"ghatana.media.local-model-manifest.v1","modelKey":"kokoro-82m",
                 "modality":"TEXT_TO_SPEECH","modelId":"fixture/kokoro",
                 "source":{"url":"https://example.invalid/k","revision":"fixture"},
                 "files":[{"role":"WEIGHTS","path":"kokoro-v1_0.pth","sha256":"%s","sizeBytes":%d},
                          {"role":"VOICE","path":"voices/ef_dora.pt","sha256":"%s","sizeBytes":%d},
                          {"role":"VOICE","path":"voices/em_alex.pt","sha256":"%s","sizeBytes":%d},
                          {"role":"LICENSE","path":"LICENSE.txt","sha256":"%s","sizeBytes":%d}],
                 "license":{"spdx":"Apache-2.0","licenseSourceUrl":"https://example.invalid/l","verifiedOn":"2026-11-14"},
                 "ownerDecision":{"date":"%s","quote":"%s","licenseStatement":"%s"},
                 "attribution":{"noticeRequired":true,"notice":"fixture"},
                 "admission":{"scope":"ARTIFACT_IDENTITY_AND_LICENSE_ONLY","productionEligible":false},
                 "verifiedLanguages":["en"],"voiceCloning":"NOT_SUPPORTED",
                 "runtime":{"name":"kokoro","version":"fixture"}}
                """.formatted(sha(weights), weights.length, sha(voice), voice.length, sha(voice), voice.length, sha(license), license.length,
                LocalModelManifest.OWNER_DECISION_DATE, LocalModelManifest.OWNER_DECISION_QUOTE,
                LocalModelManifest.OWNER_LICENSE_STATEMENT);
        Files.writeString(root.resolve("manifest.json"), json);
        return LocalModelInstall.inspect(root, "kokoro-82m", LocalModelManifest.Modality.TEXT_TO_SPEECH);
    }

    private static String sha(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /** Test-only authorization port for the synthetic engine, never used by host composition. */
    static MediaDevSpeechRuntime.SpeechRightsGate gate() {
        return new MediaDevSpeechRuntime.SpeechRightsGate() {
            @Override public Decision authorize(String tenant, String principal, MediaDevSpeechRuntime.Operation operation,
                                                com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact source) {
                return Decision.unavailable();
            }

            @Override public Decision authorizeStock(MediaDevProjectRenderRuntime.RegistrationContext context,
                    LocalModelInstall install, String voice, String locale, String purpose) {
                if (context == null || install == null || !install.stillCurrent() || !java.util.Set.of("ef_dora", "em_alex").contains(voice)
                        || !"es".equals(locale) || !MediaDevDubbingRuntime.DUB_PURPOSE.equals(purpose)) return Decision.unavailable();
                return new Decision(Outcome.ALLOWED, "TEST_FIXTURE", "fixture:" + MediaDevStockVoicePolicy.binding(
                        context, install.manifestSha256(), install.manifest().files().get(1).sha256(), voice, locale, purpose));
            }
        };
    }
}
