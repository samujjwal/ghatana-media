package com.ghatana.media.launcher;

import com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.ServiceConfigurationError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Opt-in host composition for the source-grounded multimodal provider. */
final class MediaMultimodalComposition {
    static final String ENABLED = "MEDIA_MULTIMODAL_GROUNDED_AUTHORITY_ENABLED";
    private static final Logger LOG = LoggerFactory.getLogger(MediaMultimodalComposition.class);
    private static final int MAX_RESULT_BYTES = 256 * 1024;
    private static final int UPLOAD_CHUNK_BYTES = 32 * 1024;
    private MediaMultimodalComposition() { }

    /** Deployment supplies the protected authority. No implementation means no admission. */
    static Optional<SourceGroundedCrossModalResultPublisher.Authority> authorityFrom(Map<String, String> env) {
        if (!"true".equalsIgnoreCase(env.get(ENABLED))) return Optional.empty();
        try {
            var authorities = ServiceLoader.load(SourceGroundedCrossModalResultPublisher.Authority.class).stream().toList();
            if (authorities.size() != 1) {
                LOG.warn("Source-grounded multimodal authority unavailable or ambiguous, providers={}", authorities.size());
                return Optional.empty();
            }
            return Optional.of(authorities.getFirst().get());
        } catch (ServiceConfigurationError | RuntimeException unavailable) {
            LOG.warn("Source-grounded multimodal authority could not be loaded", unavailable);
            return Optional.empty();
        }
    }

    /** The owner is captured during runtime construction and used only after startup. */
    static List<MediaProcessingProvider> compose(MediaProcessingRuntimePort owner, List<MediaProcessingProvider> providers,
            SourceGroundedCrossModalResultPublisher.Authority authority) {
        if (authority == null) return List.copyOf(providers);
        if (providers.stream().anyMatch(provider ->
                MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID.equals(provider.providerId())
                        && !(provider instanceof DelegatingMultimodalProvider))) {
            throw new IllegalStateException("multimodal provider identity is already registered");
        }
        var result = new ArrayList<MediaProcessingProvider>();
        for (var provider : providers) {
            if (MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID.equals(provider.providerId())) {
                provider.close();
            } else result.add(provider);
        }
        var publisher = new SourceGroundedCrossModalResultPublisher(owner, authority, MAX_RESULT_BYTES,
                UPLOAD_CHUNK_BYTES, Duration.ofHours(1));
        result.add(new DelegatingMultimodalProvider(publisher));
        return List.copyOf(result);
    }

}
