package com.ghatana.media.runtime;

/**
 * A stream operation may have crossed the provider boundary, but no authoritative
 * outcome could be confirmed. Callers must reconcile before retrying.
 */
public final class MediaStreamOutcomeUnknownException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public MediaStreamOutcomeUnknownException(String message, Throwable cause) {
        super(message, cause);
    }
}
