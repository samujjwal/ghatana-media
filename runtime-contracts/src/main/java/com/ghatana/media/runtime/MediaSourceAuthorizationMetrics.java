package com.ghatana.media.runtime;

/** Optional observations from the source authority actually used by the runtime. */
public interface MediaSourceAuthorizationMetrics {
    enum Stage { SOURCE_READ, SOURCE_POLICY, PROJECT_POLICY, ISSUE, EVIDENCE_READ }

    @FunctionalInterface
    interface Observer {
        void elapsed(Stage stage, long nanos);
    }

    @FunctionalInterface
    interface Binding extends AutoCloseable {
        @Override void close();
    }

    /** Closing the binding detaches the observer without closing the authority. */
    Binding bind(Observer observer);
}
