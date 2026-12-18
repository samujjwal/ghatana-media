package com.ghatana.stt.provider;

import com.ghatana.media.runtime.MediaRuntimeContracts.JobType;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingBoundary;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProcessingContext;
import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.Request;
import com.ghatana.stt.local.LocalMediaAudioExtractor.AudioSpan;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;

/** Bind the measured first audio stream to its owner's exact immutable source and clock. */
final class SourceClockAudioObservation {
    private SourceClockAudioObservation() { }

    static boolean authorized(ProcessingContext context, String providerVersion) {
        var artifact = context.artifact();
        var job = context.request();
        var evidence = context.sourceAuthorization();
        var metadata = artifact.metadata();
        var clock = MultimodalOperationSpec.declaredSourceClock(metadata);
        Long rate = exact(metadata.get("sourceAudioTimeBaseDenominator"));
        return clock.isPresent() && MultimodalOperationSpec.declaredSourceClockEpoch(metadata).isPresent()
                && exact(metadata.get("sourceAudioPtsOrigin")) != null
                && Long.valueOf(1).equals(exact(metadata.get("sourceAudioTimeBaseNumerator")))
                && rate != null && rate > 0 && evidence != null && evidence.currentAt(Clock.systemUTC())
                && job.jobType() == JobType.SPEECH_TO_TEXT && job.tenantId().equals(artifact.tenantId())
                && job.principalId().equals(artifact.principalId()) && job.artifactId().equals(artifact.artifactId())
                && job.expectedArtifactVersion().equals(artifact.version().value())
                && (job.providerHint().isEmpty() || job.providerHint().equals(LocalWhisperCppSttProvider.PROVIDER_ID))
                && job.governanceContext().permitsRegion("local")
                && evidence.matches(new Request(job.tenantId(), job.principalId(), job.artifactId(), artifact.version(),
                        artifact.sha256(), job.jobType().name(), job.governanceContext().purpose(),
                        LocalWhisperCppSttProvider.PROVIDER_ID, providerVersion, ProcessingBoundary.LOCAL,
                        "local", ProviderDataRetention.NONE, artifact.versionId()))
                && evidence.sourceClockEvidenceRef().equals(clock.orElseThrow().mappingEvidenceRef());
    }

    static List<Map<String, Object>> observations(ProcessingContext context, String providerVersion, AudioSpan span,
                                                  long resampledCount, int resampledRate) {
        if (span == null || !authorized(context, providerVersion) || resampledRate != 16_000
                || span.sampleCount() < 1 || span.sampleRate() < 1) return List.of();
        var metadata = context.artifact().metadata();
        if (exact(metadata.get("sourceAudioTimeBaseDenominator")) != span.sampleRate()) return List.of();
        Long expected = MultimodalOperationSpec.mapExtentToSourceTicks(span.sampleCount(), span.sampleRate(), resampledRate);
        if (expected == null || expected != resampledCount) return List.of();
        var clock = MultimodalOperationSpec.declaredSourceClock(metadata).orElseThrow();
        long epoch = MultimodalOperationSpec.declaredSourceClockEpoch(metadata).orElseThrow();
        try {
            long offset = Math.subtractExact(span.startPts(), exact(metadata.get("sourceAudioPtsOrigin")));
            Long start = MultimodalOperationSpec.mapExtentToSourceTicks(offset, span.sampleRate(), clock.ticksPerSecond());
            Long end = MultimodalOperationSpec.mapExtentToSourceTicks(Math.addExact(offset, span.sampleCount()),
                    span.sampleRate(), clock.ticksPerSecond());
            if (start == null || end == null || end <= start || end > clock.durationTicks()) return List.of();
            return List.of(MultimodalOperationSpec.timedObservation("transcript-span", Math.addExact(epoch, start),
                    Math.addExact(epoch, end), clock.clockId(), clock.ticksPerSecond()));
        } catch (ArithmeticException overflow) {
            return List.of();
        }
    }

    private static Long exact(Object value) {
        if (!(value instanceof Number number)) return null;
        try { return new BigDecimal(number.toString()).longValueExact(); }
        catch (NumberFormatException | ArithmeticException invalid) { return null; }
    }
}
