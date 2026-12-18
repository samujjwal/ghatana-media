package com.ghatana.media.launcher;

import com.ghatana.audio.video.multimodal.engine.DelegatingMultimodalProvider;
import com.ghatana.media.runtime.MediaProcessingRuntimePort;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaProcessingProvider;
import com.ghatana.media.runtime.MediaRuntimeContracts.MultimodalOperationSpec;
import com.ghatana.multimodal.engine.SourceGroundedCrossModalResultPublisher;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaMultimodalCompositionTest {
    private final MediaProcessingRuntimePort owner = mock(MediaProcessingRuntimePort.class);
    private final SourceGroundedCrossModalResultPublisher.Authority authority =
            mock(SourceGroundedCrossModalResultPublisher.Authority.class);

    @Test void defaultCompositionLeavesExistingProviderUnqualified() {
        try (var provider = new DelegatingMultimodalProvider()) {
            assertThat(MediaMultimodalComposition.authorityFrom(Map.of())).isEmpty();
            assertThat(MediaMultimodalComposition.compose(owner, List.of(provider), null)).containsExactly(provider);
            assertThat(provider.productionEligible()).isFalse();
            assertThat(provider.capabilityProfiles()).isEmpty();
        }
    }

    @Test void explicitAuthorityReplacesOnlyTheDelegatingProviderAndCannotInventQualification() {
        when(authority.productionEligible()).thenReturn(true);
        var original = new DelegatingMultimodalProvider();
        var other = mock(MediaProcessingProvider.class);
        when(other.providerId()).thenReturn("other");
        var providers = MediaMultimodalComposition.compose(owner, List.of(other, original), authority);
        try {
            assertThat(original.ready()).isFalse();
            assertThat(providers).hasSize(2);
            assertThat(providers.getFirst()).isSameAs(other);
            assertThat(providers.getLast()).isInstanceOf(DelegatingMultimodalProvider.class);
            assertThat(providers.getLast().productionEligible()).isFalse();
            assertThat(providers.getLast().capabilityProfiles()).isEmpty();
        } finally {
            providers.forEach(MediaProcessingProvider::close);
        }
    }

    @Test void conflictingIdentityFailsBeforeClosingExistingProviders() {
        try (var original = new DelegatingMultimodalProvider()) {
            var conflict = mock(MediaProcessingProvider.class);
            when(conflict.providerId()).thenReturn(MultimodalOperationSpec.LOCAL_DELEGATING_PROVIDER_ID);
            assertThatThrownBy(() -> MediaMultimodalComposition.compose(owner, List.of(original, conflict), authority))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(original.ready()).isTrue();
        }
    }
}
