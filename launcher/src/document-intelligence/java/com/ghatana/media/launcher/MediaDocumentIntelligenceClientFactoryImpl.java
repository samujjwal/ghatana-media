package com.ghatana.media.launcher;

import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceV1;
import com.ghatana.audio.video.vision.scenetext.DocumentIntelligenceSceneTextFactory;
import com.ghatana.audio.video.vision.scenetext.MediaRuntimeSceneTextSource;
import com.ghatana.audio.video.vision.scenetext.SceneTextRecognitionService;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import dev.ghatana.documentintelligence.client.DocumentIntelligenceClient;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/** Optional adapter from Media's scene-text port to the published, source-free DI Java client. */
public final class MediaDocumentIntelligenceClientFactoryImpl implements DocumentIntelligenceSceneTextFactory {
    static final String ENDPOINT_ENV = "MEDIA_DOCUMENT_INTELLIGENCE_ENDPOINT";
    static final String TRUST_ZONE_ENV = "MEDIA_DOCUMENT_INTELLIGENCE_TRUST_ZONE";
    static final String PROFILE_ENV = "MEDIA_DOCUMENT_INTELLIGENCE_PROFILE";
    static final String BOUNDARY_ENV = "MEDIA_DOCUMENT_INTELLIGENCE_PROCESSING_BOUNDARY";
    static final String REGION_ENV = "MEDIA_DOCUMENT_INTELLIGENCE_PROCESSING_REGION";
    static final String PROFILE_ID = "increment4a-en-v1";
    static final String LOCAL_TRUST_ZONE = "media-controlled-local";
    static final String PROVIDER_REF = "ghatana.paddleocr";
    static final String PROVIDER_VERSION = "0.1.0";
    static final String MODEL_REF = "PP-OCRv5-en";
    static final String MODEL_VERSION = "PP-OCRv5-local-en";
    static final String WORKER_CAPABILITY_VERSION = "document-intelligence-worker.v1";
    private static final int MAX_UPLOAD_BYTES = 20 * 1024 * 1024;

    @Override
    public Optional<Binding> compose(Map<String, String> environment,
                                     MediaProcessingRuntimePort mediaRuntimePort,
                                     Optional<SceneTextRecognitionService.OperationIdentityReservation> operationIdentityReservation) {
        String endpoint = environment.get(ENDPOINT_ENV);
        if (endpoint == null || endpoint.isBlank()) return Optional.empty();
        requireExact(environment, TRUST_ZONE_ENV, LOCAL_TRUST_ZONE);
        requireExact(environment, PROFILE_ENV, PROFILE_ID);
        requireExact(environment, BOUNDARY_ENV, "LOCAL");
        requireExact(environment, REGION_ENV, "local");
        final URI endpointUri;
        try {
            endpointUri = URI.create(endpoint);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(ENDPOINT_ENV + " is invalid");
        }
        if (!"https".equalsIgnoreCase(endpointUri.getScheme())
                || !"shared-https".equalsIgnoreCase(endpointUri.getHost())
                || endpointUri.getPort() != 9444 || endpointUri.getRawPath() != null && !endpointUri.getRawPath().isEmpty()
                || endpointUri.getRawQuery() != null || endpointUri.getRawFragment() != null
                || endpointUri.getUserInfo() != null) {
            throw new IllegalArgumentException(ENDPOINT_ENV + " must be the private TLS Document Intelligence route https://shared-https:9444");
        }
        requireExact(environment, "MEDIA_DOCUMENT_INTELLIGENCE_PROVIDER_REF", PROVIDER_REF);
        requireExact(environment, "MEDIA_DOCUMENT_INTELLIGENCE_PROVIDER_VERSION", PROVIDER_VERSION);
        requireExact(environment, "MEDIA_DOCUMENT_INTELLIGENCE_MODEL_REF", MODEL_REF);
        requireExact(environment, "MEDIA_DOCUMENT_INTELLIGENCE_MODEL_VERSION", MODEL_VERSION);
        requireExact(environment, "MEDIA_DOCUMENT_INTELLIGENCE_WORKER_CAPABILITY_VERSION", WORKER_CAPABILITY_VERSION);
        MediaJobWorkloadAccessTokenSource credentials = MediaJobWorkloadAccessTokenSource
                .documentIntelligenceFromEnvironment(environment)
                .orElseThrow(() -> new IllegalArgumentException("dedicated Document Intelligence workload credentials are required"));
        if (!credentials.ready()) {
            throw new IllegalArgumentException("dedicated Document Intelligence workload credentials are unavailable");
        }
        var clientConfig = new DocumentIntelligenceClient.Config(endpointUri, Duration.ofSeconds(3),
                MAX_UPLOAD_BYTES, 32 * 1024 * 1024, 256);
        var client = new DocumentIntelligenceClient(clientConfig,
                scope -> credentials.currentToken());
        String tenantId = required(environment, "MEDIA_DOCUMENT_INTELLIGENCE_TENANT_ID");
        String serviceSubject = required(environment, "MEDIA_DOCUMENT_INTELLIGENCE_SERVICE_SUBJECT");
        DocumentIntelligenceV1 di = new MediaDocumentIntelligenceV1Adapter(client,
                new DocumentIntelligenceClient.Scope(tenantId, serviceSubject));
        var policy = new SceneTextRecognitionService.Policy(PROVIDER_REF, PROVIDER_VERSION, MODEL_REF,
                // CPU OCR can exceed 45 seconds under local model load. Stay below the 120s worker limit.
                MODEL_VERSION, java.util.Set.of("image/png"), java.util.Set.of("en"), 110_000,
                Map.of("maxPages", 1, "maxBlocks", 5_000, "maxLines", 2_000,
                        "maxTextCharacters", 8_192, "maxImageDimensionPx", 8_192,
                        "maxImageFrames", 1, "maxDecodedImageBytes", 67_108_864));
        var source = new MediaRuntimeSceneTextSource(mediaRuntimePort,
                com.ghatana.audio.video.vision.video.DevFrameExtractionClient.configured(environment),
                new MediaRuntimeSceneTextSource.LocalProcessingProfile(PROVIDER_REF, PROVIDER_VERSION,
                        MediaDevVerifiedLicenseCatalog.loadProduct(environment).consentRequiredDigests()));
        var recognition = new SceneTextRecognitionService(Optional.of(di), source, policy,
                Optional.of(source), operationIdentityReservation);
        return Optional.of(new Binding(recognition, source));
    }

    private static void requireExact(Map<String, String> environment, String name, String expected) {
        if (!expected.equals(environment.get(name))) {
            throw new IllegalArgumentException(name + " must equal the admitted Document Intelligence profile value");
        }
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must identify the provisioned Document Intelligence workload");
        }
        return value.trim();
    }
}
