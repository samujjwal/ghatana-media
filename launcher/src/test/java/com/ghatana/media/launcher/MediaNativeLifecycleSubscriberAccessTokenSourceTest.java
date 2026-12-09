package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaNativeLifecycleSubscriberAccessTokenSourceTest {
    private static final int MAX_TOKEN_CHARS = 16_384;

    @TempDir Path tempDir;

    @Test
    void readsRotatedProjectedTokenOnEveryCallWithoutExposingItsValueInStringForm() throws IOException {
        Path tokenFile = Files.writeString(tempDir.resolve("token"), "service-token-one\n");
        var source = source(tokenFile);

        assertThat(source.ready()).isTrue();
        assertThat(source.currentToken()).isEqualTo("service-token-one");
        assertThat(source.toString()).doesNotContain("service-token-one");

        Files.writeString(tokenFile, "service-token-two\r\n");
        assertThat(source.currentToken()).isEqualTo("service-token-two");
    }

    @Test
    void acceptsVerifierMaximumWithOneOptionalLineTerminator() throws IOException {
        String maximum = "x".repeat(MAX_TOKEN_CHARS);
        Path tokenFile = Files.writeString(tempDir.resolve("token"), maximum + "\r\n");

        assertThat(source(tokenFile).currentToken()).isEqualTo(maximum);
    }

    @Test
    void rejectsBlankMultilineWhitespaceControlAndOversizedContents() throws IOException {
        for (String content : new String[] {
                "", " \n", "token\nsecond", "token with-space", "token\ttab", "token\u0001control",
                "x".repeat(MAX_TOKEN_CHARS + 1)
        }) {
            Path tokenFile = Files.writeString(tempDir.resolve("token"), content);
            assertUnavailable(source(tokenFile));
        }
    }

    @Test
    void rejectsInvalidUtf8AndMissingFiles() throws IOException {
        Path tokenFile = tempDir.resolve("token");
        Files.write(tokenFile, new byte[] {(byte) 0xc3, (byte) 0x28});
        assertUnavailable(source(tokenFile));

        var missing = source(tempDir.resolve("missing"));
        assertThat(missing.ready()).isFalse();
        assertUnavailable(missing);
    }

    @Test
    void environmentConfigurationIsOptionalAndDoesNotAcceptBoundaryWhitespace() {
        assertThat(MediaNativeLifecycleSubscriberAccessTokenSource.fromEnvironment(Map.of())).isEmpty();
        assertThatThrownBy(() -> MediaNativeLifecycleSubscriberAccessTokenSource.fromEnvironment(
                Map.of(MediaNativeLifecycleSubscriberAccessTokenSource.TOKEN_FILE_ENV, " /tmp/token")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(MediaNativeLifecycleSubscriberAccessTokenSource.TOKEN_FILE_ENV);
    }

    @Test
    void subscriberAcceptsExactlyOneTokenSourceAndRejectsMixedOrPartialCredentials() throws IOException {
        Path projectedToken = Files.writeString(tempDir.resolve("projected-token"), "token");
        Path clientSecret = Files.writeString(tempDir.resolve("subscriber-client-secret"), "secret");
        Map<String, String> fileConfig = Map.of(
                MediaNativeLifecycleSubscriberAccessTokenSource.TOKEN_FILE_ENV, projectedToken.toString());
        Map<String, String> clientConfig = Map.of(
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_TOKEN_URL_ENV,
                "https://shared-https:9443/realms/ghatana-media/protocol/openid-connect/token",
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_ID_ENV,
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_ID,
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_SECRET_FILE_ENV,
                clientSecret.toString());

        assertThat(MediaNativeLifecycleSubscriberWorker.tokenSourceFromEnvironment(Map.of())).isEmpty();
        assertThat(MediaNativeLifecycleSubscriberWorker.tokenSourceFromEnvironment(fileConfig))
                .get().isInstanceOf(MediaNativeLifecycleSubscriberAccessTokenSource.class);
        assertThat(MediaNativeLifecycleSubscriberWorker.tokenSourceFromEnvironment(clientConfig))
                .get().isInstanceOf(MediaJobWorkloadAccessTokenSource.class);

        Map<String, String> mixed = new java.util.HashMap<>(clientConfig);
        mixed.putAll(fileConfig);
        assertThatThrownBy(() -> MediaNativeLifecycleSubscriberWorker.tokenSourceFromEnvironment(mixed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("lifecycle subscriber token sources are mutually exclusive");

        Map<String, String> partial = Map.of(
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_ID_ENV,
                MediaJobWorkloadAccessTokenSource.LIFECYCLE_SUBSCRIBER_CLIENT_ID);
        assertThatThrownBy(() -> MediaNativeLifecycleSubscriberWorker.tokenSourceFromEnvironment(partial))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MediaNativeLifecycleSubscriberAccessTokenSource source(Path path) {
        return MediaNativeLifecycleSubscriberAccessTokenSource.fromEnvironment(Map.of(
                MediaNativeLifecycleSubscriberAccessTokenSource.TOKEN_FILE_ENV, path.toString())).orElseThrow();
    }

    private static void assertUnavailable(MediaNativeLifecycleSubscriberAccessTokenSource source) {
        assertThatThrownBy(source::currentToken)
                .isInstanceOf(FeedException.class)
                .extracting(failure -> ((FeedException) failure).failure())
                .isEqualTo(Failure.UNAVAILABLE);
    }
}
