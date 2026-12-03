package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaCanonicalJobReconcileRequestTest {
    @Test
    void bindsExactJobPathAndClosedBodyWithoutCoercion() throws Exception {
        assertThat(parse("job:abc-1", """
                {"requestId":"reconcile~attempt:1","expectedJobVersion":9007199254740991}
                """)).isEqualTo(new MediaCanonicalJobReconcileRequest(
                        "job:abc-1", "reconcile~attempt:1", 9_007_199_254_740_991L));

        String maximumId = "a".repeat(128);
        assertThat(parse(maximumId, """
                {"expectedJobVersion":1,"requestId":"%s"}
                """.formatted(maximumId))).isEqualTo(new MediaCanonicalJobReconcileRequest(maximumId, maximumId, 1));
    }

    @Test
    void rejectsCallerJobIdentityAuthorityAndOtherUndeclaredFields() {
        for (String field : List.of("jobId", "tenantId", "principalId", "attemptId", "providerReceipt",
                "sourceRightsDecision", "outputManifest", "artifactVersion", "terminalStatus")) {
            assertThatThrownBy(() -> parse("job-1", """
                    {"requestId":"reconcile-1","expectedJobVersion":1,"%s":"injected"}
                    """.formatted(field))).as(field).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> parse("job-1", """
                {"requestId":"reconcile-1"}
                """)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> parse("job-1", """
                {"expectedJobVersion":1}
                """)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsDuplicateFieldsTrailingValuesAndNonObjectBodies() {
        for (String body : List.of(
                """
                {"requestId":"reconcile-1","requestId":"reconcile-1","expectedJobVersion":1}
                """,
                """
                {"requestId":"reconcile-1","expectedJobVersion":1,"expectedJobVersion":1}
                """,
                """
                {"requestId":"reconcile-1","expectedJobVersion":1} {}
                """,
                "null", "[]")) {
            assertThatThrownBy(() -> parse("job-1", body)).as(body).isInstanceOf(Exception.class);
        }
    }

    @Test
    void rejectsInvalidOpaqueIdsAndVersions() {
        String validBody = """
                {"requestId":"reconcile-1","expectedJobVersion":1}
                """;
        for (String jobId : List.of("", " job", "job~1", "job/1", "a".repeat(129))) {
            assertThatThrownBy(() -> parse(jobId, validBody)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String requestId : List.of("null", "7", "\" reconcile\"", "\"reconcile/1\"", "\"" + "a".repeat(129) + "\"")) {
            assertThatThrownBy(() -> parse("job-1", """
                    {"requestId":%s,"expectedJobVersion":1}
                    """.formatted(requestId))).isInstanceOf(IllegalArgumentException.class);
        }
        for (String version : List.of("0", "-1", "1.0", "1e0", "\"1\"", "null", "true", "9007199254740992", "9223372036854775808")) {
            assertThatThrownBy(() -> parse("job-1", """
                    {"requestId":"reconcile-1","expectedJobVersion":%s}
                    """.formatted(version))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void fingerprintsExactVersionedCommandTupleAndRejectsAnOriginalSubmitKey() {
        var request = new MediaCanonicalJobReconcileRequest("job-1", "reconcile-1", 7);
        var differentJob = new MediaCanonicalJobReconcileRequest("job-2", "reconcile-1", 7);
        var differentRequest = new MediaCanonicalJobReconcileRequest("job-1", "reconcile-2", 7);
        var differentVersion = new MediaCanonicalJobReconcileRequest("job-1", "reconcile-1", 8);
        String original = "sha256:" + "a".repeat(64);
        String digest = request.fingerprint("tenant-1", "principal-1", "snapshot-1", "submit-1", original, "attempt-1");

        // SHA-256 of the canonical PXD-284 tuple, including operation and contract version.
        assertThat(digest).isEqualTo("sha256:133414482b05e80d9deeba3363cf5cf9b0e46431f3cbaeac6eeebea29f2512c8");
        assertThat(List.of(
                request.fingerprint("tenant-2", "principal-1", "snapshot-1", "submit-1", original, "attempt-1"),
                request.fingerprint("tenant-1", "principal-2", "snapshot-1", "submit-1", original, "attempt-1"),
                request.fingerprint("tenant-1", "principal-1", "snapshot-2", "submit-1", original, "attempt-1"),
                request.fingerprint("tenant-1", "principal-1", "snapshot-1", "submit-2", original, "attempt-1"),
                request.fingerprint("tenant-1", "principal-1", "snapshot-1", "submit-1", "sha256:" + "b".repeat(64), "attempt-1"),
                request.fingerprint("tenant-1", "principal-1", "snapshot-1", "submit-1", original, "attempt-2"),
                differentJob.fingerprint("tenant-1", "principal-1", "snapshot-1", "submit-1", original, "attempt-1"),
                differentRequest.fingerprint("tenant-1", "principal-1", "snapshot-1", "submit-1", original, "attempt-1"),
                differentVersion.fingerprint("tenant-1", "principal-1", "snapshot-1", "submit-1", original, "attempt-1")))
                .doesNotContain(digest);
        assertThatThrownBy(() -> request.fingerprint(
                "tenant-1", "principal-1", "snapshot-1", request.requestId(), original, "attempt-1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("original submit requestId");
        assertThatThrownBy(() -> request.fingerprint(
                "tenant-1", "principal-1", "snapshot-1", "submit-1", "unverified", "attempt-1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("original submission fingerprint");
    }

    private static MediaCanonicalJobReconcileRequest parse(String jobId, String body) throws Exception {
        return MediaCanonicalJobReconcileRequest.parse(jobId, body.getBytes(StandardCharsets.UTF_8));
    }
}
