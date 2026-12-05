package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention;
import com.ghatana.stt.provider.LocalWhisperCppSttProvider;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MediaDevSpeechCachePolicyTest {

    @Test
    void cacheRequiresAnExplicitTransientRetentionGrant() {
        assertThat(MediaDevSpeechRuntime.permitsTransientCache(ProviderDataRetention.TRANSIENT)).isTrue();
        assertThat(MediaDevSpeechRuntime.permitsTransientCache(ProviderDataRetention.NONE)).isFalse();
        assertThat(MediaDevSpeechRuntime.permitsTransientCache(ProviderDataRetention.PERSISTENT)).isFalse();
        assertThat(MediaDevSpeechRuntime.permitsTransientCache(ProviderDataRetention.UNKNOWN)).isFalse();
    }

    @Test
    void defaultLocalWhisperProviderRetentionDoesNotEnableCache() {
        LocalWhisperCppSttProvider provider = LocalWhisperCppSttProvider.fromEnvironment(Map.of());
        try {
            assertThat(provider.providerDataRetention()).isEqualTo(ProviderDataRetention.NONE);
            assertThat(MediaDevSpeechRuntime.permitsTransientCache(provider.providerDataRetention())).isFalse();
        } finally {
            provider.close();
        }
    }
}
