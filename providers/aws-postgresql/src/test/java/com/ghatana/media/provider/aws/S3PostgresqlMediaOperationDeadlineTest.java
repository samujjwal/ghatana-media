package com.ghatana.media.provider.aws;

import com.ghatana.media.runtime.MediaOperationDeadline;
import org.junit.jupiter.api.Test;
import com.zaxxer.hikari.HikariDataSource;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.sql.Connection;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S3PostgresqlMediaOperationDeadlineTest {
    @Test
    void s3RequestGetsRemainingCallTimeoutAndExpiredBudgetRefusesBeforeDispatch() {
        long started = System.nanoTime();
        MediaOperationDeadline twoSecondBudget = () -> Duration.ofSeconds(2).toNanos()
                - (System.nanoTime() - started);
        GetObjectRequest request = GetObjectRequest.builder().bucket("test-bucket").key("test-key").build();

        GetObjectRequest bounded = S3PostgresqlMediaArtifactStore.withDeadlineForScanner(request, twoSecondBudget);

        Duration timeout = bounded.overrideConfiguration().orElseThrow().apiCallTimeout().orElseThrow();
        assertThat(timeout).isGreaterThan(Duration.ZERO).isLessThanOrEqualTo(Duration.ofSeconds(2));
        assertThatThrownBy(() -> S3PostgresqlMediaArtifactStore.withDeadlineForScanner(request, () -> 0L))
                .isInstanceOf(MediaOperationDeadline.DeadlineExceededException.class);
    }

    @Test
    void postgresCheckoutRefusesBeforePoolAccessWhenConfiguredCheckoutBoundExceedsBudget() throws Exception {
        HikariDataSource pool = mock(HikariDataSource.class);
        when(pool.getConnectionTimeout()).thenReturn(10_000L);
        MediaOperationDeadline nineSecondBudget = () -> Duration.ofSeconds(9).toNanos();

        assertThatThrownBy(() -> MediaAwsPostgresqlRuntimeState.checkoutConnection(pool, nineSecondBudget))
                .isInstanceOf(MediaOperationDeadline.DeadlineExceededException.class);
        verify(pool, never()).getConnection();

        Connection connection = mock(Connection.class);
        when(pool.getConnection()).thenReturn(connection);
        assertThat(MediaAwsPostgresqlRuntimeState.checkoutConnection(pool, () -> Duration.ofSeconds(11).toNanos()))
                .isSameAs(connection);
        verify(pool).getConnection();
    }
}
