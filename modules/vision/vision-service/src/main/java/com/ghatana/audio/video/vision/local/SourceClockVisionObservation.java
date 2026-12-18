package com.ghatana.audio.video.vision.local;

import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.UseMode;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/** Projects a decoded frame onto an explicitly owner-mapped source clock. */
final class SourceClockVisionObservation {
    private SourceClockVisionObservation() { }

    /**
     * The source owner must bind sourceVideoPtsOrigin and the sourceVideoTimeBaseNumerator /
     * sourceVideoTimeBaseDenominator pair in the clock evidence. The origin is the decoder PTS
     * corresponding to sourceClockEpochOffsetTicks. The evidence must identify the exact
     * immutable artifact containing this metadata.
     */
    static boolean hasMapping(ProcessingContext context) {
        var artifact = context.artifact();
        var evidence = context.sourceAuthorization();
        var clock = MultimodalOperationSpec.declaredSourceClock(artifact.metadata());
        var epoch = MultimodalOperationSpec.declaredSourceClockEpoch(artifact.metadata());
        return evidence != null && evidence.currentAt(Clock.systemUTC()) && clock.isPresent() && epoch.isPresent()
                && context.request().jobType() == JobType.VISION && evidence.operation().equalsIgnoreCase("VISION")
                && evidence.providerId().equals(LocalOpenModelVisionProvider.PROVIDER_ID)
                && evidence.processingBoundary() == ProcessingBoundary.LOCAL && evidence.processingRegion().equals("local")
                && evidence.providerRetention() == ProviderDataRetention.NONE && evidence.useMode() == UseMode.PROCESSING
                && evidence.tenantId().equals(artifact.tenantId())
                && evidence.principalId().equals(artifact.principalId())
                && evidence.artifactId().equals(artifact.artifactId())
                && evidence.sourceVersionId().equals(artifact.versionId())
                && evidence.sourceVersion().equals(artifact.version())
                && evidence.sourceSha256().equals(artifact.sha256())
                && evidence.sourceClockEvidenceRef().equals(clock.orElseThrow().mappingEvidenceRef())
                && exact(artifact.metadata().get("sourceVideoPtsOrigin")).isPresent()
                && positive(artifact.metadata().get("sourceVideoTimeBaseNumerator")).isPresent()
                && positive(artifact.metadata().get("sourceVideoTimeBaseDenominator")).isPresent();
    }

    static List<Map<String, Object>> observations(ProcessingContext context,
            LocalOpenModelVisionProvider.DecodedFrame frame, Map<String, Object> result) {
        if (!hasMapping(context)) return List.of();
        var metadata = context.artifact().metadata();
        if (positive(metadata.get("sourceVideoTimeBaseNumerator")).orElseThrow() != frame.timeBaseNum()
                || positive(metadata.get("sourceVideoTimeBaseDenominator")).orElseThrow() != frame.timeBaseDen()) {
            return List.of();
        }
        String label = label(result);
        if (label == null || label.isBlank() || label.length() > 256) return List.of();
        var clock = MultimodalOperationSpec.declaredSourceClock(metadata).orElseThrow();
        long epoch = MultimodalOperationSpec.declaredSourceClockEpoch(metadata).orElseThrow();
        try {
            long startPts = Math.subtractExact(frame.pts(), exact(metadata.get("sourceVideoPtsOrigin")).orElseThrow());
            long endPts = Math.addExact(startPts, frame.durationPts());
            // Conversion must be integral at both ends, including the decoder time-base numerator.
            Long start = MultimodalOperationSpec.mapExtentToSourceTicks(
                    Math.multiplyExact(startPts, frame.timeBaseNum()), frame.timeBaseDen(), clock.ticksPerSecond());
            Long end = MultimodalOperationSpec.mapExtentToSourceTicks(
                    Math.multiplyExact(endPts, frame.timeBaseNum()), frame.timeBaseDen(), clock.ticksPerSecond());
            if (start == null || end == null || start < 0 || end <= start || end > clock.durationTicks()) {
                return List.of();
            }
            return List.of(MultimodalOperationSpec.timedObservation(label, Math.addExact(epoch, start),
                    Math.addExact(epoch, end), clock.clockId(), clock.ticksPerSecond()));
        } catch (ArithmeticException outsideRange) {
            return List.of();
        }
    }

    private static String label(Map<String, Object> result) {
        if (result.get("caption") instanceof String caption && !caption.isBlank()) return caption;
        if (result.get("description") instanceof String description && !description.isBlank()) return description;
        if (result.get("objects") instanceof List<?> objects) {
            for (Object object : objects) {
                if (object instanceof Map<?, ?> entry && entry.get("label") instanceof String label && !label.isBlank()) {
                    return label;
                }
            }
        }
        return null;
    }

    private static OptionalLong exact(Object value) {
        if (!(value instanceof Number number)) return OptionalLong.empty();
        try { return OptionalLong.of(new BigDecimal(number.toString()).longValueExact()); }
        catch (NumberFormatException | ArithmeticException invalid) { return OptionalLong.empty(); }
    }

    private static OptionalLong positive(Object value) {
        var parsed = exact(value);
        return parsed.isPresent() && parsed.getAsLong() > 0 ? parsed : OptionalLong.empty();
    }
}
