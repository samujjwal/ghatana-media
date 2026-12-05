package com.ghatana.media.launcher;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaCanonicalJobReconcileRequestTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Test
    void acceptsOnlyTheClosedExactRequestShape() throws Exception {
        assertThat(MediaCanonicalJobReconcileRequest.parse("job-a", JSON.writeValueAsBytes(
                Map.of("requestId", "reconcile~1", "expectedJobVersion", 7))))
                .isEqualTo(new MediaCanonicalJobReconcileRequest("job-a", "reconcile~1", 7));
        assertThatThrownBy(() -> MediaCanonicalJobReconcileRequest.parse("job-a", JSON.writeValueAsBytes(
                Map.of("requestId", "reconcile~1", "expectedJobVersion", 7, "retry", true))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaCanonicalJobReconcileRequest.parse("job-a", JSON.writeValueAsBytes(
                Map.of("requestId", "reconcile~1", "expectedJobVersion", 7.5))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaCanonicalJobReconcileRequest.parse("job-a", JSON.writeValueAsBytes(
                Map.of("requestId", "reconcile~1", "expectedJobVersion", 0))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MediaCanonicalJobReconcileRequest.parse("job-a",
                "{\"requestId\":\"r\",\"requestId\":\"r2\",\"expectedJobVersion\":1}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isInstanceOf(Exception.class);
    }
}
