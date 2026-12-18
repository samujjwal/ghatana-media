package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaConnectionPoolMetrics;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import java.sql.SQLTransientConnectionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresqlPoolMetricsTrackerTest {
    private static final class Observations implements MediaConnectionPoolMetrics.Observer {
        final AtomicLong checkout = new AtomicLong(-1);
        final AtomicLong usage = new AtomicLong(-1);
        final AtomicInteger timeouts = new AtomicInteger();
        @Override public void checkoutNanos(long nanos) { checkout.set(nanos); }
        @Override public void usageMillis(long millis) { usage.set(millis); }
        @Override public void timeout() { timeouts.incrementAndGet(); }
    }

    @Test void actualHikariCheckoutUsageAndTimeoutAreObserved() throws Exception {
        var tracker = new PostgresqlPoolMetricsTracker();
        var observations = new Observations();
        var binding = tracker.bind(observations);
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:pool_metrics_test");
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(250);
        config.setMetricsTrackerFactory(tracker);
        try (var pool = new HikariDataSource(config)) {
            try (var connection = pool.getConnection()) {
                assertThat(observations.checkout.get()).isGreaterThanOrEqualTo(0);
                assertThatThrownBy(pool::getConnection).isInstanceOf(SQLTransientConnectionException.class);
                assertThat(observations.timeouts.get()).isEqualTo(1);
            }
            assertThat(observations.usage.get()).isGreaterThanOrEqualTo(0);
            binding.close();
            observations.checkout.set(-1);
            try (var ignored = pool.getConnection()) { assertThat(observations.checkout.get()).isEqualTo(-1); }
        }
        assertThat(tracker.bind(observations)).isSameAs(MediaConnectionPoolMetrics.Binding.NONE);
    }

    @Test void observerFailureAndRemovalDoNotAffectOtherObservers() {
        var tracker = new PostgresqlPoolMetricsTracker();
        tracker.bind(new MediaConnectionPoolMetrics.Observer() {
            @Override public void checkoutNanos(long nanos) { throw new IllegalStateException(); }
            @Override public void usageMillis(long millis) { throw new IllegalStateException(); }
            @Override public void timeout() { throw new IllegalStateException(); }
        });
        var observations = new Observations();
        var binding = tracker.bind(observations);
        tracker.recordConnectionAcquiredNanos(12);
        tracker.recordConnectionUsageMillis(34);
        tracker.recordConnectionTimeout();
        assertThat(observations.checkout.get()).isEqualTo(12);
        assertThat(observations.usage.get()).isEqualTo(34);
        assertThat(observations.timeouts.get()).isEqualTo(1);
        binding.close();
        tracker.recordConnectionTimeout();
        assertThat(observations.timeouts.get()).isEqualTo(1);
        tracker.close();
    }
}
