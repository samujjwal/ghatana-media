plugins {
    id("java-module")
    alias(libs.plugins.spotbugs)
}

group = "com.ghatana.media"
version = rootProject.version

description = "Media Runtime S3 artifact and PostgreSQL state providers"

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(libs.versions.java.get().toInt())) }
}

dependencies {
    val dependencyProfile = providers.gradleProperty("ghatana.media.dependencyProfile")
        .orElse("DEV_SOURCE_COMPOSITE").get()
    val artifactOnly = dependencyProfile == "DEV_ARTIFACT_ONLY"
    val sharedVersion = providers.gradleProperty(
        if (artifactOnly) "ghatana.media.dev.shared.version" else "ghatana.shared.version"
    ).get()

    api(project(":services:media:runtime-contracts"))
    implementation(project(":services:media:modules:infrastructure:messaging"))
    implementation(project(":services:media:modules:production:timeline"))
    implementation(project(":services:media:modules:production:delivery"))
    implementation(project(":services:media:modules:production:review"))
    implementation("com.ghatana.platform:core:$sharedVersion")
    implementation("com.ghatana.platform:messaging:$sharedVersion")
    implementation("com.ghatana.platform:governance:$sharedVersion")
    implementation("com.ghatana.platform:security:$sharedVersion")
    if (artifactOnly) {
        implementation("com.ghatana:launcher-support:${providers.gradleProperty("ghatana.media.dev.launcherSupport.version").get()}")
    } else if (dependencyProfile == "DEV_SOURCE_COMPOSITE") {
        implementation(project(":platform:java:launcher-support"))
    } else {
        throw GradleException("launcher-support is not admitted for dependency profile $dependencyProfile")
    }
    implementation(platform(libs.jackson.bom))
    implementation(libs.jackson.databind)
    implementation(libs.hikaricp)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(platform(libs.aws.sdk.bom))
    implementation(libs.aws.s3)
    implementation(libs.postgresql)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testImplementation(project(":services:media:modules:production:timeline"))
    testImplementation(libs.h2)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.localstack)
    testImplementation(libs.testcontainers.junit.jupiter)
    testRuntimeOnly(libs.junit.jupiter.engine)
}

val providerTestRuntimeClasspath = sourceSets.named("test").get().runtimeClasspath
tasks.test {
    useJUnitPlatform()
    // The IP-06 process-crash test launches a separate JVM and passes the exact test runtime
    // classpath explicitly instead of depending on Gradle Test worker classloader internals.
    doFirst { systemProperty("media.child.classpath", providerTestRuntimeClasspath.asPath) }
}

spotbugs {
    toolVersion.set("4.8.6")
    ignoreFailures.set(false)
    effort.set(com.github.spotbugs.snom.Effort.MAX)
    reportLevel.set(com.github.spotbugs.snom.Confidence.MEDIUM)
    excludeFilter.set(rootProject.file("config/spotbugs/spotbugs-exclude.xml"))
}
