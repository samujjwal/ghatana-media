package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Reads the current projected OIDC workload token without retaining it between subscriber cycles. */
final class MediaNativeLifecycleSubscriberAccessTokenSource implements MediaJobWorkloadDelegation.WorkerTokenSource {
    static final String TOKEN_FILE_ENV = "MEDIA_NATIVE_LIFECYCLE_SUBSCRIBER_TOKEN_FILE";

    // Keep this aligned with OidcAccessTokenVerifier.MAX_TOKEN_CHARS. The verifier's constant is package-private.
    private static final int MAX_TOKEN_CHARS = 16_384;
    private static final int MAX_TOKEN_FILE_BYTES = MAX_TOKEN_CHARS + 2; // optional CRLF terminator

    private final Path tokenFile;

    private MediaNativeLifecycleSubscriberAccessTokenSource(Path tokenFile) {
        this.tokenFile = Objects.requireNonNull(tokenFile, "tokenFile");
    }

    static Optional<MediaNativeLifecycleSubscriberAccessTokenSource> fromEnvironment(
            Map<String, String> environment) {
        Objects.requireNonNull(environment, "environment");
        String configured = environment.get(TOKEN_FILE_ENV);
        if (configured == null || configured.isBlank()) return Optional.empty();
        if (!configured.equals(configured.strip())) {
            throw new IllegalArgumentException(TOKEN_FILE_ENV + " must not have boundary whitespace");
        }
        try {
            return Optional.of(new MediaNativeLifecycleSubscriberAccessTokenSource(Path.of(configured)));
        } catch (RuntimeException invalidPath) {
            throw new IllegalArgumentException(TOKEN_FILE_ENV + " is invalid", invalidPath);
        }
    }

    @Override public boolean ready() {
        return Files.isRegularFile(tokenFile) && Files.isReadable(tokenFile);
    }

    /** Reads the rotated projected token on every invocation; the returned value is caller-scoped only. */
    @Override public String currentToken() {
        try (InputStream input = Files.newInputStream(tokenFile)) {
            byte[] bytes = input.readNBytes(MAX_TOKEN_FILE_BYTES + 1);
            if (bytes.length > MAX_TOKEN_FILE_BYTES || input.read() != -1) {
                throw unavailable();
            }
            String content = decode(bytes);
            String token = removeOneLineTerminator(content);
            if (token.isEmpty() || token.length() > MAX_TOKEN_CHARS
                    || token.chars().anyMatch(character -> Character.isWhitespace(character)
                            || Character.isISOControl(character))) {
                throw unavailable();
            }
            return token;
        } catch (FeedException invalid) {
            throw invalid;
        } catch (IOException | RuntimeException unavailable) {
            throw unavailable();
        }
    }

    private static String decode(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalidUtf8) {
            throw unavailable();
        }
    }

    private static String removeOneLineTerminator(String value) {
        if (value.endsWith("\r\n")) return value.substring(0, value.length() - 2);
        if (value.endsWith("\n") || value.endsWith("\r")) return value.substring(0, value.length() - 1);
        return value;
    }

    private static FeedException unavailable() {
        return new FeedException(Failure.UNAVAILABLE, "current lifecycle subscriber access token is unavailable");
    }

    @Override public String toString() {
        return "MediaNativeLifecycleSubscriberAccessTokenSource[configured=true]";
    }
}
