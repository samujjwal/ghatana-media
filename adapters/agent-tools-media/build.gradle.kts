plugins {
    id("java-module")
}

// Only deployments with the authorized-host Tools transport artifact opt into its wire bridge.
val toolsGrpc = providers.gradleProperty("ghatana.media.agentToolsGrpc").orNull == "true"
if (toolsGrpc) {
    sourceSets.main { java.srcDir("src/tools-grpc/java") }
    sourceSets.test { java.srcDir("src/tools-grpc-test/java") }
}

dependencies {
    if (toolsGrpc) {
        val artifactOnly = providers.gradleProperty("ghatana.media.dependencyProfile").orNull == "DEV_ARTIFACT_ONLY"
        val version = providers.gradleProperty(
            if (artifactOnly) "ghatana.media.dev.tools.version" else "ghatana.tools.version").get()
        implementation("com.ghatana.platform:tool-transport-grpc:$version")
        implementation(libs.grpc.stub)
        implementation(libs.grpc.protobuf)
        testImplementation(libs.grpc.inprocess)
        testImplementation(libs.grpc.netty.shaded)
        testImplementation("com.ghatana.platform:testing-activej:${providers.gradleProperty("ghatana.shared.version").get()}")
    }
    // Optional integration boundary: keep canonical Tool SPI adapters out of core modality libraries.
    implementation(project(":services:media:libs:common"))
    implementation(project(":services:media:runtime-contracts"))
    implementation(project(":services:media:modules:intelligence:multimodal-service"))
    implementation("com.ghatana.platform:tool-runtime:${providers.gradleProperty("ghatana.tools.version").get()}")
    implementation(libs.networknt.validator)

    // The moved agent wrappers use Shared's agent contracts/runtime directly.
    implementation("com.ghatana.platform:agent-core:${providers.gradleProperty("ghatana.shared.version").get()}")
    implementation("com.ghatana.platform:agent-runtime:${providers.gradleProperty("ghatana.shared.version").get()}")
    implementation(libs.jackson.databind)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.junit.jupiter)
    testImplementation("com.ghatana.platform:tool-test-support:${providers.gradleProperty("ghatana.tools.version").get()}")
    testImplementation("com.ghatana.platform:testing-activej:${providers.gradleProperty("ghatana.shared.version").get()}")
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}

val ledgerTestRuntimeClasspath = sourceSets.named("test").get().runtimeClasspath
tasks.test {
    useJUnitPlatform()
    // Cross-process claim tests launch separate JVMs and pass the exact test runtime
    // classpath explicitly instead of depending on Gradle Test worker classloader internals.
    doFirst {
        systemProperty("media.child.classpath", ledgerTestRuntimeClasspath.asPath)
        if (toolsGrpc) {
            systemProperty("media.test.tls", rootProject.file("libs/common/src/test/resources/tls").absolutePath)
        }
    }
}
