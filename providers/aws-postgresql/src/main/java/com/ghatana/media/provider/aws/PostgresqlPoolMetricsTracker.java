package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaConnectionPoolMetrics;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import com.zaxxer.hikari.metrics.MetricsTrackerFactory;
import com.zaxxer.hikari.metrics.PoolStats;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/** Hikari callbacks for one pool. Observation failures never affect JDBC operations. */
final class PostgresqlPoolMetricsTracker implements MetricsTrackerFactory, IMetricsTracker {
    private final CopyOnWriteArrayList<MediaConnectionPoolMetrics.Observer> observers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    MediaConnectionPoolMetrics.Binding bind(MediaConnectionPoolMetrics.Observer observer) {
        Objects.requireNonNull(observer, "observer");
        if (closed.get()) return MediaConnectionPoolMetrics.Binding.NONE;
        observers.add(observer);
        if (closed.get()) observers.remove(observer);
        return () -> observers.remove(observer);
    }

    @Override public IMetricsTracker create(String poolName, PoolStats stats) { return this; }

    @Override public void recordConnectionAcquiredNanos(long nanos) {
        for (var observer : observers) {
            try { observer.checkoutNanos(nanos); } catch (RuntimeException ignored) { }
        }
    }

    @Override public void recordConnectionUsageMillis(long millis) {
        for (var observer : observers) {
            try { observer.usageMillis(millis); } catch (RuntimeException ignored) { }
        }
    }

    @Override public void recordConnectionTimeout() {
        for (var observer : observers) {
            try { observer.timeout(); } catch (RuntimeException ignored) { }
        }
    }

    @Override public void close() {
        closed.set(true);
        observers.clear();
    }
}
