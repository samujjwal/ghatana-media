package com.ghatana.audiovideo.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class CgroupV2ResourceProbeTest {
    @Test
    void finiteUnlimitedUnavailableAndMalformedValuesStayDistinct() {
        assertThat(CgroupV2ResourceProbe.parseCpuQuotaCores("400000 100000")).isEqualTo(4.0);
        assertThat(CgroupV2ResourceProbe.parseCpuQuotaCores("max 100000")).isNaN();
        assertThat(CgroupV2ResourceProbe.parseCpuQuotaCores(null)).isNaN();
        assertThat(CgroupV2ResourceProbe.parseCpuQuotaCores("0 100000")).isNaN();
        assertThat(CgroupV2ResourceProbe.parseCpuQuotaCores("bad 100000")).isNaN();

        assertThat(CgroupV2ResourceProbe.parseCpuUsageSeconds(
                "usage_usec 1250000\nuser_usec 800000\nsystem_usec 450000")).isEqualTo(1.25);
        assertThat(CgroupV2ResourceProbe.parseCpuUsageSeconds("usage_usec 10\nusage_usec 20")).isNaN();
        assertThat(CgroupV2ResourceProbe.parseCpuUsageSeconds("usage_usec invalid")).isNaN();
        assertThat(CgroupV2ResourceProbe.parseCpuUsageSeconds(null)).isNaN();

        assertThat(CgroupV2ResourceProbe.parseCounter("4096")).isEqualTo(4096.0);
        assertThat(CgroupV2ResourceProbe.parseCounter("0")).isZero();
        assertThat(CgroupV2ResourceProbe.parseCounter(null)).isNaN();
        assertThat(CgroupV2ResourceProbe.parseCounter("-1")).isNaN();
        assertThat(CgroupV2ResourceProbe.parseCounter("malformed")).isNaN();

        assertThat(CgroupV2ResourceProbe.parseLimit("8192")).isEqualTo(8192.0);
        assertThat(CgroupV2ResourceProbe.parseLimit("max")).isNaN();
        assertThat(CgroupV2ResourceProbe.parseLimit(null)).isNaN();
        assertThat(CgroupV2ResourceProbe.parseLimit("not-a-limit")).isNaN();
    }

    @Test
    void resolvesNestedCgroupFromTheMostSpecificMatchingMount() {
        String cgroupInfo = "12:memory:/legacy\n0::/tenant/workers/media";
        String mountInfo = "29 23 0:26 /tenant /sys/fs/cgroup rw - cgroup2 cgroup rw\n"
                + "30 23 0:27 /tenant/workers /sys/fs/cgroup-nested rw - cgroup2 cgroup rw";

        assertThat(CgroupV2ResourceProbe.currentCgroupV2Path(cgroupInfo))
                .isEqualTo("/tenant/workers/media");
        assertThat(CgroupV2ResourceProbe.resolveCgroupV2Directory(cgroupInfo, mountInfo))
                .isEqualTo(Path.of("/sys/fs/cgroup-nested/media"));
    }

    @Test
    void decodesEscapedMountPointAndRejectsCgroupPathTraversal() {
        assertThat(CgroupV2ResourceProbe.resolveCgroupV2Directory(
                "0::/tenant/workers/media",
                "29 23 0:26 /tenant /sys/fs/cgroup\\040pool rw - cgroup2 cgroup rw"))
                .isEqualTo(Path.of("/sys/fs/cgroup pool/workers/media"));
        assertThat(CgroupV2ResourceProbe.resolveCgroupV2Directory(
                "0::/tenant/../host", "29 23 0:26 /tenant /sys/fs/cgroup rw - cgroup2 cgroup rw"))
                .isNull();
        assertThat(CgroupV2ResourceProbe.resolveCgroupV2Directory(
                "0::/../host", "29 23 0:26 / /sys/fs/cgroup rw - cgroup2 cgroup rw"))
                .isNull();
        assertThat(CgroupV2ResourceProbe.resolveCgroupV2Directory("0::/tenant/workers", null)).isNull();
    }

    @Test
    void concurrentCollectionSharesOneImmutableSnapshot() throws Exception {
        int threads = 24;
        var ready = new CountDownLatch(threads);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(threads)) {
            List<java.util.concurrent.Future<CgroupV2ResourceProbe.Snapshot>> futures = new ArrayList<>();
            for (int index = 0; index < threads; index++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("collection start was not released");
                    }
                    return CgroupV2ResourceProbe.snapshot();
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var first = futures.getFirst().get(5, TimeUnit.SECONDS);
            for (var future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isSameAs(first);
            }
        }
    }
}
