package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaConnectionPoolMetrics;

/** Service-loaded binding to the existing shared PostgreSQL runtime pool. */
public final class PostgresqlMediaConnectionPoolMetrics implements MediaConnectionPoolMetrics {
    @Override public Pool pool() { return Pool.POSTGRESQL_RUNTIME; }

    @Override public Binding bind(Observer observer) {
        return MediaAwsPostgresqlRuntimeState.bindExistingPoolMetrics(observer);
    }
}
