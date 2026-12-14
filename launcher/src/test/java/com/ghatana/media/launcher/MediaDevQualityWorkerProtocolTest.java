package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaDevQualityWorkerProtocolTest {
    private static final String SECRET = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

    @Test
    void requestProofBindsPathIdentityBudgetAndBody() {
        String nonce = MediaDevQualityWorkerProtocol.nonce();
        byte[] body = "{\"requestId\":\"run-1\"}".getBytes(StandardCharsets.UTF_8);
        String mac = MediaDevQualityWorkerProtocol.requestMac(SECRET, "POST", "/optimizations",
                "run-1", "1000", nonce, body, null);

        assertThat(MediaDevQualityWorkerProtocol.verifyRequest(SECRET, "POST", "/optimizations",
                "run-1", "1000", nonce, body, null, mac)).isTrue();
        assertThat(MediaDevQualityWorkerProtocol.verifyRequest(SECRET, "POST", "/optimizations/run-2/cancel",
                "run-1", "1000", nonce, body, null, mac)).isFalse();
        assertThat(MediaDevQualityWorkerProtocol.verifyRequest(SECRET, "POST", "/optimizations",
                "run-1", "1001", nonce, body, null, mac)).isFalse();
        assertThat(MediaDevQualityWorkerProtocol.verifyRequest(SECRET, "POST", "/optimizations",
                "run-1", "1000", nonce, "{}".getBytes(StandardCharsets.UTF_8), null, mac)).isFalse();
    }

    @Test
    void delegatedCredentialsAreEncryptedAndBoundToTheirRequest() {
        String nonce = MediaDevQualityWorkerProtocol.nonce();
        String path = "/dev/v1/quality/optimizations/run-1/cancel";
        Map<String, String> credentials = Map.of("Authorization", "Bearer refreshed-token",
                "X-Tenant-Id", "tenant-a");
        String encrypted = MediaDevQualityWorkerProtocol.encryptCredentials(SECRET, "POST", path,
                "run-1", nonce, credentials);

        assertThat(encrypted).doesNotContain("refreshed-token");
        assertThat(MediaDevQualityWorkerProtocol.decryptCredentials(SECRET, "POST", path,
                "run-1", nonce, encrypted)).isEqualTo(credentials);
        assertThatThrownBy(() -> MediaDevQualityWorkerProtocol.decryptCredentials(SECRET, "POST",
                path + "/other", "run-1", nonce, encrypted))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void responseProofBindsStatusAndBody() {
        String nonce = MediaDevQualityWorkerProtocol.nonce();
        byte[] body = "{\"cancelRequested\":true}".getBytes(StandardCharsets.UTF_8);
        String mac = MediaDevQualityWorkerProtocol.responseMac(SECRET, "POST", "/cancel", "run-1",
                nonce, 200, body);

        assertThat(MediaDevQualityWorkerProtocol.verifyResponse(SECRET, "POST", "/cancel", "run-1",
                nonce, 200, body, mac)).isTrue();
        assertThat(MediaDevQualityWorkerProtocol.verifyResponse(SECRET, "POST", "/cancel", "run-1",
                nonce, 404, body, mac)).isFalse();
    }
}
