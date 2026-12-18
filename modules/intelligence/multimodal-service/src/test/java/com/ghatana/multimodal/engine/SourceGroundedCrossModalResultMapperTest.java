package com.ghatana.multimodal.engine;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultMapper.Claim;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultMapper.Dimension;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultMapper.Grounding;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.EvidenceDisposition;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ResultDisposition;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.Uncertainty;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.UncertaintyDisposition;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Controlled owner bindings exercise mapping without asserting any real profile qualification. */
class SourceGroundedCrossModalResultMapperTest {
    private static final String SHA = "a".repeat(64);
    private static final String VERSION = "sha256:" + SHA;
    private static final String OP = SourceGroundedCrossModalResultPublisher.OPERATION;
    private final MultimodalOperationSpec spec = new MultimodalOperationSpec(
            MultimodalOperationSpec.SPEC_VERSION, "media.multimodal.analyze.cross-modal", OP, 1, "source", VERSION, SHA,
            List.of(new MultimodalOperationSpec.ChildOperationSpec("speech", JobType.SPEECH_TO_TEXT,
                            "audio", VERSION, SHA, "", Map.of()),
                    new MultimodalOperationSpec.ChildOperationSpec("vision", JobType.VISION,
                            "frame", VERSION, SHA, "", Map.of())),
            new MultimodalOperationSpec.SourceClockBinding("clock-map.v1", 1000, 0, "source-clock", 2000),
            Map.of("sourceVersionId", "av1_source", "childVersionIds", Map.of("speech", "av1_audio", "vision", "av1_frame"),
                    "analysisRequest", Map.of("dimensions", List.of("speech", "vision"), "criteria",
                    Map.of("profileRef", "profile.v1", "analysisMethodRef", "method.v1",
                            "configurationDigest", VERSION, "purposeRef", "purpose.v1",
                            "subjectRefs", List.of("subject.v1")))));
    private final List<ProcessingJob> children = List.of(
            child("speech", "audio", JobType.SPEECH_TO_TEXT, Map.of("timedObservations",
                    List.of(MultimodalOperationSpec.timedObservation("spoken", 0, 500, "source-clock", 1000)))),
            child("vision", "frame", JobType.VISION, Map.of("timedObservations",
                    List.of(MultimodalOperationSpec.timedObservation("visible", 0, 500, "source-clock", 1000)))));

    private Grounding grounding() {
        var entries = (List<?>) MultimodalOperationSpec.fusedResult(spec, children).get("observations");
        String audioDigest = (String) ((Map<?, ?>) entries.get(0)).get("childResultDigest");
        String visionDigest = (String) ((Map<?, ?>) entries.get(1)).get("childResultDigest");
        var dimensions = Map.of(
                "speech", new Dimension("speech", JobType.SPEECH_TO_TEXT, ref("audio"), SHA, "clock-map.v1", audioDigest),
                "vision", new Dimension("vision", JobType.VISION, ref("frame"), SHA, "clock-map.v1", visionDigest));
        String audioRef = SourceGroundedCrossModalResultMapper.evidenceRef(audioDigest, "/timedObservations/0");
        String visionRef = SourceGroundedCrossModalResultMapper.evidenceRef(visionDigest, "/timedObservations/0");
        var uncertainty = new Uncertainty("claim.v1", UncertaintyDisposition.QUALITATIVE, EvidenceDisposition.PRESENT,
                List.of(audioRef, visionRef), List.of("uncalibrated.v1"), List.of());
        var claim = new Claim("claim.v1", Map.of("speech", List.of("/timedObservations/0"),
                "vision", List.of("/timedObservations/0")), uncertainty);
        return new Grounding(spec.specDigest(), "profile.v1", "method.v1", VERSION, ref("source"),
                spec.sourceClock(), dimensions, ResultDisposition.REPORTED, List.of(claim), List.of());
    }

    @Test void mapsExactSourcesAndUncalibratedQualitativeUncertaintyDeterministically() {
        var result = map(children, grounding());
        assertThat(map(children, grounding())).isEqualTo(result);
        var validated = SourceGroundedCrossModalResultValidator.validateContent(result, Set.of("speech", "vision"));
        assertThat(validated.sourceRefs()).containsExactlyInAnyOrder(ref("source"), ref("audio"), ref("frame"));
        assertThat(validated.claims()).singleElement().satisfies(claim -> {
            assertThat(claim.dimensionEvidence().get("speech").sourceRef()).isEqualTo(ref("audio"));
            assertThat(claim.dimensionEvidence().get("vision").sourceRef()).isEqualTo(ref("frame"));
            assertThat(claim.uncertainty().disposition()).isEqualTo(UncertaintyDisposition.QUALITATIVE);
            assertThat(claim.uncertainty().limitationRefs()).containsExactly("uncalibrated.v1");
        });
    }

    @Test void rejectsChildWithoutTheExactGovernedClockDeclaration() {
        for (var metadata : List.of(Map.<String, Object>of(),
                Map.<String, Object>of("sourceClockId", "other", "sourceClockMappingEvidenceRef", "clock-map.v1",
                        "sourceClockTicksPerSecond", 1000, "sourceDurationTicks", 2000),
                Map.<String, Object>of("sourceClockId", "source-clock", "sourceClockMappingEvidenceRef", "clock-map.v1",
                        "sourceClockTicksPerSecond", 1000, "sourceDurationTicks", 2000,
                        "sourceClockEpochOffsetTicks", 1))) {
            var invalid = artifact("frame", metadata);
            assertThatThrownBy(() -> SourceGroundedCrossModalResultMapper.map(spec, artifact("source"),
                    Map.of("speech", artifact("audio"), "vision", invalid), children, grounding()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void rejectsDifferentProfileClockSourceDigestAndMissingEvidence() {
        var valid = grounding();
        var speech = valid.dimensions().get("speech");
        for (var wrong : List.of(
                new Grounding(valid.specDigest(), "other", valid.analysisMethodRef(), VERSION, valid.sourceRef(),
                        valid.clock(), valid.dimensions(), valid.disposition(), valid.claims(), valid.reasonRefs()),
                new Grounding(valid.specDigest(), valid.profileRef(), valid.analysisMethodRef(), VERSION, ref("other"),
                        valid.clock(), valid.dimensions(), valid.disposition(), valid.claims(), valid.reasonRefs()),
                new Grounding(valid.specDigest(), valid.profileRef(), valid.analysisMethodRef(), VERSION, valid.sourceRef(),
                        new MultimodalOperationSpec.SourceClockBinding("other", 1000, 0, "source-clock", 2000),
                        valid.dimensions(), valid.disposition(), valid.claims(), valid.reasonRefs()),
                new Grounding(valid.specDigest(), valid.profileRef(), valid.analysisMethodRef(), VERSION, valid.sourceRef(),
                        valid.clock(), Map.of("speech", new Dimension("speech", JobType.SPEECH_TO_TEXT,
                                speech.sourceRef(), SHA, "clock-map.v1", "b".repeat(64)),
                                "vision", valid.dimensions().get("vision")), valid.disposition(), valid.claims(), valid.reasonRefs()))) {
            assertThatThrownBy(() -> map(children, wrong))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var badClaim = new Claim("claim.v1", Map.of("speech", List.of("/timedObservations/99"),
                "vision", List.of("/timedObservations/0")), valid.claims().getFirst().uncertainty());
        var wrong = new Grounding(valid.specDigest(), valid.profileRef(), valid.analysisMethodRef(), VERSION,
                valid.sourceRef(), valid.clock(), valid.dimensions(), ResultDisposition.REPORTED, List.of(badClaim), List.of());
        assertThatThrownBy(() -> map(children, wrong))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsUnalignedTimedEvidenceAndAllowsExplicitAbstentionWithoutInventingClaims() {
        var changed = List.of(child("speech", "audio", JobType.SPEECH_TO_TEXT, Map.of("timedObservations",
                List.of(MultimodalOperationSpec.timedObservation("spoken", 0, 500, "other-clock", 1000)))), children.get(1));
        var old = grounding();
        var entries = (List<?>) MultimodalOperationSpec.fusedResult(spec, changed).get("observations");
        var speech = old.dimensions().get("speech");
        var changedDimensions = Map.of("speech", new Dimension("speech", speech.modality(), speech.sourceRef(), SHA,
                "clock-map.v1", (String) ((Map<?, ?>) entries.getFirst()).get("childResultDigest")),
                "vision", old.dimensions().get("vision"));
        var wrong = new Grounding(old.specDigest(), old.profileRef(), old.analysisMethodRef(), VERSION, old.sourceRef(),
                old.clock(), changedDimensions, ResultDisposition.REPORTED, old.claims(), List.of());
        assertThatThrownBy(() -> map(changed, wrong))
                .isInstanceOf(IllegalArgumentException.class);
        var abstain = new Grounding(old.specDigest(), old.profileRef(), old.analysisMethodRef(), VERSION, old.sourceRef(),
                old.clock(), changedDimensions, ResultDisposition.ABSTAINED, List.of(), List.of("clock-mismatch.v1"));
        var result = map(changed, abstain);
        assertThat(result).containsEntry("resultDisposition", "ABSTAINED").containsEntry("claims", List.of());
    }

    @Test void rejectsUntimedPointersEvenWhenTheChildContainsAnAlignedObservation() {
        var withText = List.of(child("speech", "audio", JobType.SPEECH_TO_TEXT, Map.of("text", "spoken",
                "timedObservations", List.of(MultimodalOperationSpec.timedObservation("span", 0, 500, "source-clock", 1000)))),
                children.get(1));
        var old = grounding();
        var entries = (List<?>) MultimodalOperationSpec.fusedResult(spec, withText).get("observations");
        String digest = (String) ((Map<?, ?>) entries.getFirst()).get("childResultDigest");
        var speech = old.dimensions().get("speech");
        var dims = Map.of("speech", new Dimension("speech", speech.modality(), speech.sourceRef(), SHA,
                "clock-map.v1", digest), "vision", old.dimensions().get("vision"));
        var claim = new Claim("claim.v1", Map.of("speech", List.of("/text"), "vision", List.of("/timedObservations/0")),
                old.claims().getFirst().uncertainty());
        var grounding = new Grounding(old.specDigest(), old.profileRef(), old.analysisMethodRef(), VERSION,
                old.sourceRef(), old.clock(), dims, ResultDisposition.REPORTED, List.of(claim), List.of());
        assertThatThrownBy(() -> map(withText, grounding))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("source-clock evidence");
    }

    @Test void clockMetadataAloneCannotSubstantiateAClaim() {
        var valid = grounding();
        for (String field : List.of("startTick", "endTick", "sourceClockId", "ticksPerSecond")) {
            var claim = new Claim("claim.v1", Map.of("speech", List.of("/timedObservations/0/" + field),
                    "vision", List.of("/timedObservations/0")), valid.claims().getFirst().uncertainty());
            var grounding = new Grounding(valid.specDigest(), valid.profileRef(), valid.analysisMethodRef(), VERSION,
                    valid.sourceRef(), valid.clock(), valid.dimensions(), ResultDisposition.REPORTED, List.of(claim), List.of());
            assertThatThrownBy(() -> map(children, grounding)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timed observation content");
        }

        var unlabeled = List.of(child("speech", "audio", JobType.SPEECH_TO_TEXT, Map.of("timedObservations",
                List.of(MultimodalOperationSpec.timedObservation(null, 0, 500, "source-clock", 1000)))), children.get(1));
        var entries = (List<?>) MultimodalOperationSpec.fusedResult(spec, unlabeled).get("observations");
        var speech = valid.dimensions().get("speech");
        var dimensions = Map.of("speech", new Dimension("speech", speech.modality(), speech.sourceRef(), SHA,
                "clock-map.v1", (String) ((Map<?, ?>) entries.getFirst()).get("childResultDigest")),
                "vision", valid.dimensions().get("vision"));
        var grounding = new Grounding(valid.specDigest(), valid.profileRef(), valid.analysisMethodRef(), VERSION,
                valid.sourceRef(), valid.clock(), dimensions, ResultDisposition.REPORTED, valid.claims(), List.of());
        assertThatThrownBy(() -> map(unlabeled, grounding)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("observation content");
    }

    private Map<String, Object> map(List<ProcessingJob> jobs, Grounding grounding) {
        return SourceGroundedCrossModalResultMapper.map(spec, artifact("source"),
                Map.of("speech", artifact("audio"), "vision", artifact("frame")), jobs, grounding);
    }

    private static MediaArtifact artifact(String id) {
        return artifact(id, Map.of("sourceClockId", "source-clock", "sourceClockMappingEvidenceRef", "clock-map.v1",
                "sourceClockTicksPerSecond", 1000, "sourceDurationTicks", 2000));
    }

    private static MediaArtifact artifact(String id, Map<String, Object> metadata) {
        Instant now = Instant.now();
        return new MediaArtifact("tenant", "owner", id, "av1_" + id, id, "application/octet-stream",
                1, SHA, "store-" + id, "INTERNAL", now, now.plusSeconds(3600), metadata);
    }

    private static String ref(String id) { return new MediaArtifactVersionReference(id, "av1_" + id).canonicalRef(); }

    private static ProcessingJob child(String key, String source, JobType type, Map<String, Object> result) {
        Instant now = Instant.now();
        return new ProcessingJob("job-" + key, "req:" + key, "tenant", "owner", source, type, "provider",
                JobStatus.COMPLETED, now, now, now, result, "", 1, VERSION, VERSION);
    }
}
