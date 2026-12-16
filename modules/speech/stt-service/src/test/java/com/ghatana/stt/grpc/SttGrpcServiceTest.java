package com.ghatana.stt.grpc;

import com.ghatana.media.AudioVideoLibrary;
import com.ghatana.media.common.EngineMetrics;
import com.ghatana.media.common.EngineStatus;
import com.ghatana.media.common.InferenceError;
import com.ghatana.media.common.ModelLoadingError;
import com.ghatana.media.common.ValidationError;
import com.ghatana.media.stt.api.ModelInfo;
import com.ghatana.media.stt.api.SttEngine;
import com.ghatana.media.stt.api.TranscriptionOptions;
import com.ghatana.media.stt.api.TranscriptionResult;
import com.ghatana.media.stt.api.Alternative;
import com.ghatana.media.stt.api.WordTiming;
import com.ghatana.media.stt.api.UserProfile;
import com.ghatana.stt.core.grpc.proto.*;
import com.ghatana.stt.testutil.VerifiedJwtContext;
import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Nested;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link SttGrpcService}.
 *
 * <p>Mocks {@link AudioVideoLibrary} (final class — supported by Mockito 5 inline mock-maker) 
 * and {@link SttEngine} to avoid ONNX / native-library dependencies.
 *
 * @doc.type class
 * @doc.purpose Unit tests for the STT gRPC service layer
 * @doc.layer product
 * @doc.pattern TestCase
 */
@ExtendWith(MockitoExtension.class) 
@DisplayName("SttGrpcService")
class SttGrpcServiceTest {

    @Mock
    private AudioVideoLibrary mockLibrary;

    @Mock
    private SttEngine mockEngine;

    private SttGrpcService service;
    private SimpleMeterRegistry meterRegistry;
    private Context previousContext;

    @BeforeEach
    void setUp() { 
        meterRegistry = new SimpleMeterRegistry(); 
        service = new SttGrpcService(mockLibrary, meterRegistry,
                (SttRequestAuthorization) (request -> SttRequestAuthorization.Decision.ADMITTED));
        // Explicit test fixture only; select the authorization overload.
        // Lenient: getSttEngine is not needed in every test
        lenient().when(mockLibrary.getSttEngine()).thenReturn(mockEngine); 
        previousContext = VerifiedJwtContext.create(
                "tenant-test", "00000000-0000-0000-0000-000000000001").attach();
    }

    @AfterEach
    void tearDown() {
        if (previousContext != null) Context.current().detach(previousContext);
    }

    // ─────────────────────────────────────────────────────────────
    // transcribe
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("transcribe: valid audio → text returned in response")
    void transcribe_validAudio_returnsTranscription() throws Exception { 
        byte[] audioBytes = new byte[]{0x01, 0x02, 0x03, 0x04};
        TranscriptionResult result = new TranscriptionResult( 
            "hello world", 0.95, Collections.emptyList(), Collections.emptyList(), 
            Duration.ofMillis(120), "en", "whisper-base" 
        );
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(result); 

        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.copyFrom(audioBytes)) 
            .setSampleRate(16000) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isFalse(); 
        assertThat(observer.getValue().getText()).isEqualTo("hello world");
        assertThat(observer.getValue().getConfidence()).isEqualTo(0.95f); 
        assertThat(observer.getValue().getProcessingTimeMs()).isEqualTo(120L); 
        assertThat(observer.getValue().getModelUsed()).isEqualTo("whisper-base");
        // Identity, initial request authorization, provider-boundary recheck, and
        // post-inference authorization are measured as four distinct controls.
        assertAdmissionBoundary("success", 4);
        assertDecodeBoundary("success");
        assertProviderBoundary("success");
        assertResponseBoundary("success");
    }

    @Test
    @DisplayName("transcribe accepts the maximum domain language-tag length")
    void transcribe_acceptsMaximumLanguageTagLength() throws Exception {
        String language64 = "en-x-" + "a-".repeat(29) + "a";
        assertThat(language64).hasSize(64);
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(
                new TranscriptionResult("hello", 0.9, Collections.emptyList(), Collections.emptyList(),
                        Duration.ofMillis(1), "en", "whisper-base"));
        TranscribeRequest request = TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4}))
                .setSampleRate(16_000)
                .setLanguage(language64)
                .build();
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();

        service.transcribe(request, observer);

        assertThat(observer.getError()).isNull();
        assertThat(observer.getValue().getText()).isEqualTo("hello");
        verify(mockEngine).transcribe(any(), argThat(options ->
                options.language() != null && options.language().getLanguage().equals("en")));
    }

    @Test
    @DisplayName("transcribe rejects invalid language hints before worker and provider dispatch")
    void transcribe_rejectsInvalidLanguageHintsBeforeDispatch() {
        AtomicInteger workerSubmissions = new AtomicInteger();
        SttGrpcService preflightService = new SttGrpcService(mockLibrary, meterRegistry,
                io.opentelemetry.api.GlobalOpenTelemetry.getTracer("stt-language-preflight-test"),
                request -> SttRequestAuthorization.Decision.ADMITTED,
                task -> workerSubmissions.incrementAndGet());
        List<String> invalidLanguageHints = List.of(
                "en_US", "pt", "en-x-" + "a-".repeat(29) + "aa");
        try {
            for (String language : invalidLanguageHints) {
                TranscribeRequest request = TranscribeRequest.newBuilder()
                        .setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4}))
                        .setSampleRate(16_000)
                        .setLanguage(language)
                        .build();
                CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();

                preflightService.transcribe(request, observer);

                assertThat(observer.getError()).isInstanceOf(StatusRuntimeException.class);
                assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                        .isEqualTo(Status.INVALID_ARGUMENT.getCode());
            }

            assertThat(workerSubmissions).hasValue(0);
            verifyNoInteractions(mockLibrary, mockEngine);
        } finally {
            preflightService.close();
        }
    }

    @Test
    @DisplayName("transcribe: unsupported confidence policy is rejected before engine access")
    void transcribe_rejectsUnmappedConfidenceThreshold() {
        TranscribeRequest request = TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[32_000]))
                .setSampleRate(16_000)
                .setOptions(com.ghatana.stt.core.grpc.proto.TranscriptionOptions.newBuilder()
                        .setConfidenceThreshold(0.5f).build())
                .build();
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();

        service.transcribe(request, observer);

        assertThat(observer.getError()).isInstanceOf(StatusRuntimeException.class);
        StatusRuntimeException error = (StatusRuntimeException) observer.getError();
        assertThat(error.getStatus().getCode()).isEqualTo(Status.FAILED_PRECONDITION.getCode());
        assertThat(error.getStatus().getDescription())
                .contains("STT_CONFIDENCE_THRESHOLD_NOT_ADMITTED");
        verifyNoInteractions(mockLibrary, mockEngine);
    }

    @Test
    @DisplayName("transcribe: altered request bytes are denied before provider and exact bytes are admitted")
    void transcribe_bindsExactRequestBytesToSourceAuthority() throws Exception {
        byte[] authorizedBytes = new byte[] {1, 2, 3, 4};
        byte[] alteredBytes = new byte[] {1, 2, 3, 5};
        String sourceDigest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(authorizedBytes));
        java.util.List<String> observedDigests = new java.util.ArrayList<>();
        SttGrpcService sourceBoundService = new SttGrpcService(mockLibrary, meterRegistry,
                (SttRequestAuthorization) request -> {
                    observedDigests.add(request.sourceSha256());
                    return sourceDigest.equals(request.sourceSha256())
                            ? SttRequestAuthorization.Decision.ADMITTED
                            : SttRequestAuthorization.Decision.DENIED;
                });
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(
                new TranscriptionResult("authorized transcript", 0.8, List.of(), List.of(),
                        Duration.ofMillis(1), "en", "fixture-engine"));

        CapturingObserver<TranscribeResponse> altered = new CapturingObserver<>();
        sourceBoundService.transcribe(TranscribeRequest.newBuilder()
                .setArtifactId("artifact-1")
                .setAudioData(ByteString.copyFrom(alteredBytes))
                .setSampleRate(16_000).build(), altered);

        assertThat(((StatusRuntimeException) altered.getError()).getStatus().getCode())
                .isEqualTo(Status.PERMISSION_DENIED.getCode());
        verifyNoInteractions(mockLibrary);

        CapturingObserver<TranscribeResponse> exact = new CapturingObserver<>();
        sourceBoundService.transcribe(TranscribeRequest.newBuilder()
                .setArtifactId("artifact-1")
                .setAudioData(ByteString.copyFrom(authorizedBytes))
                .setSampleRate(16_000).build(), exact);

        assertThat(exact.getValue().getText()).isEqualTo("authorized transcript");
        assertThat(observedDigests).containsExactly(
                java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(alteredBytes)),
                sourceDigest, sourceDigest, sourceDigest);
        verify(mockEngine).transcribe(any(), any(TranscriptionOptions.class));
    }

    @Test
    @DisplayName("transcribe: rights revoked during inference prevent transcript disclosure")
    void transcribe_rechecksRightsAfterInferenceBeforeDisclosingResult() throws Exception {
        byte[] audio = new byte[] {1, 2, 3, 4};
        String sourceDigest = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(audio));
        AtomicInteger authorizationCalls = new AtomicInteger();
        SttGrpcService revokingService = new SttGrpcService(mockLibrary, meterRegistry,
                (SttRequestAuthorization) request -> {
                    assertThat(request.sourceSha256()).isEqualTo(sourceDigest);
                    return authorizationCalls.incrementAndGet() < 3
                            ? SttRequestAuthorization.Decision.ADMITTED
                            : SttRequestAuthorization.Decision.REVOKED;
                });
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(
                new TranscriptionResult("must not be disclosed", 0.8, List.of(), List.of(),
                        Duration.ofMillis(1), "en", "fixture-engine"));
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();

        revokingService.transcribe(TranscribeRequest.newBuilder()
                .setArtifactId("artifact-1")
                .setAudioData(ByteString.copyFrom(audio))
                .setSampleRate(16_000).build(), observer);

        assertThat(authorizationCalls).hasValue(3);
        assertThat(observer.getValue()).isNull();
        assertThat(observer.getError()).isInstanceOf(StatusRuntimeException.class);
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.PERMISSION_DENIED.getCode());
        assertThat(failure.getStatus().getDescription()).startsWith("STT_RIGHTS_REVOKED:");
        verify(mockEngine).transcribe(any(), any(TranscriptionOptions.class));
    }

    @Test
    @DisplayName("transcribe: direct service call rejects missing verified identity before provider access")
    void transcribe_rejectsMissingVerifiedIdentityBeforeProviderAccess() {
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        TranscribeRequest request = TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4}))
                .setSampleRate(16_000)
                .build();

        Context.ROOT.run(() -> service.transcribe(request, observer));

        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.UNAUTHENTICATED.getCode());
        assertAdmissionBoundary("failure", 1);
        verifyNoInteractions(mockLibrary);
    }

    @Test
    @DisplayName("transcribe: public context strings cannot forge verified identity")
    void transcribe_rejectsForgedPublicIdentityBeforeProviderAccess() {
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        TranscribeRequest request = TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {1, 2, 3, 4}))
                .setSampleRate(16_000)
                .build();

        Context.ROOT
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_TENANT, "tenant-test")
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_SUBJECT,
                        "00000000-0000-0000-0000-000000000001")
                .run(() -> service.transcribe(request, observer));

        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.UNAUTHENTICATED.getCode());
        verifyNoInteractions(mockLibrary);
    }

    @Test
    @DisplayName("provider exception records unknown boundary outcome without sensitive labels")
    void transcribe_providerException_recordsUnknownBoundary() {
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class)))
                .thenThrow(new IllegalStateException("provider failed"));
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();

        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[]{1, 2, 3, 4})).setSampleRate(16_000).build(), observer);

        assertThat(observer.hasError()).isTrue();
        assertProviderBoundary("unknown");
    }

    @Test
    @DisplayName("cancellation after provider return records unknown boundary outcome")
    @SuppressWarnings("unchecked")
    void transcribe_cancelledAfterProviderReturn_recordsUnknownBoundary() {
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(new TranscriptionResult(
                "fixture transcript", 0.8, Collections.emptyList(), Collections.emptyList(),
                Duration.ofMillis(2), "en", "fixture-engine"));
        ServerCallStreamObserver<TranscribeResponse> observer = mock(ServerCallStreamObserver.class);
        when(observer.isCancelled()).thenReturn(false, true);

        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[]{1, 2, 3, 4})).setSampleRate(16_000).build(), observer);

        assertProviderBoundary("unknown");
        assertResponseBoundary("unknown");
    }

    private void assertProviderBoundary(String outcome) {
        var timer = meterRegistry.get("media.modality.boundary.duration")
                .tag("modality", "stt")
                .tag("service", "stt")
                .tag("boundary", "provider")
                .tag("execution_class", "model")
                .tag("outcome", outcome)
                .tag("contract_version", "v1")
                .timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.getId().getTags()).extracting("key")
                .doesNotContain("tenant", "tenant_id", "content", "request_id");
    }

    private void assertAdmissionBoundary(String outcome, long expectedCount) {
        var timer = meterRegistry.get("media.modality.boundary.duration")
                .tag("modality", "stt")
                .tag("service", "stt")
                .tag("boundary", "admission")
                .tag("execution_class", "control")
                .tag("outcome", outcome)
                .tag("contract_version", "v1")
                .timer();
        assertThat(timer.count()).isEqualTo(expectedCount);
        assertThat(timer.getId().getTags()).extracting(io.micrometer.core.instrument.Tag::getKey)
                .containsExactlyInAnyOrder("modality", "service", "boundary",
                        "execution_class", "outcome", "contract_version");
        assertThat(meterRegistry.getMeters()).allSatisfy(meter -> {
            assertThat(meter.getId().getTag("tenant")).isNull();
            assertThat(meter.getId().getTag("subject")).isNull();
            assertThat(meter.getId().getTag("request")).isNull();
            assertThat(meter.getId().getTag("content")).isNull();
        });
    }

    private void assertResponseBoundary(String outcome) {
        var timer = meterRegistry.get("media.modality.boundary.duration")
                .tag("modality", "stt")
                .tag("service", "stt")
                .tag("boundary", "response")
                .tag("execution_class", "control")
                .tag("outcome", outcome)
                .tag("contract_version", "v1")
                .timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.getId().getTags()).extracting("key")
                .containsExactlyInAnyOrder("modality", "service", "boundary", "execution_class",
                        "outcome", "contract_version");
        assertThat(meterRegistry.getMeters()).allSatisfy(meter -> {
            assertThat(meter.getId().getTag("tenant")).isNull();
            assertThat(meter.getId().getTag("tenant_id")).isNull();
            assertThat(meter.getId().getTag("request_id")).isNull();
            assertThat(meter.getId().getTag("content")).isNull();
        });
    }

    private void assertDecodeBoundary(String outcome) {
        var timer = meterRegistry.get("media.modality.boundary.duration")
                .tag("modality", "stt")
                .tag("service", "stt")
                .tag("boundary", "decode")
                .tag("execution_class", "model")
                .tag("outcome", outcome)
                .tag("contract_version", "v1")
                .timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.getId().getTags()).extracting("key")
                .containsExactlyInAnyOrder("modality", "service", "boundary", "execution_class",
                        "outcome", "contract_version");
        assertThat(meterRegistry.getMeters()).allSatisfy(meter -> {
            assertThat(meter.getId().getTag("tenant")).isNull();
            assertThat(meter.getId().getTag("request_id")).isNull();
            assertThat(meter.getId().getTag("content")).isNull();
        });
    }

    @Test
    @DisplayName("transcribe maps bounded provider metadata and marks confidence uncalibrated")
    void transcribe_mapsWordsAlternativesAndUncalibratedConfidence() throws Exception {
        byte[] audioBytes = new byte[32_000];
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(new TranscriptionResult(
                "hello world", 0.82,
                List.of(new WordTiming("hello", 0.0, 0.5, 0.8),
                        new WordTiming("world", 0.5, 1.0, 0.84)),
                List.of(new Alternative("hullo world", 0.12)),
                Duration.ofMillis(25), "en-US", "fixture-model"));
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();

        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(audioBytes)).setSampleRate(16_000)
                .setLanguage("en-US")
                .setOptions(com.ghatana.stt.core.grpc.proto.TranscriptionOptions.newBuilder()
                        .setEnableWordTimings(true).setMaxAlternatives(2).build())
                .build(), observer);

        assertThat(observer.hasError()).isFalse();
        assertThat(observer.getValue().getWordTimingsCount()).isEqualTo(2);
        assertThat(observer.getValue().getWordTimings(1).getStartMs()).isEqualTo(500L);
        assertThat(observer.getValue().getAlternativesCount()).isEqualTo(1);
        assertThat(observer.getValue().getLanguage()).isEqualTo("en-US");
        assertThat(observer.getValue().getWordTimingTimebase())
                .isEqualTo(TimestampTimebase.TIMESTAMP_TIMEBASE_UNKNOWN);
        assertThat(observer.getValue().getConfidenceCalibration())
                .isEqualTo(ConfidenceCalibration.CONFIDENCE_CALIBRATION_UNCALIBRATED);
        ArgumentCaptor<TranscriptionOptions> options = ArgumentCaptor.forClass(TranscriptionOptions.class);
        verify(mockEngine).transcribe(any(), options.capture());
        assertThat(options.getValue().enableTimestamps()).isTrue();
        assertThat(options.getValue().maxAlternatives()).isEqualTo(2);
        assertThat(options.getValue().language().toLanguageTag()).isEqualTo("en-US");
    }

    @Test
    @DisplayName("transcribe rejects malformed provider word timing with stable internal error")
    void transcribe_rejectsOverlappingProviderTimings() throws Exception {
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(new TranscriptionResult(
                "hello world", 0.82,
                List.of(new WordTiming("hello", 0.0, 0.7, 0.8),
                        new WordTiming("world", 0.5, 1.0, 0.84)),
                List.of(), Duration.ofMillis(25), "en", "fixture-model"));
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();

        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[32_000])).setSampleRate(16_000).build(), observer);

        assertThat(observer.hasError()).isTrue();
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.INTERNAL.getCode());
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getDescription())
                .isEqualTo("Invalid transcription result");
        assertResponseBoundary("failure");
    }

    @Test
    @DisplayName("transcribe: empty audio bytes → INVALID_ARGUMENT gRPC error")
    void transcribe_emptyAudio_returnsInvalidArgument() { 
        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.EMPTY) 
            .setSampleRate(16000) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isTrue(); 
        StatusRuntimeException ex = (StatusRuntimeException) observer.getError(); 
        assertThat(ex.getStatus().getCode()).isEqualTo(Status.INVALID_ARGUMENT.getCode()); 
    }

    @Test
    @DisplayName("transcribe rejects malformed RIFF header before inference")
    void transcribe_badWavHeader_returnsInvalidArgument() {
        byte[] malformed = new byte[] {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'N', 'O', 'P', 'E'};
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(malformed))
                .setSampleRate(16_000)
                .build(), observer);

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException error = (StatusRuntimeException) observer.getError();
        assertThat(error.getStatus().getCode()).isEqualTo(Status.INVALID_ARGUMENT.getCode());
        assertThat(error.getStatus().getDescription()).isEqualTo("Invalid audio input");
        assertDecodeBoundary("failure");
        verifyNoInteractions(mockEngine);
    }

    @Test
    @DisplayName("unexpected decoder failure records unknown without adding request labels")
    void decodeUnexpectedFailure_recordsUnknownBoundary() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.measureDecode(() -> {
            throw new IllegalStateException("decoder implementation failure");
        })).isInstanceOf(IllegalStateException.class);

        assertDecodeBoundary("unknown");
        verifyNoInteractions(mockLibrary, mockEngine);
    }

    @Test
    @DisplayName("transcribe rejects truncated FLAC headers as invalid input")
    void transcribe_truncatedFlacHeader_returnsInvalidArgument() {
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {'f', 'L', 'a', 'C', 0, 0}))
                .setSampleRate(16_000)
                .build(), observer);

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException error = (StatusRuntimeException) observer.getError();
        assertThat(error.getStatus().getCode()).isEqualTo(Status.INVALID_ARGUMENT.getCode());
        assertThat(error.getStatus().getDescription()).isEqualTo("Invalid audio input");
        verifyNoInteractions(mockEngine);
    }

    @Test
    @DisplayName("transcribe rejects sample rates outside supported boundaries")
    void transcribe_outOfRangeSampleRate_returnsInvalidArgument() {
        for (int sampleRate : new int[] {48_001, -1}) {
            CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
            service.transcribe(TranscribeRequest.newBuilder()
                    .setAudioData(ByteString.copyFrom(new byte[] {0x01, 0x02}))
                    .setSampleRate(sampleRate)
                    .build(), observer);

            assertThat(observer.hasError()).isTrue();
            assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                    .isEqualTo(Status.INVALID_ARGUMENT.getCode());
        }
        verifyNoInteractions(mockEngine);
    }

    @Test
    @DisplayName("transcribe rejects an invalid sample rate before worker dispatch")
    void transcribe_invalidSampleRateDoesNotSubmitWorker() {
        AtomicInteger workerSubmissions = new AtomicInteger();
        SttGrpcService preflightService = new SttGrpcService(mockLibrary, meterRegistry,
                io.opentelemetry.api.GlobalOpenTelemetry.getTracer("stt-preflight-test"),
                request -> SttRequestAuthorization.Decision.ADMITTED,
                task -> workerSubmissions.incrementAndGet());
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        try {
            preflightService.transcribe(TranscribeRequest.newBuilder()
                    .setAudioData(ByteString.copyFrom(new byte[] {0x01, 0x02}))
                    .setSampleRate(48_001)
                    .build(), observer);

            assertThat(observer.hasError()).isTrue();
            assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                    .isEqualTo(Status.INVALID_ARGUMENT.getCode());
            assertThat(workerSubmissions).hasValue(0);
            verifyNoInteractions(mockLibrary, mockEngine);
        } finally {
            preflightService.close();
        }
    }

    @Test
    @DisplayName("transcribe: ValidationError from engine → INVALID_ARGUMENT gRPC error")
    void transcribe_validationError_returnsInvalidArgument() throws Exception { 
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))) 
            .thenThrow(new ValidationError("bad audio format"));

        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.copyFrom(new byte[]{0x01, 0x02}))
            .setSampleRate(16000) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isTrue(); 
        StatusRuntimeException ex = (StatusRuntimeException) observer.getError(); 
        assertThat(ex.getStatus().getCode()).isEqualTo(Status.INVALID_ARGUMENT.getCode()); 
        assertThat(ex.getStatus().getDescription()).isEqualTo("Invalid transcription request");
    }

    @Test
    @DisplayName("transcribe: non-retryable InferenceError → INTERNAL gRPC error")
    void transcribe_nonRetryableInferenceError_returnsInternal() throws Exception { 
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))) 
            .thenThrow(new InferenceError("model crash", null, false)); 

        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.copyFrom(new byte[]{0x01, 0x02}))
            .setSampleRate(16000) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isTrue(); 
        StatusRuntimeException ex = (StatusRuntimeException) observer.getError(); 
        assertThat(ex.getStatus().getCode()).isEqualTo(Status.INTERNAL.getCode()); 
    }

    @Test
    @DisplayName("transcribe: retryable InferenceError → UNAVAILABLE gRPC error")
    void transcribe_retryableInferenceError_returnsUnavailable() throws Exception { 
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))) 
            .thenThrow(new InferenceError("backend overloaded", null, true)); 

        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.copyFrom(new byte[]{0x01, 0x02}))
            .setSampleRate(16000) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isTrue(); 
        StatusRuntimeException ex = (StatusRuntimeException) observer.getError(); 
        assertThat(ex.getStatus().getCode()).isEqualTo(Status.UNAVAILABLE.getCode()); 
    }

    @Test
    @DisplayName("transcribe: provider cancellation → CANCELLED gRPC error")
    void transcribe_cancellation_returnsCancelled() {
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class)))
                .thenThrow(new java.util.concurrent.CancellationException("provider cancelled"));

        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {0x01, 0x02}))
                .setSampleRate(16_000)
                .build(), observer);

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.CANCELLED.getCode());
        assertThat(failure.getStatus().getDescription()).isEqualTo("Transcription was cancelled");
        assertThat(failure.getStatus().getDescription()).doesNotContain("provider cancelled");
    }

    @Test
    @DisplayName("transcribe: provider timeout → DEADLINE_EXCEEDED gRPC error")
    void transcribe_timeout_returnsDeadlineExceeded() {
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class)))
                .thenThrow(new IllegalStateException("provider wrapper",
                        new java.util.concurrent.TimeoutException("provider timeout details")));

        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {0x01, 0x02}))
                .setSampleRate(16_000)
                .build(), observer);

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.DEADLINE_EXCEEDED.getCode());
        assertThat(failure.getStatus().getDescription()).isEqualTo("Transcription timed out");
        assertThat(failure.getStatus().getDescription()).doesNotContain("provider timeout details");
    }

    @Test
    @DisplayName("transcribe: cyclic provider cause chain remains sanitized and bounded")
    void transcribe_cyclicCauseChain_returnsSanitizedInternalError() {
        RuntimeException outer = new RuntimeException("private outer detail");
        RuntimeException inner = new RuntimeException("private inner detail");
        outer.initCause(inner);
        inner.initCause(outer);
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenThrow(outer);

        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>();
        service.transcribe(TranscribeRequest.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {0x01, 0x02}))
                .setSampleRate(16_000)
                .build(), observer);

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.INTERNAL.getCode());
        assertThat(failure.getStatus().getDescription()).isEqualTo("Internal error");
        assertThat(failure.getStatus().getDescription()).doesNotContain("private");
    }

    @Test
    @DisplayName("transcribe: omitted sample rate is rejected without provider dispatch")
    void transcribe_omittedSampleRate_returnsInvalidArgument() {
        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.copyFrom(new byte[]{0x01, 0x02})) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.INVALID_ARGUMENT.getCode());
        verifyNoInteractions(mockEngine);
    }

    @Test
    @DisplayName("transcribe: records stt.transcribe timer on success")
    void transcribe_recordsTimerOnSuccess() throws Exception { 
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))) 
            .thenReturn(new TranscriptionResult( 
                "metrics", 0.9, Collections.emptyList(), Collections.emptyList(),
                Duration.ofMillis(15), "en", "whisper-base"));

        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.copyFrom(new byte[]{0x01, 0x02, 0x03, 0x04}))
            .setSampleRate(16000) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isFalse(); 
        assertThat(meterRegistry.find("stt.transcribe").timer()).isNotNull();
        assertThat(meterRegistry.find("stt.transcribe").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("transcribe: records stt.transcribe timer on validation error")
    void transcribe_recordsTimerOnValidationError() { 
        TranscribeRequest request = TranscribeRequest.newBuilder() 
            .setAudioData(ByteString.EMPTY) 
            .setSampleRate(16000) 
            .build(); 
        CapturingObserver<TranscribeResponse> observer = new CapturingObserver<>(); 

        service.transcribe(request, observer); 

        assertThat(observer.hasError()).isTrue(); 
        assertThat(meterRegistry.find("stt.transcribe").timer()).isNotNull();
        assertThat(meterRegistry.find("stt.transcribe").timer().count()).isEqualTo(1L);
    }

    // ─────────────────────────────────────────────────────────────
    // loadModel (AV-001.1) 
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("loadModel: valid modelId → success response with timing")
    void loadModel_validId_succeeds() throws Exception { 
        doNothing().when(mockEngine).loadModel("whisper-base");
        when(mockEngine.getMetrics()).thenReturn(new EngineMetrics(1L, 0L, 0.0, 0L, 150_000_000L)); 

        CapturingObserver<LoadModelResponse> observer = new CapturingObserver<>(); 
        service.loadModel( 
            LoadModelRequest.newBuilder().setModelId("whisper-base").build(),
            observer);

        assertThat(observer.hasError()).isFalse(); 
        LoadModelResponse response = observer.getValue(); 
        assertThat(response.getSuccess()).isTrue(); 
        assertThat(response.getModelId()).isEqualTo("whisper-base");
        assertThat(response.getLoadTimeMs()).isGreaterThanOrEqualTo(0L); 
    }

    @Test
    @DisplayName("loadModel: blank modelId → INVALID_ARGUMENT")
    void loadModel_blankId_returnsInvalidArgument() { 
        CapturingObserver<LoadModelResponse> observer = new CapturingObserver<>(); 
        service.loadModel(LoadModelRequest.newBuilder().setModelId("").build(), observer);

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.INVALID_ARGUMENT.getCode()); 
    }

    @Test
    @DisplayName("loadModel: ModelLoadingError from engine → NOT_FOUND")
    void loadModel_modelNotFound_returnsNotFound() throws Exception { 
        doThrow(new ModelLoadingError("Model not found: whisper-xl", null)) 
            .when(mockEngine).loadModel("whisper-xl");

        CapturingObserver<LoadModelResponse> observer = new CapturingObserver<>(); 
        service.loadModel(LoadModelRequest.newBuilder().setModelId("whisper-xl").build(), observer);

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.NOT_FOUND.getCode()); 
    }

    // ─────────────────────────────────────────────────────────────
    // unloadModel (AV-001.2) 
    // ─────────────────────────────────────────────────────────────

    @Test
    void unloadModelReportsOnlyConfirmedOwnerRetirement() {
        when(mockLibrary.unloadSttModel("whisper-base")).thenReturn(AudioVideoLibrary.SttUnloadResult.UNLOADED);
        var observer = new CapturingObserver<UnloadModelResponse>();
        service.unloadModel(UnloadModelRequest.newBuilder().setModelId("whisper-base").build(), observer);
        assertThat(observer.getValue().getSuccess()).isTrue();
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    void unloadModelRefusesBusyEngine() {
        when(mockLibrary.unloadSttModel("whisper-base")).thenReturn(AudioVideoLibrary.SttUnloadResult.BUSY);
        var observer = new CapturingObserver<UnloadModelResponse>();
        service.unloadModel(UnloadModelRequest.newBuilder().setModelId("whisper-base").build(), observer);
        assertThat(Status.fromThrowable(observer.getError()).getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
    }

    @Test
    void unloadModel_unknownModel_returnsNotFound() {
        when(mockLibrary.unloadSttModel("ghost")).thenReturn(AudioVideoLibrary.SttUnloadResult.NOT_LOADED);

        CapturingObserver<UnloadModelResponse> observer = new CapturingObserver<>(); 
        service.unloadModel(UnloadModelRequest.newBuilder().setModelId("ghost").build(), observer);

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.NOT_FOUND.getCode()); 
    }

    // ─────────────────────────────────────────────────────────────
    // listModels (AV-001.3) 
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("listModels: returns all registered models")
    void listModels_returnsAll() throws Exception { 
        ModelInfo m1 = new ModelInfo("whisper-base", "Whisper Base", "1.0", 
            new Locale[]{Locale.ENGLISH}, 100_000_000L, false);
        ModelInfo m2 = new ModelInfo("whisper-large", "Whisper Large", "2.0", 
            new Locale[]{Locale.ENGLISH, Locale.FRENCH}, 200_000_000L, true);
        when(mockEngine.getAvailableModels()).thenReturn(List.of(m1, m2)); 
        when(mockEngine.getActiveModel()).thenReturn(m1); 

        CapturingObserver<ListModelsResponse> observer = new CapturingObserver<>(); 
        service.listModels(ListModelsRequest.getDefaultInstance(), observer); 

        assertThat(observer.hasError()).isFalse(); 
        ListModelsResponse response = observer.getValue(); 
        assertThat(response.getTotalCount()).isEqualTo(2); 
        assertThat(response.getLoadedCount()).isEqualTo(1); 
    }

    @Test
    @DisplayName("listModels: loadedOnly=true returns only active model")
    void listModels_loadedOnlyFilter() throws Exception { 
        ModelInfo m1 = new ModelInfo("whisper-base", "Whisper Base", "1.0", 
            new Locale[]{Locale.ENGLISH}, 100_000_000L, false);
        ModelInfo m2 = new ModelInfo("whisper-large", "Whisper Large", "2.0", 
            new Locale[]{Locale.ENGLISH}, 200_000_000L, true);
        when(mockEngine.getAvailableModels()).thenReturn(List.of(m1, m2)); 
        when(mockEngine.getActiveModel()).thenReturn(m1); 

        CapturingObserver<ListModelsResponse> observer = new CapturingObserver<>(); 
        service.listModels(ListModelsRequest.newBuilder().setIncludeLoadedOnly(true).build(), observer); 

        assertThat(observer.hasError()).isFalse(); 
        assertThat(observer.getValue().getTotalCount()).isEqualTo(1); 
        assertThat(observer.getValue().getModels(0).getModelId()).isEqualTo("whisper-base");
    }

    @Test
    @DisplayName("listModels: valid BCP-47 language filter is applied")
    void listModels_validLanguageFilterReturnsMatchingModels() {
        ModelInfo english = new ModelInfo("whisper-base", "Whisper Base", "1.0",
                new Locale[] {Locale.ENGLISH}, 100_000_000L, false);
        ModelInfo french = new ModelInfo("whisper-fr", "Whisper French", "1.0",
                new Locale[] {Locale.FRENCH}, 100_000_000L, false);
        when(mockEngine.getAvailableModels()).thenReturn(List.of(english, french));
        when(mockEngine.getActiveModel()).thenReturn(null);
        CapturingObserver<ListModelsResponse> observer = new CapturingObserver<>();

        service.listModels(ListModelsRequest.newBuilder().setLanguageFilter("en-US").build(), observer);

        assertThat(observer.getError()).isNull();
        assertThat(observer.getValue().getModelsList()).extracting(model -> model.getModelId())
                .containsExactly("whisper-base");
        verify(mockLibrary).getSttEngine();
    }

    @Test
    @DisplayName("listModels: malformed language filter fails before engine lookup")
    void listModels_malformedLanguageFilterDoesNotLookupEngine() {
        CapturingObserver<ListModelsResponse> observer = new CapturingObserver<>();

        service.listModels(ListModelsRequest.newBuilder().setLanguageFilter("en_US").build(), observer);

        assertThat(observer.getError()).isInstanceOf(StatusRuntimeException.class);
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.INVALID_ARGUMENT.getCode());
        verifyNoInteractions(mockLibrary, mockEngine);
    }

    // ─────────────────────────────────────────────────────────────
    // adaptModel (AV-001.4) 
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("adaptModel fails closed without immutable revision and admitted provider")
    void adaptModel_notAdmittedBeforeEngineAccess() {
        AdaptRequest request = AdaptRequest.newBuilder() 
            .setProfileId("p1")
            .addInteractions(Interaction.newBuilder() 
                .setCorrectedTranscript("ghatana platform agent")
                .build()) 
            .build(); 
        CapturingObserver<AdaptResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.adaptModel(request, observer));

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.FAILED_PRECONDITION.getCode());
        assertThat(failure.getStatus().getDescription()).startsWith("STT_ADAPTATION_NOT_ADMITTED:");
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("adaptModel: blank profileId remains unavailable without admission")
    void adaptModel_blankProfileId_notAdmitted() {
        CapturingObserver<AdaptResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.adaptModel(AdaptRequest.getDefaultInstance(), observer));

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.FAILED_PRECONDITION.getCode());
    }

    @Test
    @DisplayName("adaptModel: unknown profile cannot reach mutable legacy state")
    void adaptModel_unknownProfile_notAdmitted() {
        AdaptRequest request = AdaptRequest.newBuilder() 
            .setProfileId("ghost")
            .addInteractions(Interaction.newBuilder().setCorrectedTranscript("word").build())
            .build(); 
        CapturingObserver<AdaptResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.adaptModel(request, observer));

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.FAILED_PRECONDITION.getCode());
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("adaptation and correction require the trusted profile decision before feature admission")
    void adaptationAndCorrectionRequireTrustedProfileDecisionBeforeEffects() {
        java.util.List<SttRequestAuthorization.Request> requests = new java.util.ArrayList<>();
        SttGrpcService deniedService = new SttGrpcService(mockLibrary, meterRegistry,
                (SttRequestAuthorization) (request -> {
                    requests.add(request);
                    return SttRequestAuthorization.Decision.DENIED;
                }));
        CapturingObserver<AdaptResponse> adaptation = new CapturingObserver<>();
        CapturingObserver<CorrectionResponse> correction = new CapturingObserver<>();

        runWithTenantContext(() -> {
            deniedService.adaptModel(AdaptRequest.newBuilder().setProfileId("profile-1").build(), adaptation);
            deniedService.submitCorrection(CorrectionRequest.newBuilder()
                    .setProfileId("profile-2").build(), correction);
        });

        for (CapturingObserver<?> observer : List.of(adaptation, correction)) {
            assertThat(observer.hasError()).isTrue();
            StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
            assertThat(failure.getStatus().getCode()).isEqualTo(Status.PERMISSION_DENIED.getCode());
            assertThat(failure.getStatus().getDescription()).startsWith("STT_RIGHTS_DENIED:");
            assertThat(observer.getValue()).isNull();
        }
        assertThat(requests).extracting(SttRequestAuthorization.Request::operation)
                .containsExactly(SttRequestAuthorization.Operation.ADAPT_MODEL,
                        SttRequestAuthorization.Operation.SUBMIT_CORRECTION);
        assertThat(requests).extracting(SttRequestAuthorization.Request::resourceId)
                .containsExactly("profile-1", "profile-2");
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.identity().tenantId()).isEqualTo("tenant-test");
            assertThat(request.identity().subject()).isEqualTo("00000000-0000-0000-0000-000000000001");
        });
        verifyNoInteractions(mockLibrary);
    }

    // ─────────────────────────────────────────────────────────────
    // createProfile (AV-001.5) 
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("createProfile fails closed without trusted rights and consent admission")
    void createProfile_notAdmittedBeforeEngineAccess() {
        CapturingObserver<ProfileResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.createProfile(
                CreateProfileRequest.newBuilder().setDisplayName("Alice").build(), observer));

        assertThat(observer.hasError()).isTrue();
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.FAILED_PRECONDITION.getCode());
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getDescription())
                .startsWith("STT_SPEAKER_PROFILE_NOT_ADMITTED:");
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("createProfile: blank displayName remains blocked without trusted admission")
    void createProfile_blankNameNotAdmitted() {
        CapturingObserver<ProfileResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.createProfile(CreateProfileRequest.getDefaultInstance(), observer));

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.FAILED_PRECONDITION.getCode());
    }

    // ─────────────────────────────────────────────────────────────
    // getProfile (AV-001.6) 
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("getProfile fails closed without tenant-scoped admission")
    void getProfile_notAdmittedBeforeStoreAccess() {
        CapturingObserver<ProfileResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.getProfile(GetProfileRequest.newBuilder().setProfileId("p1").build(), observer));

        assertThat(observer.hasError()).isTrue();
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.FAILED_PRECONDITION.getCode());
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("getProfile: unknown profileId remains blocked without trusted admission")
    void getProfile_unknown_notAdmitted() {
        CapturingObserver<ProfileResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.getProfile(GetProfileRequest.newBuilder().setProfileId("ghost").build(), observer));

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.FAILED_PRECONDITION.getCode());
    }

    @Test
    @DisplayName("getProfile: blank profileId is blocked before store access")
    void getProfile_blankId_notAdmitted() {
        CapturingObserver<ProfileResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.getProfile(GetProfileRequest.getDefaultInstance(), observer));

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.FAILED_PRECONDITION.getCode());
    }

    // ─────────────────────────────────────────────────────────────
    // updateProfile (AV-001.7) 
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("updateProfile fails closed without trusted rights and consent admission")
    void updateProfile_notAdmittedBeforeStoreAccess() {
        UpdateProfileRequest request = UpdateProfileRequest.newBuilder() 
            .setProfileId("p1")
            .setSettings(ProfileSettings.newBuilder().setPreferredLanguage("fr").build())
            .build(); 
        CapturingObserver<ProfileResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.updateProfile(request, observer));

        assertThat(observer.hasError()).isTrue();
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.FAILED_PRECONDITION.getCode());
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("updateProfile: unknown profileId remains blocked without trusted admission")
    void updateProfile_unknown_notAdmitted() {
        CapturingObserver<ProfileResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.updateProfile(UpdateProfileRequest.newBuilder().setProfileId("ghost").build(), observer));

        assertThat(observer.hasError()).isTrue(); 
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode()) 
            .isEqualTo(Status.FAILED_PRECONDITION.getCode());
    }

    // ─────────────────────────────────────────────────────────────
    // getStatus
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("getStatus: engine READY → active model name returned")
    void getStatus_engineReady_returnsModel() throws Exception { 
        EngineStatus engineStatus = new EngineStatus( 
            EngineStatus.State.READY, "whisper-base", "1.0", 5000L, null
        );
        when(mockEngine.getStatus()).thenReturn(engineStatus); 

        CapturingObserver<StatusResponse> observer = new CapturingObserver<>(); 
        service.getStatus(StatusRequest.getDefaultInstance(), observer); 

        assertThat(observer.hasError()).isFalse(); 
        assertThat(observer.getValue().getActiveModel()).isEqualTo("whisper-base");
    }

    @Test
    @DisplayName("getStatus: include_model_info returns available models and marks the active model")
    void getStatus_includeModelInfo_returnsAvailableModels() throws Exception {
        when(mockEngine.getStatus()).thenReturn(
                new EngineStatus(EngineStatus.State.READY, "whisper-base", "1.0", 5000L, null));
        when(mockEngine.getAvailableModels()).thenReturn(List.of(
                new ModelInfo("whisper-base", "Whisper Base", "1.0",
                        new Locale[]{Locale.ENGLISH, Locale.FRENCH}, 100_000_000L, false),
                new ModelInfo("whisper-large", "Whisper Large", "2.0",
                        new Locale[]{Locale.ENGLISH}, 200_000_000L, true)));

        CapturingObserver<StatusResponse> observer = new CapturingObserver<>();
        service.getStatus(StatusRequest.newBuilder().setIncludeModelInfo(true).build(), observer);

        assertThat(observer.hasError()).isFalse();
        assertThat(observer.getValue().getAvailableModelsList())
                .extracting(com.ghatana.stt.core.grpc.proto.ModelInfo::getModelId)
                .containsExactly("whisper-base", "whisper-large");
        assertThat(observer.getValue().getAvailableModels(0).getLanguagesList())
                .containsExactly("en", "fr");
        assertThat(observer.getValue().getAvailableModels(0).getIsLoaded()).isTrue();
        assertThat(observer.getValue().getAvailableModels(1).getIsLoaded()).isFalse();
    }

    @Test
    void statusRequiresOptInForMissingMeasurementsAndNeverExposesDiagnostics() throws Exception {
        when(mockEngine.getStatus()).thenReturn(
                new EngineStatus(EngineStatus.State.BUSY, "model", "1", 1L, "private diagnostic"));
        when(mockEngine.getMetrics()).thenReturn(new EngineMetrics(90, 4, 70, 3, 0));
        when(mockLibrary.openSttSessions()).thenReturn(2);
        var request = StatusRequest.newBuilder().setIncludeMetrics(true);
        var legacy = new CapturingObserver<StatusResponse>();
        service.getStatus(request.build(), legacy);
        assertThat(Status.fromThrowable(legacy.getError()).getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        var observer = new CapturingObserver<StatusResponse>();
        service.getStatus(request.setAllowPartialMetrics(true).build(), observer);
        var status = StatusResponse.parseFrom(observer.getValue().toByteArray());
        assertThat(status.getState()).isEqualTo(com.ghatana.stt.core.grpc.proto.EngineState.ENGINE_STATE_BUSY);
        assertThat(status.toString()).doesNotContain("private diagnostic");
        assertThat(status.getMetrics().getActiveSessions()).isEqualTo(2);
        assertThat(status.getMetrics().getTotalTranscriptions()).isZero();
        assertThat(status.getMetrics().hasRealTimeFactor()).isFalse();
        assertThat(status.getMetrics().hasMemoryUsageBytes()).isFalse();
        assertThat(status.getMetrics().hasAverageConfidence()).isFalse();
    }

    @Test
    void statusSeparatesObservedZeroFromMissingConfidenceAndFencesRetiredModels() throws Exception {
        var audio = TranscribeRequest.newBuilder().setAudioData(ByteString.copyFrom(new byte[32000]))
                .setSampleRate(16000).build();
        when(mockEngine.getStatus()).thenReturn(
                new EngineStatus(EngineStatus.State.READY, "model", "1", 1L, null));
        when(mockEngine.getMetrics()).thenReturn(new EngineMetrics(100, 20, 30, 4, 1024));
        when(mockEngine.transcribe(any(), any(TranscriptionOptions.class))).thenReturn(
                new TranscriptionResult("first", 0, List.of(), List.of(), Duration.ofMillis(100), "en", "model"),
                TranscriptionResult.withoutConfidence("second", List.of(), List.of(), null, "en", "model"));
        var request = StatusRequest.newBuilder().setIncludeMetrics(true);
        service.transcribe(audio, new CapturingObserver<>());
        var first = new CapturingObserver<StatusResponse>();
        service.getStatus(request.build(), first);
        var measured = StatusResponse.parseFrom(first.getValue().toByteArray()).getMetrics();
        assertThat(measured.getTotalTranscriptions()).isOne();
        assertThat(measured.hasAverageConfidence()).isTrue();
        assertThat(measured.getAverageConfidence()).isZero();
        assertThat(measured.getMemoryUsageBytes()).isEqualTo(1024);
        assertThat(measured.getRealTimeFactor()).isPositive();
        service.transcribe(audio, new CapturingObserver<>());
        var second = new CapturingObserver<StatusResponse>();
        service.getStatus(request.setAllowPartialMetrics(true).build(), second);
        assertThat(second.getValue().getMetrics().getTotalTranscriptions()).isEqualTo(2);
        assertThat(second.getValue().getMetrics().getConfidenceSamples()).isOne();
        var replacement = org.mockito.Mockito.mock(SttEngine.class);
        when(mockLibrary.getSttEngine()).thenReturn(replacement);
        when(replacement.getStatus()).thenReturn(new EngineStatus(EngineStatus.State.READY, "model", "1", 1L, null));
        var reset = new CapturingObserver<StatusResponse>();
        service.getStatus(request.build(), reset);
        assertThat(reset.getValue().getMetrics().getTotalTranscriptions()).isZero();
        assertThat(reset.getValue().getMetrics().hasRealTimeFactor()).isFalse();
    }

    @Test
    @DisplayName("getStatus: omits available models and avoids model lookup unless requested")
    void getStatus_withoutModelInfo_doesNotLoadModelCatalog() throws Exception {
        when(mockEngine.getStatus()).thenReturn(
                new EngineStatus(EngineStatus.State.READY, "whisper-base", "1.0", 5000L, null));

        CapturingObserver<StatusResponse> observer = new CapturingObserver<>();
        service.getStatus(StatusRequest.getDefaultInstance(), observer);

        assertThat(observer.hasError()).isFalse();
        assertThat(observer.getValue().getAvailableModelsList()).isEmpty();
        verify(mockEngine, never()).getAvailableModels();
    }

    @Test
    @DisplayName("getStatus returns INTERNAL when provider status is unavailable")
    void getStatus_providerFailure_returnsInternal() throws Exception {
        when(mockEngine.getStatus()).thenThrow(new IllegalStateException("provider unavailable"));
        CapturingObserver<StatusResponse> observer = new CapturingObserver<>();

        service.getStatus(StatusRequest.getDefaultInstance(), observer);

        assertThat(observer.hasError()).isTrue();
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
            .isEqualTo(Status.INTERNAL.getCode());
    }

    @Test
    @DisplayName("healthCheck remains unhealthy until provider/model readiness checks are composed")
    void healthCheck_doesNotInferReadinessFromEngineState() {
        CapturingObserver<HealthCheckResponse> observer = new CapturingObserver<>();

        service.healthCheck(HealthCheckRequest.getDefaultInstance(), observer);

        assertThat(observer.hasError()).isFalse();
        assertThat(observer.getValue().getStatus()).isEqualTo(HealthStatus.HEALTH_STATUS_UNHEALTHY);
        assertThat(observer.getValue().getMessage())
                .isEqualTo("STT_NOT_SERVING: provider readiness unavailable");
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("provider status and model RPCs require verified identity before engine access")
    void providerAndModelRpcsRejectMissingAndForgedIdentity() {
        java.util.concurrent.atomic.AtomicBoolean readinessCalled = new java.util.concurrent.atomic.AtomicBoolean();
        service.setReadinessProbe(() -> {
            readinessCalled.set(true);
            return true;
        });

        Context.ROOT.run(() -> assertProviderStatusRpcsUnauthenticated());
        Context.ROOT
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_TENANT, "tenant-test")
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_SUBJECT,
                        "00000000-0000-0000-0000-000000000001")
                .run(() -> assertProviderStatusRpcsUnauthenticated());

        assertThat(readinessCalled).isFalse();
        verifyNoInteractions(mockLibrary);
    }

    private void assertProviderStatusRpcsUnauthenticated() {
        var status = new CapturingObserver<StatusResponse>();
        var health = new CapturingObserver<HealthCheckResponse>();
        var load = new CapturingObserver<LoadModelResponse>();
        var unload = new CapturingObserver<UnloadModelResponse>();
        var models = new CapturingObserver<ListModelsResponse>();

        service.getStatus(StatusRequest.getDefaultInstance(), status);
        service.healthCheck(HealthCheckRequest.getDefaultInstance(), health);
        service.loadModel(LoadModelRequest.newBuilder().setModelId("model").build(), load);
        service.unloadModel(UnloadModelRequest.newBuilder().setModelId("model").build(), unload);
        service.listModels(ListModelsRequest.getDefaultInstance(), models);

        assertSensitiveWriteRpcStatus(Status.UNAUTHENTICATED,
                () -> List.of(status, health, load, unload, models));
    }

    // ─────────────────────────────────────────────────────────────
    // submitCorrection
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("submitCorrection fails closed without expected-version CAS")
    void submitCorrection_notAdmittedWithoutVersionCas() {
        CapturingObserver<CorrectionResponse> observer = new CapturingObserver<>(); 
        runWithTenantContext(() -> service.submitCorrection(CorrectionRequest.getDefaultInstance(), observer));

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.FAILED_PRECONDITION.getCode());
        assertThat(failure.getStatus().getDescription()).startsWith("STT_CORRECTION_NOT_ADMITTED:");
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("submitCorrection never accepts correction input without a transcript revision or expected-version CAS")
    void submitCorrection_doesNotFabricateSuccessForPopulatedRequest() {
        CapturingObserver<CorrectionResponse> observer = new CapturingObserver<>();
        CorrectionRequest request = CorrectionRequest.newBuilder()
                .setOriginalText("recognized words")
                .setCorrectedText("corrected words")
                .setProfileId("profile-1")
                .setContextId("context-1")
                .setAudioFeatures(ByteString.copyFrom(new byte[] {1, 2, 3}))
                .build();

        runWithTenantContext(() -> service.submitCorrection(request, observer));

        assertThat(observer.hasError()).isTrue();
        StatusRuntimeException failure = (StatusRuntimeException) observer.getError();
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.FAILED_PRECONDITION.getCode());
        assertThat(failure.getStatus().getDescription())
                .startsWith("STT_CORRECTION_NOT_ADMITTED:")
                .contains("immutable transcript revision store", "expected-version CAS");
        assertThat(observer.getValue()).isNull();
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("sensitive write RPCs return UNAUTHENTICATED before admission checks when identity is missing")
    void sensitiveWritesRequireIdentityBeforeCapabilityAdmission() {
        Context.ROOT.run(() ->
                assertSensitiveWriteRpcStatus(Status.UNAUTHENTICATED, this::invokeSensitiveWriteRpcs));
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("sensitive write RPCs reject malformed principals before provider access")
    void sensitiveWritesRejectInvalidPrincipalBeforeProviderAccess() {
        io.grpc.Context.ROOT
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_TENANT, "tenant-test")
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_SUBJECT, "not-a-uuid")
                .run(() -> assertSensitiveWriteRpcStatus(Status.UNAUTHENTICATED, this::invokeSensitiveWriteRpcs));
        verify(mockLibrary, never()).getSttEngine();
    }

    private List<CapturingObserver<?>> invokeSensitiveWriteRpcs() {
        var adapt = new CapturingObserver<AdaptResponse>();
        var create = new CapturingObserver<ProfileResponse>();
        var get = new CapturingObserver<ProfileResponse>();
        var update = new CapturingObserver<ProfileResponse>();
        var correction = new CapturingObserver<CorrectionResponse>();
        service.adaptModel(AdaptRequest.getDefaultInstance(), adapt);
        service.createProfile(CreateProfileRequest.getDefaultInstance(), create);
        service.getProfile(GetProfileRequest.getDefaultInstance(), get);
        service.updateProfile(UpdateProfileRequest.getDefaultInstance(), update);
        service.submitCorrection(CorrectionRequest.getDefaultInstance(), correction);
        return List.of(adapt, create, get, update, correction);
    }

    private static void assertSensitiveWriteRpcStatus(
            Status expected,
            java.util.function.Supplier<List<CapturingObserver<?>>> call) {
        for (CapturingObserver<?> observer : call.get()) {
            assertThat(observer.hasError()).isTrue();
            assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                    .isEqualTo(expected.getCode());
        }
    }

    @Test
    @DisplayName("streamTranscribe: unauthenticated caller is rejected before engine access")
    void streamTranscribe_rejectsUnauthenticatedCaller() {
        CapturingObserver<Transcription> observer = new CapturingObserver<>();

        Context.ROOT.run(() -> service.streamTranscribe(observer));

        assertThat(observer.hasError()).isTrue();
        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
            .isEqualTo(Status.UNAUTHENTICATED.getCode());
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("streamTranscribe: admitted identity reports bounded NOT_ADMITTED span")
    void streamTranscribe_recordsNotAdmittedOutcome() {
        io.opentelemetry.api.trace.Tracer tracer = mock(io.opentelemetry.api.trace.Tracer.class);
        io.opentelemetry.api.trace.SpanBuilder builder = mock(io.opentelemetry.api.trace.SpanBuilder.class);
        io.opentelemetry.api.trace.Span span = mock(io.opentelemetry.api.trace.Span.class);
        when(tracer.spanBuilder("audiovideo.grpc.streaming")).thenReturn(builder);
        when(builder.setSpanKind(any())).thenReturn(builder);
        when(builder.setAttribute(anyString(), anyString())).thenReturn(builder);
        when(builder.setAttribute(anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(builder);
        when(builder.startSpan()).thenReturn(span);
        SttGrpcService tracedService = new SttGrpcService(mockLibrary, meterRegistry, tracer,
                request -> SttRequestAuthorization.Decision.ADMITTED); // Explicit test fixture only.
        CapturingObserver<Transcription> observer = new CapturingObserver<>();

        runWithTenantContext(() -> tracedService.streamTranscribe(observer));

        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.FAILED_PRECONDITION.getCode());
        verify(builder).setAttribute("method.name", "StreamTranscribe");
        verify(builder, never()).setAttribute(org.mockito.ArgumentMatchers.startsWith("tenant"), anyString());
        verify(builder, never()).setAttribute(org.mockito.ArgumentMatchers.startsWith("principal"), anyString());
        verify(span).setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "Media operation failed");
        verify(span).end();
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("streamTranscribe: chunks remain no-effect when durable runtime session is unavailable")
    void streamTranscribe_doesNotAcceptChunksWithoutRuntimeSession() {
        CapturingObserver<Transcription> response = new CapturingObserver<>();
        Context previous = VerifiedJwtContext.create(
                "tenant-test", "00000000-0000-0000-0000-000000000001").attach();
        StreamObserver<AudioChunk> request;
        try {
            request = service.streamTranscribe(response);
        } finally {
            Context.current().detach(previous);
        }

        assertThat(response.hasError()).isTrue();
        assertThat(((StatusRuntimeException) response.getError()).getStatus().getCode())
                .isEqualTo(Status.FAILED_PRECONDITION.getCode());
        assertThat(((StatusRuntimeException) response.getError()).getStatus().getDescription())
                .contains("STT_STREAM_SESSION_NOT_ADMITTED");

        request.onNext(AudioChunk.newBuilder()
                .setAudioData(ByteString.copyFrom(new byte[] {1, 2}))
                .setSampleRate(16_000)
                .setTimestampMs(0)
                .setSessionId("session-fixture")
                .setSequence(1)
                .build());
        request.onCompleted();

        assertThat(response.getValue()).isNull();
        verify(mockLibrary, never()).getSttEngine();
    }

    @Test
    @DisplayName("streamTranscribe: invalid identity is rejected before span creation")
    void streamTranscribe_invalidIdentityDoesNotCreateSpan() {
        io.opentelemetry.api.trace.Tracer tracer = mock(io.opentelemetry.api.trace.Tracer.class);
        SttGrpcService tracedService = new SttGrpcService(mockLibrary, meterRegistry, tracer,
                request -> SttRequestAuthorization.Decision.ADMITTED); // Explicit test fixture only.
        CapturingObserver<Transcription> observer = new CapturingObserver<>();

        io.grpc.Context.ROOT
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_TENANT, "tenant-test")
                .withValue(com.ghatana.audio.video.common.security.JwtServerInterceptor.CTX_SUBJECT, "not-a-uuid")
                .run(() -> tracedService.streamTranscribe(observer));

        assertThat(((StatusRuntimeException) observer.getError()).getStatus().getCode())
                .isEqualTo(Status.UNAUTHENTICATED.getCode());
        verifyNoInteractions(tracer);
    }

    // ─────────────────────────────────────────────────────────────
    // Test infrastructure
    // ─────────────────────────────────────────────────────────────

    // ─────────────────────────────────────────────────────────────
    // P50/P95/P99 histogram configuration tests (AV-M1)
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("STT transcribe timer — P50/P95/P99 histogram configuration")
    class StreamingLatencyHistogramTests {

        private SimpleMeterRegistry histogramRegistry;
        private Timer transcribeTimer;

        @BeforeEach
        void setUp() { 
            histogramRegistry = new SimpleMeterRegistry(); 
            // Constructing the real SttGrpcService wires the timer with publishPercentiles()
            SttGrpcServiceTestFixture.create(mockLibrary, histogramRegistry);
            transcribeTimer = histogramRegistry.find("stt.transcribe").timer(); 
        }

        @Test
        @DisplayName("transcribe timer registered in registry after service construction")
        void transcribeTimer_registeredInRegistry() { 
            assertThat(transcribeTimer).isNotNull(); 
        }

        @Test
        @DisplayName("transcribe timer P50 percentile is tracked (not NaN) after recording")
        void transcribeTimer_p50PercentileTracked_afterRecording() { 
            transcribeTimer.record(100, TimeUnit.MILLISECONDS); 

            assertThat(transcribeTimer.percentile(0.50, TimeUnit.MILLISECONDS))
                .isNotNaN(); 
        }

        @Test
        @DisplayName("transcribe timer P95 percentile is tracked (not NaN) after recording")
        void transcribeTimer_p95PercentileTracked_afterRecording() { 
            transcribeTimer.record(100, TimeUnit.MILLISECONDS); 

            assertThat(transcribeTimer.percentile(0.95, TimeUnit.MILLISECONDS))
                .isNotNaN(); 
        }

        @Test
        @DisplayName("transcribe timer P99 percentile is tracked (not NaN) after recording")
        void transcribeTimer_p99PercentileTracked_afterRecording() { 
            transcribeTimer.record(200, TimeUnit.MILLISECONDS); 

            assertThat(transcribeTimer.percentile(0.99, TimeUnit.MILLISECONDS))
                .isNotNaN(); 
        }
    }

    static class CapturingObserver<T> implements StreamObserver<T> {
        private T value;
        private Throwable error;

        @Override public void onNext(T value) { this.value = value; } 
        @Override public void onError(Throwable t) { this.error = t; } 
        @Override public void onCompleted() {} 

        T getValue() { return value; } 
        boolean hasError() { return error != null; } 
        Throwable getError() { return error; } 
    }
    private static void runWithTenantContext(Runnable action) {
        VerifiedJwtContext.create("tenant-test", "00000000-0000-0000-0000-000000000001").run(action);
    }

}
