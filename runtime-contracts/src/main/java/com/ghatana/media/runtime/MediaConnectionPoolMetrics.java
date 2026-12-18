package com.ghatana.media.runtime;

/** Observation-only binding to an already active provider connection pool. */
public interface MediaConnectionPoolMetrics {
    enum Pool { POSTGRESQL_RUNTIME }

    /** The provider reports its actual checkout and connection use durations. */
    interface Observer {
        void checkoutNanos(long nanos);
        void usageMillis(long millis);
        void timeout();
    }

    @FunctionalInterface
    interface Binding extends AutoCloseable {
        Binding NONE = () -> { };
        @Override void close();
    }

    Pool pool();

    /** Never creates a provider or pool. Returns NONE when no active pool exists. */
    Binding bind(Observer observer);
}
