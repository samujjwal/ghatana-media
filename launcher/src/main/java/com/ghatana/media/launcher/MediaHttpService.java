package com.ghatana.media.launcher;

import com.ghatana.launcher.LauncherLifecycle;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Media HTTP listener with dispatch timing and the shared launcher lifecycle. */
final class MediaHttpService {
    private static final Logger LOG = LoggerFactory.getLogger(MediaHttpService.class);
    private static final ThreadLocal<Long> DISPATCH_DELAY = new ThreadLocal<>();

    private MediaHttpService() { }

    static Long dispatchDelayNanos() {
        return DISPATCH_DELAY.get();
    }

    static Executor timedDispatch(Executor delegate, LongSupplier clock) {
        return task -> {
            long submitted = clock.getAsLong();
            delegate.execute(() -> {
                DISPATCH_DELAY.set(Math.max(0, clock.getAsLong() - submitted));
                try {
                    task.run();
                } finally {
                    DISPATCH_DELAY.remove();
                }
            });
        };
    }

    static void start(String name, InetSocketAddress address, HttpHandler handler,
                      Consumer<InetSocketAddress> onBound) {
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        HttpServer server = null;
        try {
            server = HttpServer.create(address, 0);
            server.createContext("/", handler);
            server.setExecutor(timedDispatch(executor, System::nanoTime));
            HttpServer started = server;
            LauncherLifecycle lifecycle = LauncherLifecycle.builder(name)
                    .addHook("http-server", started::start, () -> started.stop(5))
                    .addHook("executor", () -> { }, executor::shutdown)
                    .build();
            lifecycle.start();
            onBound.accept(started.getAddress());
            LOG.info("{} runtime service started on {}", name, started.getAddress());
            lifecycle.awaitShutdown();
        } catch (IOException failure) {
            executor.shutdownNow();
            throw new IllegalStateException("Unable to start " + name + " HTTP server", failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
            throw new IllegalStateException(name + " HTTP service interrupted", failure);
        } catch (RuntimeException failure) {
            if (server != null) server.stop(5);
            executor.shutdownNow();
            throw failure;
        }
    }
}
