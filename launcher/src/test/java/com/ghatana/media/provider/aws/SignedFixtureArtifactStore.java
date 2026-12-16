package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.Ed25519ScanAttestationVerifier;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Test-only signer and trusted public key for exercising the real signed-release boundary. */
public final class SignedFixtureArtifactStore {
    private SignedFixtureArtifactStore() { }

    public static S3PostgresqlMediaArtifactStore create() throws Exception {
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Map<String, byte[]> payloads = new ConcurrentHashMap<>();
        var verifier = new Ed25519ScanAttestationVerifier(
                Map.of("fixture-key", new Ed25519ScanAttestationVerifier.TrustRoot(key.getPublic())),
                Set.of(), Set.of("Ed25519"), payloads::get);
        MediaArtifactScanner scanner = new MediaArtifactScanner() {
            @Override public String scannerId() { return "test-signed-fixture"; }
            @Override public boolean ready() { return true; }
            @Override public boolean productionEligible() { return true; }
            @Override public ArtifactScanDecision scan(QuarantinedArtifact artifact) {
                try {
                    Instant now = Instant.now();
                    Instant expires = now.plusSeconds(300);
                    String ref = "fixture-attestation:" + UUID.randomUUID();
                    // Fixture assertions only, with a real signature and the same verifier used by the store.
                    String json = """
                            {"attestationRef":"%s","tenantId":"%s","scannedDigest":{"algorithm":"SHA-256","value":"%s"},
                             "scannedSizeBytes":%d,"verdict":"CLEAN","status":"CLEAN","verifiedAt":"%s","expiresAt":"%s"}
                            """.formatted(ref, artifact.tenantId(), artifact.sha256(), artifact.sizeBytes(), now, expires);
                    byte[] payload = json.replace("\n", "").replace(" ", "").getBytes(StandardCharsets.UTF_8);
                    Signature signature = Signature.getInstance("Ed25519");
                    signature.initSign(key.getPrivate());
                    signature.update(payload);
                    var binding = new ScanAttestationBinding(ref, "Ed25519", "fixture-key",
                            Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign()),
                            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload)));
                    payloads.put(ref, payload);
                    return new ArtifactScanDecision(scannerId(), "v1", "fixture-policy", "v1",
                            artifact.tenantId(), artifact.principalId(), artifact.uploadId(), artifact.sha256(),
                            artifact.sizeBytes(), artifact.contentType(), ArtifactScanVerdict.CLEAN, now, expires,
                            binding);
                } catch (Exception failure) {
                    throw new IllegalStateException("Test attestation signing failed", failure);
                }
            }
        };
        return new S3PostgresqlMediaArtifactStore(scanner, verifier);
    }
}
