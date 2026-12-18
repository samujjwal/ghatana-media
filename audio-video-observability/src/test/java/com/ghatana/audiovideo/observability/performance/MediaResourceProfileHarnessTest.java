package com.ghatana.audiovideo.observability.performance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.tuple;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MediaResourceProfileHarnessTest {
    @Test
    void pxd296ProfilesEncodeExactLimitsAndStayWithinReservationCeiling() {
        assertThat(MediaResourceProfileHarness.CONTROL_PLANE_PROFILES)
                .extracting(MediaResourceProfileHarness.ControlPlaneProfile::concurrency,
                        MediaResourceProfileHarness.ControlPlaneProfile::cpuLimitCores,
                        MediaResourceProfileHarness.ControlPlaneProfile::memoryLimitMib,
                        MediaResourceProfileHarness.ControlPlaneProfile::taskLimit,
                        MediaResourceProfileHarness.ControlPlaneProfile::fileDescriptorLimit)
                .containsExactly(
                        tuple(1, 2, 4_096L, 128, 4_096),
                        tuple(16, 4, 8_192L, 128, 4_096),
                        tuple(64, 10, 16_384L, 256, 4_096));

        for (MediaResourceProfileHarness.ControlPlaneProfile profile
                : MediaResourceProfileHarness.CONTROL_PLANE_PROFILES) {
            assertThat(profile.cpuReservationUtilization())
                    .isLessThanOrEqualTo(MediaResourceProfileHarness.MAX_RESERVATION_UTILIZATION);
            assertThat(profile.memoryReservationUtilization())
                    .isLessThanOrEqualTo(MediaResourceProfileHarness.MAX_RESERVATION_UTILIZATION);
            assertThat(profile.taskReservationUtilization())
                    .isLessThanOrEqualTo(MediaResourceProfileHarness.MAX_RESERVATION_UTILIZATION);
            assertThat(profile.fileDescriptorReservationUtilization())
                    .isLessThanOrEqualTo(MediaResourceProfileHarness.MAX_RESERVATION_UTILIZATION);
        }

        assertThatIllegalArgumentException().isThrownBy(() ->
                new MediaResourceProfileHarness.ControlPlaneProfile(64, 1, 16_384, 256, 4_096));
    }

    @Test
    void pxd296ScheduleRetainsWarmupRepeatAndFixedRateDenominator() {
        var schedule = MediaResourceProfileHarness.QUALIFICATION_SCHEDULE;

        assertThat(schedule.statusMetadataRequestsPerSecond()).isEqualTo(50);
        assertThat(schedule.boundedAdmissionsPerSecond()).isEqualTo(50);
        assertThat(schedule.warmupOperationsPerSurface()).isEqualTo(30);
        assertThat(schedule.minimumMeasuredOperationsPerSurface()).isEqualTo(1_000);
        assertThat(schedule.fixedRateWindow()).isEqualTo(Duration.ofMinutes(5));
        assertThat(schedule.repetitions()).isEqualTo(3);
        assertThat(schedule.measuredOperationsPerSurface(50)).isEqualTo(15_000);
        assertThat(schedule.measuredOperationsPerSurface(1)).isEqualTo(1_000);
    }

    @Test
    void pxd296P95TargetsAreCheckedAtTheirExactOwnerLimits() {
        assertThat(MediaResourceProfileHarness.meetsP95Target("status-metadata", 300.0)).isTrue();
        assertThat(MediaResourceProfileHarness.meetsP95Target("status-metadata", 300.1)).isFalse();
        assertThat(MediaResourceProfileHarness.meetsP95Target("bounded-admission", 500.0)).isTrue();
        assertThat(MediaResourceProfileHarness.meetsP95Target("bounded-admission", 500.1)).isFalse();
        assertThat(MediaResourceProfileHarness.meetsP95Target("bounded-admission", Double.NaN)).isFalse();
    }

    @Test
    void profilesBoundedLocalFixtureAtRegisteredConcurrencyLevels() throws IOException, InterruptedException {
        List<MediaResourceProfileHarness.Report> reports = new ArrayList<>();
        for (int concurrency : MediaResourceProfileHarness.REQUIRED_CONCURRENCY_LEVELS) {
            reports.add(MediaResourceProfileHarness.measure(concurrency, 96, Duration.ofSeconds(5), index ->
                    TimeUnit.MILLISECONDS.sleep(1)));
        }

        for (int i = 0; i < reports.size(); i++) {
            MediaResourceProfileHarness.Report report = reports.get(i);
            assertThat(report.concurrency())
                    .isEqualTo(MediaResourceProfileHarness.REQUIRED_CONCURRENCY_LEVELS[i]);
            assertThat(report.outcome()).isEqualTo(MediaResourceProfileHarness.Outcome.COMPLETED);
            assertThat(report.workerPoolTerminated()).isTrue();
            assertThat(report.requestedOperations()).isEqualTo(96);
            assertThat(report.completedOperations()).isEqualTo(96);
            assertThat(report.failedOperations()).isZero();
            assertThat(report.incompleteOperations()).isZero();
            assertThat(report.throughputOperationsPerSecond()).isPositive();
            assertThat(report.p50Millis()).isGreaterThanOrEqualTo(0.0);
            assertThat(report.p95Millis()).isGreaterThanOrEqualTo(report.p50Millis());
            assertThat(report.p99Millis()).isGreaterThanOrEqualTo(report.p95Millis());
            assertThat(report.resources().get(MediaResourceProfileHarness.Resource.HEAP_PEAK_BYTES).state())
                    .isEqualTo(MediaResourceProfileHarness.State.MEASURED);
            String operatingSystem = report.environment().operatingSystem().toLowerCase(java.util.Locale.ROOT);
            MediaResourceProfileHarness.Reading processRss = report.resources()
                    .get(MediaResourceProfileHarness.Resource.PROCESS_RSS_BYTES);
            if (operatingSystem.contains("linux") || operatingSystem.contains("mac")
                    || operatingSystem.contains("darwin")) {
                assertThat(processRss.state()).isEqualTo(MediaResourceProfileHarness.State.MEASURED);
                assertThat(processRss.value()).isPositive();
            } else {
                assertThat(processRss.state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
                assertThat(processRss.reason()).isNotBlank();
            }
            assertThat(report.resources().get(MediaResourceProfileHarness.Resource.THREAD_PEAK).state())
                    .isEqualTo(MediaResourceProfileHarness.State.MEASURED);
            for (MediaResourceProfileHarness.Resource resource : EnumSet.of(
                    MediaResourceProfileHarness.Resource.PROCESS_OPEN_FILE_DESCRIPTORS_PEAK,
                    MediaResourceProfileHarness.Resource.PROCESS_FILE_DESCRIPTOR_LIMIT)) {
                MediaResourceProfileHarness.Reading reading = report.resources().get(resource);
                if (reading.state() == MediaResourceProfileHarness.State.NOT_MEASURED) {
                    assertThat(reading.reason()).as("unavailable process descriptor value has a reason").isNotBlank();
                    assertThat(report.toTsv()).contains("NOT_MEASURED:" + reading.reason());
                } else {
                    assertThat(reading.value()).as("observed process descriptor value is nonnegative")
                            .isGreaterThanOrEqualTo(0.0);
                }
            }
            for (MediaResourceProfileHarness.Resource resource : EnumSet.of(
                    MediaResourceProfileHarness.Resource.GPU_MEMORY_BYTES,
                    MediaResourceProfileHarness.Resource.NATIVE_MEMORY_BYTES,
                    MediaResourceProfileHarness.Resource.CONNECTION_POOL_SIZE,
                    MediaResourceProfileHarness.Resource.NETWORK_BYTES,
                    MediaResourceProfileHarness.Resource.FFMPEG_CHILD_PROCESSES,
                    MediaResourceProfileHarness.Resource.MODEL_REAL_TIME_FACTOR,
                    MediaResourceProfileHarness.Resource.VIDEO_FRAMES_PER_SECOND)) {
                assertThat(report.resources().get(resource).state())
                        .as("unwired external resource %s stays explicitly unmeasured", resource)
                        .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
            }
            for (MediaResourceProfileHarness.Resource resource : EnumSet.of(
                    MediaResourceProfileHarness.Resource.CONTAINER_MEMORY_LIMIT_BYTES,
                    MediaResourceProfileHarness.Resource.CONTAINER_CPU_LIMIT_CORES,
                    MediaResourceProfileHarness.Resource.CONTAINER_TASK_LIMIT,
                    MediaResourceProfileHarness.Resource.CONTAINER_MEMORY_CURRENT_SAMPLED_PEAK_BYTES,
                    MediaResourceProfileHarness.Resource.CONTAINER_MEMORY_UTILIZATION_RATIO,
                    MediaResourceProfileHarness.Resource.CONTAINER_CPU_USAGE_NANOS,
                    MediaResourceProfileHarness.Resource.CONTAINER_CPU_UTILIZATION_RATIO,
                    MediaResourceProfileHarness.Resource.CONTAINER_TASK_COUNT_SAMPLED_PEAK,
                    MediaResourceProfileHarness.Resource.CONTAINER_TASK_UTILIZATION_RATIO)) {
                MediaResourceProfileHarness.Reading reading = report.resources().get(resource);
                if (reading.state() == MediaResourceProfileHarness.State.NOT_MEASURED) {
                    assertThat(reading.reason()).as("unavailable cgroup value has a reason").isNotBlank();
                    assertThat(report.toTsv()).contains("NOT_MEASURED:" + reading.reason());
                } else {
                    assertThat(reading.value()).as("observed cgroup limit is nonnegative").isGreaterThanOrEqualTo(0.0);
                }
            }
            assertThat(report.environment().modelProfile()).isEqualTo("NOT_CONFIGURED");
            assertThat(report.environment().corpusProfile()).isEqualTo("NOT_CONFIGURED");
            assertThat(report.toTsv()).startsWith("local-test-workload-no-provider\t");
            assertThat(report.toTsv()).contains("NOT_ADMITTED", "NOT_MEASURED");
        }

        assertThat(MediaResourceProfileHarness.Report.tsvHeader())
                .contains("heap_sampled_peak_bytes", "process_rss_sampled_peak_bytes",
                        "process_open_file_descriptors_sampled_peak", "process_file_descriptor_limit",
                        "thread_sampled_peak", "container_memory_current_sampled_peak_bytes",
                        "container_cpu_usage_nanos", "container_task_count_sampled_peak")
                .doesNotContain("heap_peak_bytes", "process_rss_bytes", "thread_peak");

        String artifactPath = System.getenv("MEDIA_RESOURCE_PROFILE_OUTPUT");
        if (artifactPath != null && !artifactPath.isBlank()) {
            Path output = Path.of(artifactPath).toAbsolutePath();
            Path parent = output.getParent();
            if (parent != null) Files.createDirectories(parent);
            String contents = MediaResourceProfileHarness.Report.tsvHeader() + "\n"
                    + reports.stream().map(MediaResourceProfileHarness.Report::toTsv)
                            .collect(java.util.stream.Collectors.joining("\n"))
                    + "\n";
            Files.writeString(output, contents);
        }
    }

    @Test
    void resourceColumnsIdentifyPeriodicMaximaAsSampledPeaks() {
        String[] columns = MediaResourceProfileHarness.Report.tsvHeader().split("\\t", -1);

        assertThat(columns[16]).isEqualTo("heap_sampled_peak_bytes");
        assertThat(columns[17]).isEqualTo("process_rss_sampled_peak_bytes");
        assertThat(columns[18]).isEqualTo("process_open_file_descriptors_sampled_peak");
        assertThat(columns[19]).isEqualTo("process_file_descriptor_limit");
        assertThat(columns[20]).isEqualTo("thread_sampled_peak");
    }

    @Test
    void descriptorReadingsPreserveUnavailableAndInvalidValues() {
        MediaResourceProfileHarness.Reading openDescriptorPeak =
                MediaResourceProfileHarness.summarizeOpenFileDescriptorPeak(4, 11, 7);
        assertThat(openDescriptorPeak.state()).isEqualTo(MediaResourceProfileHarness.State.MEASURED);
        assertThat(openDescriptorPeak.value()).isEqualTo(11.0);
        assertThat(openDescriptorPeak.unit()).isEqualTo("descriptors");

        MediaResourceProfileHarness.Reading unknownOpenDescriptorSample =
                MediaResourceProfileHarness.summarizeOpenFileDescriptorPeak(4, -1, 7);
        assertThat(unknownOpenDescriptorSample.state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(unknownOpenDescriptorSample.reason()).isNotBlank();
        assertThat(unknownOpenDescriptorSample.value()).isNaN();

        MediaResourceProfileHarness.Reading noOpenDescriptorSamples =
                MediaResourceProfileHarness.summarizeOpenFileDescriptorPeak();
        assertThat(noOpenDescriptorSamples.state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(noOpenDescriptorSamples.reason()).isNotBlank();

        MediaResourceProfileHarness.Reading descriptorLimit =
                MediaResourceProfileHarness.summarizeProcessFileDescriptorLimit(4_096);
        assertThat(descriptorLimit.state()).isEqualTo(MediaResourceProfileHarness.State.MEASURED);
        assertThat(descriptorLimit.value()).isEqualTo(4_096.0);
        assertThat(MediaResourceProfileHarness.summarizeProcessFileDescriptorLimit(0).state())
                .isEqualTo(MediaResourceProfileHarness.State.MEASURED);

        MediaResourceProfileHarness.Reading invalidDescriptorLimit =
                MediaResourceProfileHarness.summarizeProcessFileDescriptorLimit(-1);
        assertThat(invalidDescriptorLimit.state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(invalidDescriptorLimit.reason()).isNotBlank();
        assertThat(invalidDescriptorLimit.value()).isNaN();
    }

    @Test
    void rejectsUnboundedOrNonPlanConcurrencyBeforeRunningOperations() {
        assertThatIllegalArgumentException().isThrownBy(() -> MediaResourceProfileHarness.measure(
                8, 1, Duration.ofSeconds(1), index -> { throw new AssertionError("must not run"); }));
        assertThatIllegalArgumentException().isThrownBy(() -> MediaResourceProfileHarness.measure(
                64, MediaResourceProfileHarness.MAX_OPERATIONS + 1, Duration.ofSeconds(1),
                index -> { throw new AssertionError("must not run"); }));
        assertThatIllegalArgumentException().isThrownBy(() -> MediaResourceProfileHarness.measure(
                64, 1, Duration.ofSeconds(31), index -> { throw new AssertionError("must not run"); }));
    }

    @Test
    void failedFixtureOperationCannotBeReportedAsACompletedLoadProfile() throws Exception {
        MediaResourceProfileHarness.Report report = MediaResourceProfileHarness.measure(
                1, 3, Duration.ofSeconds(2), index -> {
                    if (index == 1) throw new IOException("fixture failure");
                });

        assertThat(report.outcome()).isEqualTo(MediaResourceProfileHarness.Outcome.FAILED);
        assertThat(report.completedOperations()).isEqualTo(3);
        assertThat(report.failedOperations()).isEqualTo(1);
        assertThat(report.incompleteOperations()).isZero();
        assertThat(report.toTsv()).contains("\t1\t0\tFAILED\t");
        assertThat(report.toTsv()).startsWith("local-test-workload-no-provider\tNOT_ADMITTED\t");
    }

    @Test
    void fatalFixtureOperationIsCountedAsOneTerminalFailure() throws Exception {
        MediaResourceProfileHarness.Report report = MediaResourceProfileHarness.measure(
                1, 1, Duration.ofSeconds(2), index -> {
                    throw new AssertionError("fixture fatal error");
                });

        assertThat(report.outcome()).isEqualTo(MediaResourceProfileHarness.Outcome.FAILED);
        assertThat(report.completedOperations()).isEqualTo(1);
        assertThat(report.failedOperations()).isEqualTo(1);
        assertThat(report.incompleteOperations()).isZero();
    }

    @Test
    void concurrentMixedOutcomesAccountForEveryRequestedOperationExactlyOnce() throws Exception {
        MediaResourceProfileHarness.Report report = MediaResourceProfileHarness.measure(
                16, 32, Duration.ofSeconds(2), index -> {
                    if (index % 4 == 0) throw new IOException("fixture failure");
                });

        assertThat(report.outcome()).isEqualTo(MediaResourceProfileHarness.Outcome.FAILED);
        assertThat(report.completedOperations()).isEqualTo(32);
        assertThat(report.failedOperations()).isEqualTo(8);
        assertThat(report.incompleteOperations()).isZero();
    }

    @Test
    void reportRejectsImpossibleOperationAccounting() {
        var environment = new MediaResourceProfileHarness.Environment(
                "JDK", "Vendor", "runtime", "OS", "version", "arch", 1,
                "NOT_CONFIGURED", "NOT_CONFIGURED");

        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                16, 4, 3, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1.0, 0.0, 0.0, 0.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                16, 4, 2, 3, 2, MediaResourceProfileHarness.Outcome.FAILED, true,
                1, 1, 1.0, 0.0, 0.0, 0.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                16, 4, 4, 1, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1.0, 0.0, 0.0, 0.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                16, 4, 4, 0, 0, MediaResourceProfileHarness.Outcome.FAILED, true,
                1, 1, 1.0, 0.0, 0.0, 0.0, environment, java.util.Map.of()));
    }

    @Test
    void reportRejectsOutOfBoundsAndImpossibleMeasurementValues() {
        var environment = new MediaResourceProfileHarness.Environment(
                "JDK", "Vendor", "runtime", "OS", "version", "arch", 1,
                "NOT_CONFIGURED", "NOT_CONFIGURED");

        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                8, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1.0, 1.0, 1.0, 1.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                1, MediaResourceProfileHarness.MAX_OPERATIONS + 1, MediaResourceProfileHarness.MAX_OPERATIONS + 1,
                0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1.0, 1.0, 1.0, 1.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                0, 1, 1.0, 1.0, 1.0, 1.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, -1, 1.0, 1.0, 1.0, 1.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, Double.NaN, 1.0, 1.0, 1.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1.0, Double.NaN, 1.0, 1.0, environment, java.util.Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1.0, 2.0, 1.0, 3.0, environment, java.util.Map.of()));

        var noLatencySamples = new MediaResourceProfileHarness.Report(
                1, 1, 0, 0, 1, MediaResourceProfileHarness.Outcome.ABORTED, true,
                1, 1, 0.0, Double.NaN, Double.NaN, Double.NaN, environment, java.util.Map.of());
        assertThat(noLatencySamples.p50Millis()).isNaN();
    }

    @Test
    void reportRejectsThroughputThatExceedsSuccessfulOperationsPerElapsedTime() {
        var environment = new MediaResourceProfileHarness.Environment(
                "JDK", "Vendor", "runtime", "OS", "version", "arch", 1,
                "NOT_CONFIGURED", "NOT_CONFIGURED");

        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1_000_000_001.0, 0.0, 0.0, 0.0, environment, java.util.Map.of()));

        var exactUpperBound = new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1, 1, 1_000_000_000.0, 0.0, 0.0, 0.0, environment, java.util.Map.of());
        assertThat(exactUpperBound.throughputOperationsPerSecond()).isEqualTo(1_000_000_000.0);
    }

    @Test
    void environmentRequiresExplicitHostAndProfileInputs() {
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Environment(
                "JDK", "Vendor", "runtime", "OS", "version", "arch", 1, " ", "corpus"));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Environment(
                "JDK", "Vendor", "runtime", "OS", "version", "arch", 1, "model", null));
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Environment(
                "JDK", "Vendor", "runtime", "OS", "version", "arch", 0, "model", "corpus"));

        var notConfigured = new MediaResourceProfileHarness.Environment(
                "JDK", "Vendor", "runtime", "OS", "version", "arch", 1,
                "NOT_CONFIGURED", "NOT_CONFIGURED");
        assertThat(notConfigured.modelProfile()).isEqualTo("NOT_CONFIGURED");
        assertThat(notConfigured.corpusProfile()).isEqualTo("NOT_CONFIGURED");
    }

    @Test
    void reportsRuntimeIdentityAndKeepsUnconfiguredProviderProfileExplicit() throws Exception {
        MediaResourceProfileHarness.Report report = MediaResourceProfileHarness.measure(
                1, 1, Duration.ofSeconds(1), index -> { });

        assertThat(report.environment().javaVersion()).isEqualTo(Runtime.version().toString());
        assertThat(report.environment().javaVendor()).isEqualTo(System.getProperty("java.vendor", "unknown"));
        assertThat(report.environment().runtimeName()).isEqualTo(
                java.lang.management.ManagementFactory.getRuntimeMXBean().getVmName());
        assertThat(report.environment().operatingSystem()).isEqualTo(System.getProperty("os.name", "unknown"));
        assertThat(report.environment().operatingSystemVersion()).isEqualTo(System.getProperty("os.version", "unknown"));
        assertThat(report.environment().architecture()).isEqualTo(System.getProperty("os.arch", "unknown"));
        assertThat(report.environment().availableProcessors()).isEqualTo(Runtime.getRuntime().availableProcessors());
        assertThat(report.environment().modelProfile()).isEqualTo("NOT_CONFIGURED");
        assertThat(report.environment().corpusProfile()).isEqualTo("NOT_CONFIGURED");
        assertThat(report.resources().get(MediaResourceProfileHarness.Resource.PROCESS_CPU_TIME_NANOS).unit())
                .isEqualTo("ns");
        assertThat(report.resources().get(MediaResourceProfileHarness.Resource.HEAP_PEAK_BYTES).unit())
                .isEqualTo("bytes");
        assertThat(report.resources().get(MediaResourceProfileHarness.Resource.THREAD_PEAK).unit())
                .isEqualTo("threads");
        assertThat(report.resources().get(MediaResourceProfileHarness.Resource.MODEL_REAL_TIME_FACTOR).unit())
                .isEqualTo("ratio");
        assertThat(report.resources().get(MediaResourceProfileHarness.Resource.VIDEO_FRAMES_PER_SECOND).unit())
                .isEqualTo("frames/s");
        assertThat(report.toTsv()).contains("NOT_ADMITTED", "NOT_MEASURED", "NOT_CONFIGURED");
    }

    @Test
    void tsvRuntimeIdentityCannotInjectColumnsOrRows() {
        var environment = new MediaResourceProfileHarness.Environment(
                "JDK 27", "Vendor\tforged", "runtime\nforged", "macOS\tforged\nrow",
                "version\rforged", "arm64\rforged", 10,
                "NOT_CONFIGURED\tinjected", "NOT_CONFIGURED\nsecond-row");
        var report = new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1_000_000, 1_000_000, 1.0, 1.0, 1.0, 1.0, environment, java.util.Map.of());

        String[] fields = report.toTsv().split("\\t", -1);

        assertThat(fields).hasSize(MediaResourceProfileHarness.Report.tsvHeader().split("\\t", -1).length);
        assertThat(fields[32]).isEqualTo("Vendor forged");
        assertThat(fields[33]).isEqualTo("runtime forged");
        assertThat(fields[34]).isEqualTo("macOS forged row");
        assertThat(fields[35]).isEqualTo("version forged");
        assertThat(fields[36]).isEqualTo("arm64 forged");
        assertThat(fields[38]).isEqualTo("NOT_CONFIGURED injected");
        assertThat(fields[39]).isEqualTo("NOT_CONFIGURED second-row");
        assertThat(report.toTsv()).doesNotContain("\n", "\r");
    }

    @Test
    void parsesLinuxCgroupV2ResourceCapsAndLeavesUnlimitedValuesUnmeasured() {
        assertThat(MediaResourceProfileHarness.parseMemoryLimit("8589934592").value())
                .isEqualTo(8_589_934_592.0);
        assertThat(MediaResourceProfileHarness.parseMemoryLimit("max").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);

        assertThat(MediaResourceProfileHarness.parseCpuLimit("400000 100000").value()).isEqualTo(4.0);
        assertThat(MediaResourceProfileHarness.parseCpuLimit("max 100000").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseCpuLimit("0 100000").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseCpuLimit("0 100000").reason()).isNotBlank();

        assertThat(MediaResourceProfileHarness.parseTaskLimit("256").value()).isEqualTo(256.0);
        assertThat(MediaResourceProfileHarness.parseTaskLimit("max").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseTaskLimit("not-a-limit").reason()).isNotBlank();
    }

    @Test
    void resolvesTheCurrentProcessCgroupV2MountIncludingEscapedMountPaths() {
        var resolved = MediaResourceProfileHarness.resolveCgroupV2Directory(
                "12:memory:/legacy\n0::/tenant/workers/media",
                "29 23 0:26 /tenant /sys/fs/cgroup\\040pool rw,nosuid - cgroup2 cgroup rw,nsdelegate");

        assertThat(resolved).contains(Path.of("/sys/fs/cgroup pool/workers/media"));
        assertThat(MediaResourceProfileHarness.resolveCgroupV2Directory(
                "0::/tenant/../host", "29 23 0:26 /tenant /sys/fs/cgroup rw - cgroup2 cgroup rw"))
                .isEmpty();
        assertThat(MediaResourceProfileHarness.resolveCgroupV2Directory(
                "0::/tenant/workers/media", "not a mount record")).isEmpty();
    }

    @Test
    void parsesCurrentCgroupV2UsageAndExactFiniteLimits() {
        var snapshot = MediaResourceProfileHarness.parseCgroupSnapshot(
                "4096", "8192", "usage_usec 1250\nuser_usec 800\nsystem_usec 450",
                "200000 100000", "5", "10");

        assertThat(snapshot.memoryCurrentBytes().value()).isEqualTo(4096.0);
        assertThat(snapshot.memoryLimitBytes().value()).isEqualTo(8192.0);
        assertThat(snapshot.cpuUsageNanos().value()).isEqualTo(1_250_000.0);
        assertThat(snapshot.cpuLimitCores().value()).isEqualTo(2.0);
        assertThat(snapshot.taskCurrentCount().value()).isEqualTo(5.0);
        assertThat(snapshot.taskLimit().value()).isEqualTo(10.0);
        assertThat(snapshot.taskCurrentCount().unit()).isEqualTo("tasks");
    }

    @Test
    void malformedAndUnavailableCgroupValuesRemainNotMeasured() {
        assertThat(MediaResourceProfileHarness.parseMemoryCurrent("not-bytes").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseMemoryCurrent(null).state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseTaskCurrent("-1").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseTaskCurrent(null).state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseCgroupCpuUsage("usage_usec many").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseCgroupCpuUsage("user_usec 5").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parseCgroupCpuUsage(null).state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);

        var unavailable = MediaResourceProfileHarness.parseCgroupSnapshot(
                null, null, null, null, null, null);
        assertThat(unavailable.memoryCurrentBytes().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(unavailable.memoryLimitBytes().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(unavailable.cpuUsageNanos().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(unavailable.cpuLimitCores().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(unavailable.taskCurrentCount().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(unavailable.taskLimit().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
    }

    @Test
    void unlimitedCgroupLimitsDoNotProduceUtilizationRatios() {
        var first = MediaResourceProfileHarness.parseCgroupSnapshot(
                "100", "max", "usage_usec 100", "max 100000", "2", "max");
        var second = MediaResourceProfileHarness.parseCgroupSnapshot(
                "120", "max", "usage_usec 200", "max 100000", "3", "max");
        var usage = MediaResourceProfileHarness.summarizeCgroupUsage(List.of(
                new MediaResourceProfileHarness.CgroupSample(1_000, first),
                new MediaResourceProfileHarness.CgroupSample(1_000_001_000, second)));

        assertThat(usage.memoryLimitBytes().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.cpuLimitCores().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.taskLimit().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.memoryUtilizationRatio().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.cpuUtilizationRatio().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.taskUtilizationRatio().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
    }

    @Test
    void changingFiniteCgroupLimitsDoNotProduceUtilizationRatios() {
        var first = MediaResourceProfileHarness.parseCgroupSnapshot(
                "100", "1000", "usage_usec 100", "100000 100000", "2", "10");
        var second = MediaResourceProfileHarness.parseCgroupSnapshot(
                "120", "2000", "usage_usec 200", "200000 100000", "3", "20");
        var usage = MediaResourceProfileHarness.summarizeCgroupUsage(List.of(
                new MediaResourceProfileHarness.CgroupSample(1_000, first),
                new MediaResourceProfileHarness.CgroupSample(1_000_001_000, second)));

        assertThat(usage.memoryLimitBytes().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.cpuLimitCores().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.taskLimit().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.memoryUtilizationRatio().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.cpuUtilizationRatio().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.taskUtilizationRatio().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
    }

    @Test
    void cgroupCpuCounterResetRemainsNotMeasured() {
        var beforeReset = MediaResourceProfileHarness.parseCgroupSnapshot(
                "100", "1000", "usage_usec 900", "100000 100000", "2", "10");
        var afterReset = MediaResourceProfileHarness.parseCgroupSnapshot(
                "120", "1000", "usage_usec 25", "100000 100000", "3", "10");
        var usage = MediaResourceProfileHarness.summarizeCgroupUsage(List.of(
                new MediaResourceProfileHarness.CgroupSample(1_000, beforeReset),
                new MediaResourceProfileHarness.CgroupSample(1_000_001_000, afterReset)));

        assertThat(usage.cpuUsageNanos().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(usage.cpuUsageNanos().reason()).contains("counter decreased");
        assertThat(usage.cpuUtilizationRatio().state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
    }

    @Test
    void cgroupUsageOverFiniteLimitsRemainsVisibleAboveOneHundredPercent() {
        var first = MediaResourceProfileHarness.parseCgroupSnapshot(
                "120", "100", "usage_usec 0", "100000 100000", "12", "10");
        var second = MediaResourceProfileHarness.parseCgroupSnapshot(
                "90", "100", "usage_usec 150000", "100000 100000", "8", "10");
        var usage = MediaResourceProfileHarness.summarizeCgroupUsage(List.of(
                new MediaResourceProfileHarness.CgroupSample(1_000, first),
                new MediaResourceProfileHarness.CgroupSample(100_001_000, second)));

        assertThat(usage.memoryCurrentSampledPeakBytes().value()).isEqualTo(120.0);
        assertThat(usage.memoryUtilizationRatio().value()).isEqualTo(1.2);
        assertThat(usage.cpuUsageNanos().value()).isEqualTo(150_000_000.0);
        assertThat(usage.cpuUtilizationRatio().value()).isEqualTo(1.5);
        assertThat(usage.taskCountSampledPeak().value()).isEqualTo(12.0);
        assertThat(usage.taskUtilizationRatio().value()).isEqualTo(1.2);
    }

    @Test
    void unknownHeapSamplesRemainUnmeasuredInsteadOfBecomingZero() {
        var unavailable = MediaResourceProfileHarness.summarizeHeapPeak(-1, -1);
        var mixed = MediaResourceProfileHarness.summarizeHeapPeak(0, -1, 128);

        assertThat(unavailable.state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(unavailable.value()).isNaN();
        assertThat(unavailable.reason()).contains("sample was unavailable");
        assertThat(mixed.state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(mixed.value()).isNaN();
        assertThat(mixed.reason()).contains("sample was unavailable");
    }

    @Test
    void measuredResourceReadingsRejectNegativeValuesButAllowZero() {
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Reading(
                MediaResourceProfileHarness.State.MEASURED, -0.5, "bytes", ""));

        assertThat(new MediaResourceProfileHarness.Reading(
                MediaResourceProfileHarness.State.MEASURED, 0, "bytes", "").value()).isZero();
    }

    @Test
    void processRssAdaptersParseUnitsAndKeepUnavailableSamplesUnknown() {
        assertThat(MediaResourceProfileHarness.parseLinuxProcessRss("Name:\tjava\nVmRSS:\t1024 kB\n")
                .value()).isEqualTo(1_048_576.0);
        assertThat(MediaResourceProfileHarness.parseLinuxProcessRss("Name:\tjava\n")
                .state()).isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.parsePsProcessRss(" 256\n").value()).isEqualTo(262_144.0);
        assertThat(MediaResourceProfileHarness.parsePsProcessRss("not-rss").state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.summarizeProcessRss(128, -1, 256).state())
                .isEqualTo(MediaResourceProfileHarness.State.NOT_MEASURED);
        assertThat(MediaResourceProfileHarness.summarizeProcessRss(128, 256).value()).isEqualTo(256.0);
    }

    @Test
    void unavailableHeapPeakRemainsNotMeasuredInReportAndTsv() {
        var resources = new java.util.EnumMap<MediaResourceProfileHarness.Resource,
                MediaResourceProfileHarness.Reading>(MediaResourceProfileHarness.Resource.class);
        resources.put(MediaResourceProfileHarness.Resource.HEAP_PEAK_BYTES,
                MediaResourceProfileHarness.summarizeHeapPeak(4096, -1, 8192));
        var report = new MediaResourceProfileHarness.Report(
                1, 1, 1, 0, 0, MediaResourceProfileHarness.Outcome.COMPLETED, true,
                1_000_000, 1_000_000, 1.0, 1.0, 1.0, 1.0,
                new MediaResourceProfileHarness.Environment("JDK 27", "Vendor", "runtime", "macOS", "version",
                        "arm64", 1,
                        "NOT_CONFIGURED", "NOT_CONFIGURED"), resources);

        String[] fields = report.toTsv().split("\\t", -1);

        assertThat(fields[16]).startsWith("NOT_MEASURED:")
                .contains("heap sample was unavailable");
    }

    @Test
    void timeoutCancelsCooperativeWorkersAndReportsAbortInsteadOfASuccessfulBaseline() throws Exception {
        MediaResourceProfileHarness.Report report = MediaResourceProfileHarness.measure(
                1, 1, Duration.ofMillis(20), index -> TimeUnit.SECONDS.sleep(10));

        assertThat(report.outcome()).isEqualTo(MediaResourceProfileHarness.Outcome.ABORTED);
        assertThat(report.workerPoolTerminated()).isTrue();
        assertThat(report.completedOperations()).isZero();
        assertThat(report.failedOperations()).isZero();
        assertThat(report.incompleteOperations()).isEqualTo(1);
        assertThat(report.p50Millis()).isNaN();
        assertThat(report.p95Millis()).isNaN();
        assertThat(report.p99Millis()).isNaN();
        assertThat(report.toTsv()).contains("ABORTED");
    }

    @Test
    void partialProfileCannotPresentCompletedOrCancelledLatencyAsAFullBaseline() throws Exception {
        MediaResourceProfileHarness.Report report = MediaResourceProfileHarness.measure(
                1, 2, Duration.ofSeconds(1), index -> {
                    if (index == 1) TimeUnit.SECONDS.sleep(10);
                });

        assertThat(report.outcome()).isEqualTo(MediaResourceProfileHarness.Outcome.ABORTED);
        assertThat(report.completedOperations()).isEqualTo(1);
        assertThat(report.incompleteOperations()).isEqualTo(1);
        assertThat(report.p95Millis()).isNaN();
        assertThatIllegalArgumentException().isThrownBy(() -> new MediaResourceProfileHarness.Report(
                report.concurrency(), report.requestedOperations(), report.completedOperations(), report.failedOperations(),
                report.incompleteOperations(), report.outcome(), report.workerPoolTerminated(), report.budgetNanos(),
                report.elapsedNanos(), report.throughputOperationsPerSecond(), 1, 1, 1,
                report.environment(), report.resources()));
    }
}
