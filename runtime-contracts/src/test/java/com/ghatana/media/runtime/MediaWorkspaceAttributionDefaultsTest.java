package com.ghatana.media.runtime;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;

class MediaWorkspaceAttributionDefaultsTest {

    @Test
    void legacyArtifactStoreCannotSilentlyDropWorkspaceAttribution() {
        var store = legacyImplementation(MediaRuntimeContracts.MediaArtifactStore.class);

        assertThatThrownBy(() -> store.begin(null, "key", "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.beginWithLifecycleIntent(null, "key", "RESTRICTED", "origin", "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.beginDeliveryPackage(null, "key", "RESTRICTED", "origin", "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.beginReconciledDeliveryPackage(null, "attempt", "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.beginLiveSessionOutput(null, "key", "RESTRICTED", "origin", "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
    }

    @Test
    void legacyJobStoreCannotSilentlyDropWorkspaceAttribution() {
        var store = legacyImplementation(MediaRuntimeContracts.MediaJobStore.class);

        assertThatThrownBy(() -> store.create(null, "digest", "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.create(null, "digest", null, null, null, "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.createRenderJob(null, "digest", null, null, "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.createRenderJob(null, "digest", null, "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.createTranscodeJob(null, "digest", null, null, "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
        assertThatThrownBy(() -> store.createTranscodeJob(null, "digest", null, null, null, "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
    }

    @Test
    void legacyStreamStoreCannotSilentlyDropWorkspaceAttribution() {
        var store = legacyImplementation(MediaRuntimeContracts.MediaStreamSessionStore.class);

        assertThatThrownBy(() -> store.createWithLifecycleIntent(null, null, null, "workspace"))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("workspace attribution");
    }

    private static <T> T legacyImplementation(Class<T> contract) {
        InvocationHandler handler = (proxy, method, arguments) -> {
            if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, arguments);
            throw new AssertionError("workspace-aware default unexpectedly delegated to a legacy method");
        };
        return contract.cast(Proxy.newProxyInstance(
                contract.getClassLoader(), new Class<?>[] {contract}, handler));
    }
}
