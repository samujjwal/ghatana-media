package com.ghatana.media.provider.aws;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Shares only bucket availability for a single runtime state. Callers arriving during
 * a HEAD wait for the next HEAD, so no result predates a caller's readiness check.
 */
final class BucketReadinessProbe {
    private final Runnable headBucket;
    private final Object dispatch = new Object();
    private FutureTask<Void> pending;

    BucketReadinessProbe(Runnable headBucket) {
        this.headBucket = headBucket;
    }

    void verify() {
        FutureTask<Void> check;
        boolean leader;
        synchronized (this) {
            leader = pending == null;
            if (leader) pending = new FutureTask<>(headBucket, null);
            check = pending;
        }
        if (leader) {
            synchronized (dispatch) {
                // Close registration before the network call, even when that call fails.
                synchronized (this) {
                    pending = null;
                }
                check.run();
            }
        }
        try {
            check.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Media S3 readiness", interrupted);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("Media S3 bucket is not ready", failure.getCause());
        }
    }
}
