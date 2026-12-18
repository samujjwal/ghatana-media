import com.google.protobuf.gradle.id
import org.gradle.jvm.application.tasks.CreateStartScripts
import org.gradle.api.tasks.Sync
import java.util.zip.ZipFile

plugins {
    id("java-application")
    id("com.google.protobuf")
    jacoco
}

group = "com.ghatana.services"
version = rootProject.version.toString()
description = "Media Service standalone artifact, job, stream, and processing runtime"

// Document Intelligence is an optional source-free runtime artifact. The normal Media build must remain independent
// from DI; only the explicitly selected OCR consumer profile adds its published client and adapter sources.
val mediaDiClientEnabled = when (providers.gradleProperty("ghatana.media.documentIntelligenceClient").orNull) {
    null, "false" -> false
    "true" -> true
    else -> throw GradleException("ghatana.media.documentIntelligenceClient must be true or false")
}
val mediaDiClientVersion = providers.gradleProperty("ghatana.media.documentIntelligenceClientVersion")
    .orElse("0.1.0-SNAPSHOT").get()
if (mediaDiClientEnabled) {
    sourceSets.main {
        java.srcDir("src/document-intelligence/java")
        resources.srcDir("src/document-intelligence/resources")
    }
}

val mediaAgentToolsGrpc = providers.gradleProperty("ghatana.media.agentToolsGrpc").orNull == "true"
if (mediaAgentToolsGrpc) {
    sourceSets.test { java.srcDir("src/tools-grpc-test/java") }
}

application {
    mainClass.set("com.ghatana.media.launcher.MediaLauncher")
    // The JDK HTTP server writes headers and bodies separately. Disable Nagle's
    // algorithm so small control-plane responses do not wait for delayed ACKs.
    applicationDefaultJvmArgs = listOf("-Dsun.net.httpserver.nodelay=true")
}

// The modality server is part of the launcher distribution so its ServiceLoader lookup
// sees ComposedMediaRuntimePortFactory without introducing a launcher -> Vision cycle.
val visionStartScripts = tasks.register<CreateStartScripts>("visionStartScripts") {
    applicationName = "vision-service"
    mainClass.set("com.ghatana.audio.video.vision.grpc.VisionGrpcServer")
    outputDir = layout.buildDirectory.dir("vision-start-scripts").get().asFile
    classpath = files(tasks.named<Jar>("jar").map { it.archiveFile }, configurations.runtimeClasspath)
}

val sourceRightsStartScripts = tasks.register<CreateStartScripts>("sourceRightsStartScripts") {
    applicationName = "media-dev-source-rights"
    mainClass.set("com.ghatana.media.launcher.MediaDevSourceRightsProvisioningCommand")
    outputDir = layout.buildDirectory.dir("source-rights-start-scripts").get().asFile
    classpath = files(tasks.named<Jar>("jar").map { it.archiveFile }, configurations.runtimeClasspath)
}

distributions {
    main {
        contents {
            from(visionStartScripts) { into("bin") }
            from(sourceRightsStartScripts) { into("bin") }
        }
    }
}

val verifyVisionDistributionEntryPoint = tasks.register("verifyVisionDistributionEntryPoint") {
    group = "verification"
    description = "Verifies the packaged Vision script carries the canonical runtime factory."
    dependsOn(visionStartScripts, tasks.named<Jar>("jar"))
    doLast {
        val outputDir = visionStartScripts.get().outputDir ?: error("Vision start script output directory is unset")
        val script = outputDir.resolve("vision-service")
        check(script.isFile) { "Vision start script was not generated: $script" }
        check(script.readText().contains("\$APP_HOME/lib/launcher-${project.version}.jar")) {
            "Vision start script is missing the launcher JAR from its classpath"
        }
        val jarFile = tasks.named<Jar>("jar").get().archiveFile.get().asFile
        ZipFile(jarFile).use { archive ->
            val descriptor = archive.getEntry("META-INF/services/com.ghatana.media.runtime.MediaRuntimePortFactory")
                ?: error("Launcher JAR is missing the MediaRuntimePortFactory service descriptor")
            val implementation = archive.getInputStream(descriptor).bufferedReader().use { it.readText() }
            check(implementation.lines().any { it.trim() == "com.ghatana.media.launcher.ComposedMediaRuntimePortFactory" }) {
                "Launcher JAR does not register the canonical MediaRuntimePortFactory"
            }
        }
    }
}

val verifySourceRightsDistributionEntryPoint = tasks.register("verifySourceRightsDistributionEntryPoint") {
    group = "verification"
    description = "Verifies the private DEV source-rights command is packaged as a separate entry point."
    dependsOn(sourceRightsStartScripts, tasks.named<Jar>("jar"))
    doLast {
        val outputDir = sourceRightsStartScripts.get().outputDir
            ?: error("Source-rights start script output directory is unset")
        val script = outputDir.resolve("media-dev-source-rights")
        check(script.isFile) { "Source-rights start script was not generated: $script" }
        check(script.readText().contains("com.ghatana.media.launcher.MediaDevSourceRightsProvisioningCommand")) {
            "Source-rights start script does not target the private DEV command"
        }
        check(script.readText().contains("\$APP_HOME/lib/launcher-${project.version}.jar")) {
            "Source-rights start script is missing the launcher JAR from its classpath"
        }
    }
}

tasks.named<Sync>("installDist") {
    dependsOn(verifyVisionDistributionEntryPoint, verifySourceRightsDistributionEntryPoint)
    // The legacy local Compose target may still bind build/install/launcher.
    // Managed upgrades must never replace files beneath that live mount.
    if (providers.gradleProperty("ghatana.media.managedInstall").orNull == "true") {
        into(layout.buildDirectory.dir("managed-install/launcher"))
    }
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}" }
    plugins {
        id("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}" }
    }
    generateProtoTasks { all().configureEach { plugins { id("grpc") } } }
}

dependencies {
    if (providers.gradleProperty("ghatana.media.agentToolsGrpc").orNull == "true") {
        runtimeOnly(project(":services:media:adapters:agent-tools-media"))
    }
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.stub)
    implementation(libs.protobuf.java)
    compileOnly(libs.javax.annotation.api)
    testImplementation(libs.grpc.inprocess)
    val dependencyProfile = providers.gradleProperty("ghatana.media.dependencyProfile")
        .orElse("DEV_SOURCE_COMPOSITE").get()
    val artifactOnly = dependencyProfile == "DEV_ARTIFACT_ONLY"
    val sharedVersion = providers.gradleProperty(
        if (artifactOnly) "ghatana.media.dev.shared.version" else "ghatana.shared.version"
    ).get()
    val toolsVersion = providers.gradleProperty(
        if (artifactOnly) "ghatana.media.dev.tools.version" else "ghatana.tools.version"
    ).get()

    implementation(project(":services:media:runtime-contracts"))
    implementation(project(":services:media:modules:production:timeline"))
    implementation(project(":services:media:modules:production:delivery"))
    implementation(project(":services:media:modules:production:animation"))
    implementation(project(":services:media:modules:production:rendering"))
    implementation(project(":services:media:modules:production:review"))
    implementation(project(":services:media:modules:production:audio-mixing"))
    implementation(project(":services:media:modules:production:simulation"))
    implementation(project(":services:media:modules:production:spatial"))
    implementation(project(":services:media:audio-video-observability"))
    runtimeOnly(project(":services:media:providers:aws-postgresql"))

    implementation(project(":services:media:modules:audio-streaming"))
    implementation(project(":services:media:modules:video-streaming"))
    implementation(project(":services:media:modules:speech:stt-service"))
    implementation(project(":services:media:libs:java:common"))
    implementation(project(":services:media:modules:speech:tts-service"))
    implementation(project(":services:media:modules:vision:vision-service"))
    implementation(project(":services:media:modules:intelligence:multimodal-service"))
    implementation(project(":services:media:modules:infrastructure:messaging"))
    implementation(project(":services:media:modules:infrastructure:persistence"))
    implementation(project(":services:media:modules:infrastructure:cache"))
    implementation(project(":services:media:modules:infrastructure:security"))

    implementation("com.ghatana.platform:core:$sharedVersion")
    implementation("com.ghatana.platform:observability:$sharedVersion")
    implementation("com.ghatana.platform:config:$sharedVersion")
    implementation("com.ghatana.platform:database:$sharedVersion")
    implementation("com.ghatana.platform:security:$sharedVersion")
    implementation("com.ghatana.platform:governance:$sharedVersion")
    implementation("com.ghatana.platform:messaging:$sharedVersion")
    implementation("com.ghatana.platform:contracts:$sharedVersion")

    implementation(libs.activej.promise)
    implementation(libs.bundles.activej.core)
    implementation(libs.activej.common)
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)
    implementation(libs.micrometer.registry.prometheus)
    if (mediaDiClientEnabled) {
        implementation("dev.ghatana.documentintelligence:document-intelligence-java-client:$mediaDiClientVersion")
    }
    if (artifactOnly) {
        implementation("com.ghatana:launcher-support:${providers.gradleProperty("ghatana.media.dev.launcherSupport.version").get()}")
    } else if (dependencyProfile == "DEV_SOURCE_COMPOSITE") {
        implementation(project(":platform:java:launcher-support"))
    } else {
        throw GradleException("launcher-support is not admitted for dependency profile $dependencyProfile")
    }

    compileOnly(libs.jetbrains.annotations)
    compileOnly(libs.lombok)
    annotationProcessor(libs.lombok)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.assertj.core)
    testImplementation(libs.mockito.core)
    testImplementation(libs.jackson.dataformat.yaml)
    testImplementation(project(":services:media:providers:aws-postgresql"))
    // Real agent-tool journey over the canonical runtime (local vision provider).
    testImplementation(project(":services:media:adapters:agent-tools-media"))
    testImplementation("com.ghatana.platform:tool-runtime:$toolsVersion")
    testImplementation("com.ghatana.platform:agent-core:$sharedVersion")
    testImplementation("com.ghatana.platform:agent-runtime:$sharedVersion")
    testImplementation("com.ghatana.platform:tool-test-support:$toolsVersion")
    if (mediaAgentToolsGrpc) {
        testImplementation("com.ghatana.platform:tool-transport-grpc:$toolsVersion")
        testImplementation(libs.grpc.netty.shaded)
    }
    testImplementation("com.ghatana.platform:testing-activej:$sharedVersion")
    testImplementation(platform(libs.aws.sdk.bom))
    testImplementation(libs.aws.s3)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.localstack)
    testImplementation(libs.testcontainers.junit.jupiter)
}

// Reuse the repository's public test-only TLS fixtures for transport tests.
tasks.processTestResources {
    from(projectDir.parentFile.resolve("libs/common/src/test/resources/tls")) {
        include("rotation-a-cert.pem", "rotation-a-key.pem")
        into("speech-grpc-tls")
    }
}

tasks.test {
    useJUnitPlatform()
    inputs.property("mediaDevRenderFfmpeg", providers.environmentVariable("MEDIA_DEV_RENDER_FFMPEG").orElse(""))
    inputs.property("mediaDevRenderFfprobe", providers.environmentVariable("MEDIA_DEV_RENDER_FFPROBE").orElse(""))
    val streamInspectionSdk = providers.environmentVariable("MEDIA_DEV_STREAM_INSPECTION_SDK").orElse("")
    inputs.property("mediaDevStreamInspectionSdk", streamInspectionSdk)
    inputs.files(streamInspectionSdk.map { path ->
        if (path.isBlank()) emptyList() else {
            val module = file(path)
            listOf(module, module.resolveSibling("http-core.js"), module.resolveSibling("operations.js"))
        }
    }).withPropertyName("mediaDevStreamInspectionSdkFiles")
    doFirst {
        systemProperty("media.child.classpath", sourceSets.test.get().runtimeClasspath.asPath)
    }
    finalizedBy(tasks.jacocoTestReport)
}

jacoco { toolVersion = libs.versions.jacoco.get() }

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(false)
    }
}

tasks.jacocoTestCoverageVerification {
    dependsOn(tasks.jacocoTestReport)
    violationRules {
        rule {
            limit {
                counter = "INSTRUCTION"
                value = "COVEREDRATIO"
                minimum = "0.60".toBigDecimal()
            }
        }
    }
}

tasks.named("check") { dependsOn(tasks.jacocoTestCoverageVerification) }
