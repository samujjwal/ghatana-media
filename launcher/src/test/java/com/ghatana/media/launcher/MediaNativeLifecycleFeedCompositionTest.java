package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Policy;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.StoreFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleFeedCompositionTest {
    private static final AtomicInteger STORE_CONSTRUCTORS = new AtomicInteger();

    @Test
    void brokenInstalledPolicyDescriptorLeavesTheOptionalFeedUnavailable(@TempDir Path root) throws Exception {
        String policyDescriptor = "META-INF/services/" + Policy.class.getName();
        String factoryDescriptor = "META-INF/services/" + StoreFactory.class.getName();
        Files.createDirectories(root.resolve("META-INF/services"));
        Files.writeString(root.resolve(policyDescriptor), "fixture.missing.InstalledPolicy\n");
        Files.writeString(root.resolve(factoryDescriptor), UnexpectedStoreFactory.class.getName() + "\n");

        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (var installed = new URLClassLoader(new URL[] {root.toUri().toURL()}, previous) {
            @Override public Enumeration<URL> getResources(String name) throws IOException {
                if (policyDescriptor.equals(name) || factoryDescriptor.equals(name)) return findResources(name);
                return super.getResources(name);
            }
        }) {
            thread.setContextClassLoader(installed);
            try (var feed = MediaNativeLifecycleFeedService.compose(Map.of())) {
                assertThat(feed.ready()).isFalse();
                assertThat(STORE_CONSTRUCTORS).hasValue(0);
                assertThatThrownBy(() -> feed.readCheckpoint(null))
                        .isInstanceOfSatisfying(FeedException.class, failure ->
                                assertThat(failure.failure()).isEqualTo(MediaNativeLifecycleFeedContracts.Failure.UNAVAILABLE));
            } finally {
                thread.setContextClassLoader(previous);
            }
        }
    }

    public static final class UnexpectedStoreFactory implements StoreFactory {
        public UnexpectedStoreFactory() { STORE_CONSTRUCTORS.incrementAndGet(); }
        @Override public String factoryId() { throw new AssertionError(); }
        @Override public MediaNativeLifecycleFeedContracts.Store create(Map<String, String> environment) {
            throw new AssertionError();
        }
    }
}
