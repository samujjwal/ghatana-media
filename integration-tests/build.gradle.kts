import java.io.File
import java.util.Locale

/*
 * Build file for audio-video integration-tests module.
 *
 * This module runs end-to-end integration tests for the audio-video product
 * suite. Tests are gated by the `integration` tag and require Docker for
 * Testcontainers-based container orchestration (gated by GH-90000 until the
 * real service images are available).
 */
plugins {
    id("java-module")
}

group = "com.ghatana.audio-video"
version = rootProject.version

description = "Audio-Video end-to-end integration tests (STT, TTS, multi-service workflows)"

val focusedRuntimeIntegration = providers.gradleProperty("ghatana.media.compositeScope").orNull == "FOCUSED"
        && providers.gradleProperty("ghatana.media.focusedModules").orNull.orEmpty()
            .split(',').any { it.trim().equals("runtime-integration", ignoreCase = true) }

dependencies {
    // Runtime helpers shared across audio-video Java modules
    testImplementation(project(":services:media:libs:java:common"))
    // MultimodalGrpcServer extends the shared gRPC server base used by this test.
    testImplementation(project(":services:media:libs:common"))
    testImplementation(project(":services:media:modules:speech:stt-service"))
    testImplementation(project(":services:media:modules:speech:tts-service"))
    testImplementation(project(":services:media:modules:vision:vision-service"))
    testImplementation(project(":services:media:modules:production:rendering"))
    // J-12: the animation IT renders the same scene in-process to compare pre-encode frame digests with the launcher's.
    testImplementation(project(":services:media:modules:production:animation"))
    testImplementation(project(":services:media:modules:audio-streaming"))
    testImplementation(project(":services:media:modules:video-streaming"))

    // Real launcher + durable-provider wiring for launcher-level end-to-end tests
    testImplementation(project(":services:media:launcher"))
    testImplementation(project(":services:media:modules:intelligence:multimodal-service"))
    testImplementation(project(":services:media:modules:infrastructure:messaging"))
    testImplementation(project(":services:media:runtime-contracts"))
    testImplementation(project(":services:media:providers:aws-postgresql"))
    // Data Cloud remains an optional FULL-profile adapter; runtime-integration FOCUSED
    // deliberately compiles without the Data Cloud project or its owning Ghatana service.
    if (!focusedRuntimeIntegration) {
        testImplementation(project(":services:media:adapters:data-cloud-media"))
        testImplementation(project(":services:data-cloud:planes:shared-spi"))
    }
    testImplementation(project(":services:media:adapters:agent-tools-media"))
    testImplementation(project(":ghatana-tools:runtime:java:tool-contracts"))
    testImplementation(project(":ghatana-tools:runtime:java:tool-runtime"))
    testImplementation(project(":ghatana-tools:runtime:java:tool-test-support"))

    // Platform testing utilities (EventloopTestBase, etc.)
    testImplementation("com.ghatana.platform:governance:${providers.gradleProperty("ghatana.shared.version").get()}")
    testImplementation("com.ghatana.platform:messaging:${providers.gradleProperty("ghatana.shared.version").get()}")
    testImplementation("com.ghatana.platform:testing:${providers.gradleProperty("ghatana.shared.version").get()}")
    testImplementation("com.ghatana.platform:testing-activej:${providers.gradleProperty("ghatana.shared.version").get()}")

    // Task 12 starts the actual Shared Auth Gateway launcher as a child process and applies its canonical migrations.
    testImplementation("com.ghatana.shared-services:auth-gateway:${providers.gradleProperty("ghatana.shared.version").get()}")
    testImplementation(libs.flyway.core)
    testImplementation(libs.flyway.postgresql)

    // Testcontainers: standard containers (includes core testcontainers with Docker Compose support)
    testImplementation(libs.bundles.testing.containers)
    testImplementation(libs.testcontainers.localstack)
    testImplementation(libs.testcontainers.junit.jupiter)

    // H2 in PostgreSQL compatibility mode backs MediaSubjectIsolationHttpIT.
    testImplementation(libs.h2)

    // AWS SDK for direct S3 byte verification against LocalStack
    testImplementation(platform(libs.aws.sdk.bom))
    testImplementation(libs.aws.s3)

    // JUnit + AssertJ
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testImplementation(libs.mockito.junit.jupiter)
    testImplementation(libs.nimbus.jose.jwt)

    testRuntimeOnly(libs.junit.platform.launcher)
}

if (focusedRuntimeIntegration) {
    sourceSets.test {
        java.exclude(
            "com/ghatana/media/launcher/MediaDataCloudBoundaryIT.java",
            "com/ghatana/audio/video/integration/AudioVideoDataCloudAepAgentE2ETest.java",
            "com/ghatana/audio/video/integration/AudioVideoDataCloudAepIntegrationJourneyTest.java"
        )
    }
}

tasks.test {
    // Keep ordinary integration verification bounded. Long-running soak cases
    // have their own explicit task below so they cannot unexpectedly hold up a
    // normal development test run.
    useJUnitPlatform {
        includeTags("integration")
        excludeTags("soak")
    }

    // The image-gated test conditions inspect these environment-selected images.
    // Keep Gradle's up-to-date checks aligned with that runtime input so changing
    // candidates cannot silently reuse an earlier skip result.
    inputs.property(
        "audioVideoSttImage",
        providers.environmentVariable("AUDIO_VIDEO_STT_IMAGE").orElse("ghatana/stt-service:latest")
    )
    inputs.property(
        "audioVideoTtsImage",
        providers.environmentVariable("AUDIO_VIDEO_TTS_IMAGE").orElse("ghatana/tts-service:latest")
    )

    // Docker tags and daemon availability can change without Gradle inputs
    // changing, so always reevaluate image-gated integration conditions.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}

// A JavaExec host gives the process-boundary fixture an explicit, Gradle-resolved
// runtime classpath. The fixture passes that same path to MediaLauncher children;
// it does not depend on Gradle Test worker classloader internals or nested builds.
val integrationTestRuntimeClasspath = sourceSets.named("test").get().runtimeClasspath
tasks.named<Test>("test") {
    // Gradle can print the task heading again when concurrent output resumes.
    // Bind managed verification to the task actions for this invocation instead.
    val journeyRun = providers.gradleProperty("ghatana.media.journeyRun").orNull
    if (journeyRun != null) {
        require(journeyRun.matches(Regex("[0-9a-f]{32}")))
        doFirst { logger.lifecycle("MEDIA_JOURNEY_TASK $journeyRun START") }
        doLast { logger.lifecycle("MEDIA_JOURNEY_TASK $journeyRun END") }
    }
    doFirst {
        systemProperty("media.child.classpath", integrationTestRuntimeClasspath.asPath)
    }
}

tasks.register<Test>("integrationSoakTest") {
    group = "verification"
    description = "Run integration tests tagged soak; these may run for many hours."
    dependsOn(tasks.named("testClasses"))
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = integrationTestRuntimeClasspath
    // Gradle's default Test report locations are shared with the conventional `test`
    // task unless each custom Test task selects its own locations. Keep the runner's
    // exact-selector readback tied to this task and preserve the ordinary test report.
    reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/integrationSoakTest"))
    reports.html.outputLocation.set(layout.buildDirectory.dir("reports/tests/integrationSoakTest"))
    binaryResultsDirectory.set(layout.buildDirectory.dir("test-results/integrationSoakTest/binary"))
    useJUnitPlatform {
        includeTags("integration & soak")
    }
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }

    doFirst {
        // Long soaks restart MediaLauncher after hours. Keep the test worker and each
        // child JVM insulated from Gradle cache cleanup by snapshotting resolved file
        // classpath entries into this build's invocation-owned temp directory. Project
        // output directories stay in place because the single-writer Gradle contract
        // keeps them stable while a selector runs.
        val snapshotRoot = layout.buildDirectory.dir("tmp/integrationSoakTest-runtime-classpath").get().asFile
        if (snapshotRoot.exists() && !snapshotRoot.deleteRecursively()) {
            throw GradleException("Could not clear the prior integrationSoakTest runtime classpath snapshot")
        }
        if (!snapshotRoot.mkdirs() && !snapshotRoot.isDirectory) {
            throw GradleException("Could not create the integrationSoakTest runtime classpath snapshot")
        }

        val stagedEntries = integrationTestRuntimeClasspath.asPath
            .split(File.pathSeparatorChar)
            .filter(String::isNotBlank)
            .mapIndexedNotNull { index, entry ->
                val source = File(entry)
                if (source.isDirectory) {
                    source
                } else if (source.isFile) {
                    val target = snapshotRoot.resolve("%04d-%s".format(Locale.ROOT, index, source.name))
                    try {
                        source.copyTo(target, overwrite = true)
                    } catch (failure: Exception) {
                        throw GradleException(
                            "Could not stage integrationSoakTest classpath entry ${source.name}", failure)
                    }
                    target
                } else if (!source.exists() && source.extension.isNotEmpty()) {
                    throw GradleException("Required integrationSoakTest classpath entry is missing: ${source.name}")
                } else if (!source.exists()) {
                    // Some project classpath entries are output directories that are not
                    // created when their owning project has no classes for this source set.
                    null
                } else {
                    throw GradleException("Unsupported integrationSoakTest classpath entry: ${source.name}")
                }
            }
        val stableClasspath = files(stagedEntries)
        classpath = stableClasspath
        systemProperty("media.child.classpath", stableClasspath.asPath)
    }
}

// Exercise the packaged owner command through its generated distribution script. This is
// opt-in because the production target guard requires an externally provisioned,
// root-owned allowlist for the exact fixed test-only PostgreSQL/S3 endpoint tuple.
val sourceRightsAllowlistPath = providers.environmentVariable("MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE")
val sourceRightsPostgresPort = providers.environmentVariable("MEDIA_SOURCE_RIGHTS_IT_POSTGRES_PORT")
val sourceRightsS3Port = providers.environmentVariable("MEDIA_SOURCE_RIGHTS_IT_S3_PORT")
val sourceRightsBucket = providers.environmentVariable("MEDIA_SOURCE_RIGHTS_IT_BUCKET")
val sourceRightsLauncherProject = project(":services:media:launcher")
val sourceRightsInstalledScript = sourceRightsLauncherProject.layout.buildDirectory
    .file("install/launcher/bin/media-dev-source-rights")
val sourceRightsInstalledTestPrerequisites = providers.provider<Any> {
    val externalInputsPresent = listOf(
        sourceRightsAllowlistPath, sourceRightsPostgresPort, sourceRightsS3Port, sourceRightsBucket
    ).all { !it.orNull.isNullOrBlank() }
    if (externalInputsPresent) {
        listOf(tasks.named("testClasses"), sourceRightsLauncherProject.tasks.named("installDist"))
    } else {
        emptyList<Any>()
    }
}

tasks.register<Test>("sourceRightsInstalledDistributionTest") {
    group = "verification"
    description = "Run the source-rights journey through the installed CLI against disposable PostgreSQL/LocalStack."
    dependsOn(sourceRightsInstalledTestPrerequisites)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = integrationTestRuntimeClasspath
    useJUnitPlatform { includeTags("integration") }
    filter { includeTestsMatching("com.ghatana.media.integration.MediaDevSourceRightsProvisioningIT") }
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }

    doFirst {
        val allowlist = sourceRightsAllowlistPath.orNull?.takeIf { it.isNotBlank() }
            ?: throw GradleException(
                "Set MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE to the pre-provisioned root-owned allowlist " +
                    "for this exact disposable target; installed CLI test will not fall back to the harness."
            )
        if (!project.file(allowlist).isFile) {
            throw GradleException(
                "MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE must name an existing root-managed allowlist; " +
                    "installed CLI test will not fall back to the harness."
            )
        }
        fun requiredPort(name: String, provider: org.gradle.api.provider.Provider<String>): Int {
            val raw = provider.orNull
                ?: throw GradleException("Set $name to the fixed host port bound in the root-managed allowlist.")
            val parsed = raw.toIntOrNull()
            if (parsed == null || parsed !in 1..65_535) {
                throw GradleException("$name must be a fixed TCP port from 1 through 65535.")
            }
            return parsed
        }
        val postgres = requiredPort("MEDIA_SOURCE_RIGHTS_IT_POSTGRES_PORT", sourceRightsPostgresPort)
        val s3 = requiredPort("MEDIA_SOURCE_RIGHTS_IT_S3_PORT", sourceRightsS3Port)
        if (postgres == s3) throw GradleException("PostgreSQL and S3 test endpoints must use distinct fixed ports.")
        if (sourceRightsBucket.orNull != "media-source-rights-it") {
            throw GradleException(
                "Set MEDIA_SOURCE_RIGHTS_IT_BUCKET to the fixed disposable test bucket " +
                    "media-source-rights-it and bind that exact bucket in the allowlist."
            )
        }
        val script = sourceRightsInstalledScript.get().asFile
        if (!script.isFile || !script.canExecute()) {
            throw GradleException("Packaged source-rights command is missing or not executable: $script")
        }
        systemProperty("media.sourceRights.installedScript", "true")
        systemProperty("media.sourceRights.installedScriptPath", script.absolutePath)
        systemProperty("media.sourceRights.postgresPort", postgres.toString())
        systemProperty("media.sourceRights.s3Port", s3.toString())
        systemProperty("media.child.classpath", integrationTestRuntimeClasspath.asPath)
    }

    doLast {
        val report = reports.junitXml.outputLocation.get().asFile
            .walkTopDown().firstOrNull { it.isFile && it.name ==
                "TEST-com.ghatana.media.integration.MediaDevSourceRightsProvisioningIT.xml" }
            ?: throw GradleException("Installed source-rights CLI test produced no JUnit result; it did not run.")
        val xml = report.readText()
        if (Regex("\\bskipped=\"[1-9][0-9]*\"").containsMatchIn(xml)) {
            throw GradleException(
                "Installed source-rights CLI test was skipped (for example, Docker is unavailable); no CLI " +
                    "coverage was established."
            )
        }
    }
}

tasks.register<JavaExec>("postgresWorkflowProcessRestart") {
    group = "verification"
    description = "Verify PostgreSQL-backed Media metrics across separate launcher processes"
    dependsOn(tasks.named("testClasses"))
    classpath = integrationTestRuntimeClasspath
    mainClass.set("com.ghatana.media.integration.MediaRuntimePostgresWorkflowMetricsIT")
    doFirst {
        systemProperty("media.child.classpath", integrationTestRuntimeClasspath.asPath)
    }
}

// Test-only module: no compiled main classes exist, so there is no public API surface to verify.
tasks.named("verifyIntentionalPublicApi") {
    onlyIf { layout.buildDirectory.dir("classes/java/main").get().asFile.isDirectory }
}
