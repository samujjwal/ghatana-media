package com.ghatana.multimodal.engine;

import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobStatus;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingJob;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.ResultDisposition;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.Uncertainty;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.UncertaintyDisposition;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultValidator.EvidenceDisposition;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Maps owner-resolved profile claims to exact durable child observations. The owner must establish
 * claim meaning, dimension modality and source/clock lineage under the selected profile and method.
 * This mapper checks those bindings against the persisted operation and child results.
 */
public final class SourceGroundedCrossModalResultMapper {
    private SourceGroundedCrossModalResultMapper() { }

    public record Dimension(String childKey, JobType modality, String sourceRef, String sourceSha256,
                            String clockEvidenceRef, String childResultDigest) {
        public Dimension {
            Objects.requireNonNull(childKey); Objects.requireNonNull(modality); Objects.requireNonNull(sourceRef);
            Objects.requireNonNull(sourceSha256); Objects.requireNonNull(clockEvidenceRef);
            Objects.requireNonNull(childResultDigest);
        }
    }

    /** Evidence pointers are JSON pointers into the exact selected child's durable result. */
    public record Claim(String claimRef, Map<String, List<String>> evidencePointers, Uncertainty uncertainty) {
        public Claim {
            Objects.requireNonNull(claimRef);
            var copy = new LinkedHashMap<String, List<String>>();
            evidencePointers.forEach((key, value) -> copy.put(key, List.copyOf(value)));
            evidencePointers = Map.copyOf(copy);
            Objects.requireNonNull(uncertainty);
        }
    }

    /**
     * An owner-resolved decision for this exact request. Claims and uncertainty are supplied by
     * the admitted analysis owner. This type does not create qualification or permission.
     */
    public record Grounding(String specDigest, String profileRef, String analysisMethodRef,
            String configurationDigest, String sourceRef, MultimodalOperationSpec.SourceClockBinding clock,
            Map<String, Dimension> dimensions, ResultDisposition disposition, List<Claim> claims,
            List<String> reasonRefs) {
        public Grounding {
            Objects.requireNonNull(specDigest); Objects.requireNonNull(profileRef);
            Objects.requireNonNull(analysisMethodRef); Objects.requireNonNull(configurationDigest);
            Objects.requireNonNull(sourceRef); Objects.requireNonNull(clock);
            dimensions = Map.copyOf(dimensions); Objects.requireNonNull(disposition);
            claims = List.copyOf(claims); reasonRefs = List.copyOf(reasonRefs);
        }
    }

    /** Exact reference to an observation within the complete durable child-result digest. */
    public static String evidenceRef(String childResultDigest, String pointer) {
        require(childResultDigest != null && childResultDigest.matches("[a-f0-9]{64}"), "child digest");
        require(pointer != null && pointer.startsWith("/") && pointer.length() <= 256
                && pointer.chars().noneMatch(Character::isISOControl), "evidence pointer");
        return "sha256:" + childResultDigest + "#" + pointer;
    }

    public static Map<String, Object> map(MultimodalOperationSpec spec, MediaArtifact source,
            Map<String, MediaArtifact> childSources, List<ProcessingJob> children, Grounding grounding) {
        Objects.requireNonNull(spec); Objects.requireNonNull(grounding);
        children = List.copyOf(children);
        require(spec.specDigest().equals(grounding.specDigest()) && spec.sourceClock() != null
                && !spec.sourceClock().clockId().isBlank() && spec.sourceClock().durationTicks() > 0
                && spec.sourceClock().equals(grounding.clock()), "operation or clock");
        require(source != null && source.artifactId().equals(spec.sourceArtifactId())
                && source.version().value().equals(spec.sourceVersion()) && source.sha256().equals(spec.sourceSha256())
                && source.versionId().equals(spec.plan().get("sourceVersionId")), "opaque source version");
        requireSourceClock(source, spec.sourceClock());
        String sourceRef = MediaArtifactVersionReference.from(source).canonicalRef();
        require(sourceRef.equals(grounding.sourceRef()), "source");
        require(spec.plan().get("childVersionIds") instanceof Map<?, ?>, "opaque child versions");
        var versions = (Map<?, ?>) spec.plan().get("childVersionIds");
        require(versions.keySet().equals(spec.children().stream().map(c -> c.childKey())
                .collect(java.util.stream.Collectors.toSet())), "opaque child versions");
        require(spec.plan().get("analysisRequest") instanceof Map<?, ?>, "analysis request");
        var analysis = (Map<?, ?>) spec.plan().get("analysisRequest");
        require(analysis.get("criteria") instanceof Map<?, ?> && analysis.get("dimensions") instanceof List<?>,
                "analysis criteria");
        var criteria = (Map<?, ?>) analysis.get("criteria");
        require(grounding.profileRef().equals(criteria.get("profileRef"))
                && grounding.analysisMethodRef().equals(criteria.get("analysisMethodRef"))
                && grounding.configurationDigest().equals(criteria.get("configurationDigest")), "profile or method");
        var requested = new HashSet<>(((List<?>) analysis.get("dimensions")));
        require(requested.size() >= 2 && requested.equals(grounding.dimensions().keySet()), "dimensions");
        require(children.size() == spec.children().size(), "children");

        // Reuse the canonical fusion's complete-result digest and clock validation.
        var fused = MultimodalOperationSpec.fusedResult(spec, children);
        var entries = (List<?>) fused.get("observations");
        var jobs = new LinkedHashMap<String, ProcessingJob>();
        var digests = new LinkedHashMap<String, String>();
        var timing = new LinkedHashMap<String, Map<?, ?>>();
        var modalities = new HashSet<JobType>();
        var sources = new java.util.LinkedHashSet<String>();
        sources.add(sourceRef);
        for (int i = 0; i < children.size(); i++) {
            var child = children.get(i);
            var selected = spec.children().get(i);
            var entry = (Map<?, ?>) entries.get(i);
            require(child.status() == JobStatus.COMPLETED && child.jobType() == selected.jobType()
                    && child.artifactId().equals(selected.artifactId())
                    && child.expectedArtifactVersion().equals(selected.artifactVersion()), "child selection");
            var childSource = childSources.get(selected.childKey());
            require(childSource != null && childSource.tenantId().equals(source.tenantId())
                    && childSource.principalId().equals(source.principalId())
                    && childSource.artifactId().equals(selected.artifactId())
                    && childSource.sha256().equals(selected.artifactSha256())
                    && childSource.versionId().equals(versions.get(selected.childKey())), "opaque child source");
            requireSourceClock(childSource, spec.sourceClock());
            jobs.put(selected.childKey(), child);
            digests.put(selected.childKey(), (String) entry.get("childResultDigest"));
            timing.put(selected.childKey(), (Map<?, ?>) entry.get("timing"));
        }
        for (Dimension dimension : grounding.dimensions().values()) {
            var child = jobs.get(dimension.childKey());
            require(child != null && child.jobType() == dimension.modality()
                    && (dimension.modality() == JobType.SPEECH_TO_TEXT || dimension.modality() == JobType.VISION),
                    "dimension modality");
            var selected = spec.child(dimension.childKey());
            String childSource = MediaArtifactVersionReference.from(childSources.get(dimension.childKey())).canonicalRef();
            require(childSource.equals(dimension.sourceRef()) && selected.artifactSha256().equals(dimension.sourceSha256())
                    && spec.sourceClock().evidenceRef().equals(dimension.clockEvidenceRef())
                    && digests.get(dimension.childKey()).equals(dimension.childResultDigest()), "dimension provenance");
            modalities.add(dimension.modality());
        }
        require(modalities.size() >= 2 && grounding.claims().size() <= 512, "distinct modalities");
        var claims = new ArrayList<Map<String, Object>>();
        var claimRefs = new HashSet<String>();
        for (Claim claim : grounding.claims()) {
            require(claimRefs.add(claim.claimRef()) && claim.evidencePointers().keySet().equals(grounding.dimensions().keySet()),
                    "claim dimensions");
            var evidence = new LinkedHashMap<String, Object>();
            var allEvidence = new HashSet<String>();
            claim.evidencePointers().forEach((name, pointers) -> {
                var dimension = grounding.dimensions().get(name);
                var child = jobs.get(dimension.childKey());
                sources.add(dimension.sourceRef());
                require(!pointers.isEmpty() && pointers.size() <= 64 && Set.copyOf(pointers).size() == pointers.size(),
                        "evidence selection");
                // A text or caption pointer alone cannot establish source-clock alignment. Allow
                // supplementary content pointers only alongside an explicitly aligned observation.
                require(pointers.stream().anyMatch(pointer -> pointer.startsWith("/timedObservations/")),
                        "source-clock evidence is required for every reported dimension");
                var refs = new ArrayList<String>();
                for (String pointer : pointers) {
                    String ref = evidenceRef(dimension.childResultDigest(), pointer);
                    Object value = resolvePointer(child.result(), pointer);
                    require(value != null && (!(value instanceof String text) || !text.isBlank())
                            && (!(value instanceof Map<?, ?> map) || !map.isEmpty())
                            && (!(value instanceof List<?> list) || !list.isEmpty()), "empty evidence");
                    require(!pointer.equals("/timedObservations"), "unscoped timed evidence");
                    if (pointer.startsWith("/timedObservations/")) {
                        String[] path = pointer.substring("/timedObservations/".length()).split("/", -1);
                        // A clock coordinate or alignment status alone says nothing about the
                        // observed content. Bind the labeled observation or its label itself.
                        require((path.length == 1 || path.length == 2 && path[1].equals("label"))
                                && path[0].matches("0|[1-9][0-9]{0,8}"), "timed observation content");
                        int position;
                        try { position = Integer.parseInt(path[0]); }
                        catch (NumberFormatException invalid) { throw new IllegalArgumentException("timed evidence index", invalid); }
                        var timed = timing.get(dimension.childKey());
                        require(timed.get("entries") instanceof List<?> list && position >= 0 && position < list.size()
                                && list.get(position) instanceof Map<?, ?> item
                                && "TIMESTAMP_ALIGNED".equals(item.get("status"))
                                && item.get("label") instanceof String label && !label.isBlank(), "unverified source clock or observation content");
                    }
                    refs.add(ref); allEvidence.add(ref);
                }
                evidence.put(name, Map.of("sourceRef", dimension.sourceRef(), "evidenceDisposition", "PRESENT",
                        "evidenceRefs", List.copyOf(refs), "reasonRefs", List.of()));
            });
            var uncertainty = claim.uncertainty();
            require(claim.claimRef().equals(uncertainty.scopeRef())
                    && uncertainty.disposition() == UncertaintyDisposition.QUALITATIVE
                    && uncertainty.evidenceDisposition() == EvidenceDisposition.PRESENT
                    && !uncertainty.evidenceRefs().isEmpty()
                    && allEvidence.containsAll(uncertainty.evidenceRefs()), "uncertainty evidence");
            claims.add(Map.of("claimRef", claim.claimRef(), "disposition", "REPORTED",
                    "dimensionEvidence", Map.copyOf(evidence), "uncertainty", Map.of(
                            "scopeRef", uncertainty.scopeRef(), "disposition", "QUALITATIVE",
                            "evidenceDisposition", "PRESENT", "evidenceRefs", uncertainty.evidenceRefs(),
                            "limitationRefs", uncertainty.limitationRefs(), "reasonRefs", uncertainty.reasonRefs())));
        }
        require(grounding.disposition() == ResultDisposition.REPORTED ? !claims.isEmpty()
                : claims.isEmpty() && !grounding.reasonRefs().isEmpty(), "result disposition");
        var sourceList = new ArrayList<String>();
        sourceList.add(sourceRef);
        sources.stream().filter(ref -> !ref.equals(sourceRef)).sorted().forEach(sourceList::add);
        var content = Map.<String, Object>of("resultDisposition", grounding.disposition().name(),
                "sourceRefs", List.copyOf(sourceList), "claims", List.copyOf(claims), "reasonRefs", grounding.reasonRefs());
        SourceGroundedCrossModalResultValidator.validateContent(content, Set.copyOf(grounding.dimensions().keySet()));
        return content;
    }

    /** Every child must independently declare the same governed clock as the parent. */
    private static void requireSourceClock(MediaArtifact artifact, MultimodalOperationSpec.SourceClockBinding clock) {
        var declared = MultimodalOperationSpec.declaredSourceClock(artifact.metadata()).orElseThrow(
                () -> new IllegalArgumentException("unverified cross-modal source clock"));
        Object rawEpoch = artifact.metadata().get("sourceClockEpochOffsetTicks");
        require(rawEpoch == null || rawEpoch instanceof Number, "source clock epoch");
        long epoch;
        try { epoch = rawEpoch == null ? 0 : new java.math.BigDecimal(rawEpoch.toString()).longValueExact(); }
        catch (ArithmeticException | NumberFormatException invalid) {
            throw new IllegalArgumentException("unverified cross-modal source clock epoch", invalid);
        }
        require(declared.clockId().equals(clock.clockId()) && declared.mappingEvidenceRef().equals(clock.evidenceRef())
                && declared.ticksPerSecond() == clock.ticksPerSecond() && declared.durationTicks() == clock.durationTicks()
                && epoch == clock.epochOffsetTicks(), "source clock declaration");
    }

    private static Object resolvePointer(Object root, String pointer) {
        String[] segments = pointer.substring(1).split("/", -1);
        require(segments.length <= 8, "evidence pointer depth");
        Object current = root;
        for (String segment : segments) {
            require(!segment.isEmpty() && !segment.matches(".*~(?![01]).*"), "evidence pointer segment");
            String key = segment.replace("~1", "/").replace("~0", "~");
            if (current instanceof Map<?, ?> map) current = map.get(key);
            else if (current instanceof List<?> list && key.matches("0|[1-9][0-9]{0,8}")) {
                int index = Integer.parseInt(key);
                current = index < list.size() ? list.get(index) : null;
            } else return null;
        }
        return current;
    }

    private static void require(boolean condition, String field) {
        if (!condition) throw new IllegalArgumentException("unverified cross-modal " + field);
    }
}
