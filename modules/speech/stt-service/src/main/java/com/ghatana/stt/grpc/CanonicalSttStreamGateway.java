package com.ghatana.stt.grpc;

import com.ghatana.audio.video.common.security.JwtServerInterceptor;
import com.ghatana.stt.core.grpc.proto.AudioChunk;
import com.ghatana.stt.core.grpc.proto.Transcription;

/** Host-owned integration with the canonical Media stream, source and provider authorities. */
public interface CanonicalSttStreamGateway {
    /** Immutable source identity resolved from the owned canonical session, never from caller metadata. */
    record Source(String artifactId, String versionId, String sha256) {
        public Source {
            if (artifactId == null || artifactId.isBlank() || artifactId.length() > 256
                    || versionId == null || versionId.isBlank() || versionId.length() > 256
                    || sha256 == null || !sha256.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("invalid canonical STT source");
            }
        }
    }

    /**
     * Resolve only the exact principal-owned session and validate its connection token. Opening
     * must not dispatch processing. The host must enforce source, clock, lease and rights fences
     * when accepting each frame, including equality of the supplied PCM and authoritative source.
     */
    Session open(JwtServerInterceptor.VerifiedIdentity identity, String sessionId, byte[] connectionToken);

    interface Session extends AutoCloseable {
        Source source();
        /** Return an actual provider result or null when no result is ready. Wire sequences start at 1. */
        Transcription accept(AudioChunk chunk);
        /** Commit EOS and return a real final provider result. An ACK alone is insufficient. */
        Transcription finish();
        /** Release local resources without asserting cancellation or replay of an unknown effect. */
        @Override void close();
    }
}
