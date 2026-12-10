package com.ghatana.media.runtime;

import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeInputVersionRef;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationStageSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOperationSubmissionSnapshot;
import com.ghatana.media.runtime.MediaRuntimeContracts.CreativeOutputSlot;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CreativeOperationSubmissionSnapshotTest {
    private static final String SHA256 = "sha256:" + "b".repeat(64);
    private static final String OPERATION =
            CreativeOperationSubmissionSnapshot.COMPOSITED_VIDEO_OPERATION_REF;

    @Test
    void persistedValueAcceptsJsonEquivalentIntegralNumbersButKeepsExactIdentity() throws Exception {
        CreativeOperationSubmissionSnapshot accepted = snapshot("request-1", 65_536L);
        var mapper = JsonMapper.builder().build();
        CreativeOperationSubmissionSnapshot retained = mapper.readValue(
                mapper.writeValueAsBytes(accepted), CreativeOperationSubmissionSnapshot.class);

        assertThat(accepted).isNotEqualTo(retained);
        assertThat(accepted.samePersistedValue(retained)).isTrue();
        assertThat(accepted.samePersistedValue(snapshot("request-1", 65_537L))).isFalse();
        assertThat(accepted.samePersistedValue(snapshot("request-2", 65_536L))).isFalse();
    }

    private static CreativeOperationSubmissionSnapshot snapshot(String requestId, long byteLength) {
        CreativeOperationStageSnapshot stage = new CreativeOperationStageSnapshot(
                OPERATION, 1,
                List.of(new CreativeInputVersionRef("scene", "versioned-animation-scene", "rig-spec",
                        "rig-version", SHA256, "application/json", "")),
                "media.capability-profile.media-animation-output", "dev-profile-v1", SHA256,
                Map.of("byteLength", byteLength, "ordered", List.of(1L, 2L)),
                List.of(new CreativeOutputSlot("video", "declared-animation-output-artifact",
                        "declared-animation-output-artifact", "video/mp4")));
        return new CreativeOperationSubmissionSnapshot(
                CreativeOperationSubmissionSnapshot.VERSION, requestId, "a".repeat(64), OPERATION, 1,
                "tenant", "principal", "workspace", "project", "revision", SHA256, List.of(stage));
    }
}
