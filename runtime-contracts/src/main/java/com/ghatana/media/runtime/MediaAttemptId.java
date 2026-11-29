package com.ghatana.media.runtime;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Deterministic attempt identity derived from Media's persisted attempt key. */
public final class MediaAttemptId {
    private static final String PREFIX = "media-attempt-v1:";

    private MediaAttemptId() { }

    /**
     * Derives the versioned opaque attempt ID from the canonical
     * {@code (tenantId, jobId, attemptNumber)} persistence key. Each UTF-8
     * field is preceded by a four-byte big-endian byte length, followed by the
     * positive four-byte big-endian attempt number.
     */
    public static String fromPersistedKey(String tenantId, String jobId, int attemptNumber) {
        byte[] tenant = requiredUtf8(tenantId, "tenantId");
        byte[] job = requiredUtf8(jobId, "jobId");
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be positive");
        }

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateLengthPrefixed(digest, tenant);
            updateLengthPrefixed(digest, job);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(attemptNumber).array());
            return PREFIX + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static byte[] requiredUtf8(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException(field + " must be valid UTF-8", invalid);
        }
    }

    private static void updateLengthPrefixed(MessageDigest digest, byte[] value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
        digest.update(value);
    }
}
