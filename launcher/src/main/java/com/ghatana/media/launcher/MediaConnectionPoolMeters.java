package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaConnectionPoolMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;

/** Exports observations from existing pools to this runtime's registry. */
final class MediaConnectionPoolMeters implements AutoCloseable {
    private final List<MediaConnectionPoolMetrics.Binding> bindings = new ArrayList<>();

    MediaConnectionPoolMeters(MeterRegistry registry) {
        this(registry, ServiceLoader.load(MediaConnectionPoolMetrics.class));
    }

    MediaConnectionPoolMeters(MeterRegistry registry, Iterable<MediaConnectionPoolMetrics> providers) {
        EnumSet<MediaConnectionPoolMetrics.Pool> seen = EnumSet.noneOf(MediaConnectionPoolMetrics.Pool.class);
        for (MediaConnectionPoolMetrics provider : providers) {
            if (!seen.add(provider.pool())) continue;
            String prefix = switch (provider.pool()) {
                case POSTGRESQL_RUNTIME -> "media.postgresql.pool";
            };
            Timer checkout = Timer.builder(prefix + ".checkout.duration")
                    .description("Hikari connection acquisition duration")
                    .publishPercentileHistogram().register(registry);
            Timer usage = Timer.builder(prefix + ".usage.duration")
                    .description("Hikari connection usage duration")
                    .publishPercentileHistogram().register(registry);
            Counter timeouts = Counter.builder(prefix + ".checkout.timeouts")
                    .description("Hikari connection acquisition timeouts").register(registry);
            var observer = new MediaConnectionPoolMetrics.Observer() {
                @Override public void checkoutNanos(long nanos) { checkout.record(nanos, TimeUnit.NANOSECONDS); }
                @Override public void usageMillis(long millis) { usage.record(millis, TimeUnit.MILLISECONDS); }
                @Override public void timeout() { timeouts.increment(); }
            };
            MediaConnectionPoolMetrics.Binding binding;
            try { binding = provider.bind(observer); }
            catch (RuntimeException unavailable) { binding = MediaConnectionPoolMetrics.Binding.NONE; }
            if (binding == MediaConnectionPoolMetrics.Binding.NONE) {
                registry.remove(checkout);
                registry.remove(usage);
                registry.remove(timeouts);
            } else {
                bindings.add(binding);
            }
        }
    }

    @Override public void close() {
        for (var binding : bindings) binding.close();
        bindings.clear();
    }
}
