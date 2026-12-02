package com.ghatana.media.provider.aws;

import java.sql.Timestamp;
import java.time.Instant;

/** H2-only PostgreSQL clock function used by focused Media render store tests. */
public final class MediaRenderH2Functions {
    private MediaRenderH2Functions() { }

    public static Timestamp clockTimestamp() {
        return Timestamp.from(Instant.now());
    }
}
