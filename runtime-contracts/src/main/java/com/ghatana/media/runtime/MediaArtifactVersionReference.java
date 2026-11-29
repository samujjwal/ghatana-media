package com.ghatana.media.runtime;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;

/** Exact, canonical scalar reference to one tenant-scoped immutable Media artifact version. */
public record MediaArtifactVersionReference(String artifactId, String versionId) {
    private static final String PREFIX = "media-artifact-version:v1:";
    private static final int MAX_COMPONENT_BYTES = 128;
    private static final int MAX_REFERENCE_CHARS = 369;

    public MediaArtifactVersionReference {
        artifactId = Objects.requireNonNull(artifactId, "artifactId");
        versionId = Objects.requireNonNull(versionId, "versionId");
        if (artifactId.isBlank() || utf8(artifactId).length > MAX_COMPONENT_BYTES
                || artifactId.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("artifactId must be a bounded UTF-8 nonblank identifier");
        }
        versionId = MediaRuntimeContracts.requireOpaqueArtifactVersionId(versionId);
    }

    public static MediaArtifactVersionReference from(MediaRuntimeContracts.MediaArtifact artifact) {
        Objects.requireNonNull(artifact, "artifact");
        return new MediaArtifactVersionReference(artifact.artifactId(), artifact.versionId());
    }

    public String canonicalRef() {
        String artifact = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(utf8(artifactId));
        return PREFIX + artifact + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(utf8(versionId));
    }

    public static MediaArtifactVersionReference parse(String value) {
        Objects.requireNonNull(value, "value");
        if (!value.startsWith(PREFIX) || value.length() > MAX_REFERENCE_CHARS) {
            throw new IllegalArgumentException("artifact version reference has an invalid prefix or size");
        }
        int separator = value.lastIndexOf(':');
        if (separator < PREFIX.length()) {
            throw new IllegalArgumentException("artifact version reference is malformed");
        }
        String encodedArtifactId = value.substring(PREFIX.length(), separator);
        String encodedVersionId = value.substring(separator + 1);
        if (encodedArtifactId.isEmpty() || !encodedArtifactId.matches("[A-Za-z0-9_-]+")
                || encodedVersionId.isEmpty() || !encodedVersionId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("artifact version reference is malformed");
        }
        try {
            byte[] artifactBytes = Base64.getUrlDecoder().decode(encodedArtifactId);
            String artifactId = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(artifactBytes)).toString();
            byte[] versionBytes = Base64.getUrlDecoder().decode(encodedVersionId);
            String versionId = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(versionBytes)).toString();
            MediaArtifactVersionReference reference = new MediaArtifactVersionReference(artifactId, versionId);
            if (!reference.canonicalRef().equals(value)) {
                throw new IllegalArgumentException("artifact version reference is not canonically encoded");
            }
            return reference;
        } catch (IllegalArgumentException | CharacterCodingException invalid) {
            throw new IllegalArgumentException("artifact version reference is malformed", invalid);
        }
    }

    private static byte[] utf8(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("artifactId must be valid UTF-8", invalid);
        }
    }
}
