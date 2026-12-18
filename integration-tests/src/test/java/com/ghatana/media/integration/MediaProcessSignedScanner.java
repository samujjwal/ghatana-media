package com.ghatana.media.integration;

import com.ghatana.media.provider.aws.DevelopmentMediaArtifactScanner;
import com.ghatana.media.runtime.Ed25519ScanAttestationVerifier;
import com.ghatana.media.runtime.MediaOperationDeadline;
import com.ghatana.media.runtime.MediaRuntimeContracts.*;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Isolated process fixture. Signs only the actual DEV scanner's exact CLEAN result. */
public final class MediaProcessSignedScanner implements MediaArtifactScanner, ScanAttestationVerifier {
    private static final KeyPair KEY = keyPair();
    private static final Map<String, byte[]> PAYLOADS = new ConcurrentHashMap<>();
    private static final Ed25519ScanAttestationVerifier VERIFIER = new Ed25519ScanAttestationVerifier(
            Map.of("process-fixture-key", new Ed25519ScanAttestationVerifier.TrustRoot(KEY.getPublic())),
            Set.of(), Set.of("Ed25519"), PAYLOADS::get);
    private DevelopmentMediaArtifactScanner delegate;

    private static KeyPair keyPair() {
        try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
        catch (Exception failure) { throw new IllegalStateException("Test key generation failed", failure); }
    }
    private synchronized DevelopmentMediaArtifactScanner scanner() {
        if (delegate == null) delegate = new DevelopmentMediaArtifactScanner();
        return delegate;
    }
    @Override public String scannerId() { return "process-fixture-signed-scanner"; }
    @Override public boolean ready() { return scanner().ready(); }
    @Override public boolean productionEligible() { return true; } // isolated signed-release fixture only
    @Override public boolean supportsOperationDeadline() { return true; }
    @Override public boolean ready(MediaOperationDeadline deadline) { return scanner().ready(deadline); }
    @Override public ArtifactScanDecision scan(QuarantinedArtifact artifact) {
        return sign(scanner().scan(artifact));
    }
    @Override public ArtifactScanDecision scan(QuarantinedArtifact artifact, MediaOperationDeadline deadline) {
        return sign(scanner().scan(artifact, deadline));
    }
    private ArtifactScanDecision sign(ArtifactScanDecision scan) {
        if (scan.verdict() != ArtifactScanVerdict.CLEAN) return scan;
        try {
            String ref = "process-fixture-attestation:" + UUID.randomUUID();
            String json = """
                    {"attestationRef":"%s","tenantId":"%s","scannedDigest":{"algorithm":"SHA-256","value":"%s"},
                     "scannedSizeBytes":%d,"verdict":"CLEAN","status":"CLEAN","verifiedAt":"%s","expiresAt":"%s"}
                    """.formatted(ref, scan.tenantId(), scan.sourceSha256(), scan.sizeBytes(),
                            scan.evaluatedAt(), scan.expiresAt());
            byte[] payload = json.replace("\n", "").replace(" ", "").getBytes(StandardCharsets.UTF_8);
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(KEY.getPrivate());
            signature.update(payload);
            var binding = new ScanAttestationBinding(ref, "Ed25519", "process-fixture-key",
                    Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign()),
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload)));
            PAYLOADS.put(ref, payload);
            return scan.withAttestation(binding);
        } catch (Exception failure) { throw new IllegalStateException("Test scan signing failed", failure); }
    }
    @Override public boolean verify(ArtifactScanDecision decision, ScanAttestationBinding binding, Instant now) {
        return VERIFIER.verify(decision, binding, now);
    }
    @Override public void close() { if (delegate != null) delegate.close(); }

    /** Replace only the scanner SPI for this child. Keep all other service discovery intact. */
    static ClassLoader fixtureLoader(ClassLoader parent) {
        return new ClassLoader(parent) {
            @Override public Enumeration<URL> getResources(String name) throws java.io.IOException {
                if (!name.equals("META-INF/services/com.ghatana.media.runtime.MediaRuntimeContracts$MediaArtifactScanner")
                        && !name.equals("META-INF/services/com.ghatana.media.runtime.MediaRuntimeContracts$ScanAttestationVerifier")) {
                    return super.getResources(name);
                }
                URL descriptor = new URL(null, "fixture:scan-spi", new URLStreamHandler() {
                    @Override protected URLConnection openConnection(URL url) {
                        return new URLConnection(url) {
                            @Override public void connect() { }
                            @Override public InputStream getInputStream() {
                                return new ByteArrayInputStream((MediaProcessSignedScanner.class.getName() + "\n")
                                        .getBytes(StandardCharsets.UTF_8));
                            }
                        };
                    }
                });
                return Collections.enumeration(Set.of(descriptor));
            }
        };
    }
}
