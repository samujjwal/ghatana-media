package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import java.time.Instant;
import java.util.Map;

/** Test bridge to the DEV source owner's PCM clock measurement. */
public final class MediaDevPcmClockTestBridge {
    private MediaDevPcmClockTestBridge() { }
    public static Map<String, Object> receipt(String tenant, String principal, String artifact, String version,
            String sha256, byte[] wav) {
        var source = new MediaArtifact(tenant, principal, artifact, version, "source.wav", "audio/wav", wav.length,
                sha256, "test:exact-source", "INTERNAL", Instant.EPOCH, Instant.now().plusSeconds(3600), Map.of());
        return MediaDevSourceClockEvidence.pcmReceipt(source, wav).orElseThrow();
    }
}
