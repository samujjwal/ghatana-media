// Preserve this historical Gradle build identity for source/consumer compatibility.
// The canonical product/domain name is Media; a Gradle root rename requires a
// separately tested coordinate migration.
rootProject.name = "audio-video"

// Direct Gradle-distribution invocations must share the wrapper's host build
// lock. Wrapper-driven builds pass the system property after acquiring the same
// lock, so this holder is needed only when Gradle was launched directly.
if (gradle.parent == null) {
    val configuredLockDir = System.getenv("GHATANA_MEDIA_GRADLE_LOCK_DIR")?.trim()?.takeIf { it.isNotEmpty() }
    val userHome = System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
    val lockDir = java.nio.file.Paths.get(
        configuredLockDir ?: java.io.File(userHome, ".cache/ghatana-media").absolutePath
    )
    if (!lockDir.isAbsolute) {
        throw GradleException("GHATANA_MEDIA_GRADLE_LOCK_DIR must be an absolute path")
    }
    java.nio.file.Files.createDirectories(lockDir)
    val lockFile = lockDir.resolve("integration-tests.lock")
    val wrapperClaimsLock = System.getProperty("ghatana.media.gradle.lockHeld") == "true"
    val lockIsAlreadyHeld = if (wrapperClaimsLock) {
        val probe = try {
            ProcessBuilder("flock", "--exclusive", "--nonblock", lockFile.toString(), "true").start()
        } catch (failure: java.io.IOException) {
            throw GradleException("Could not validate the wrapper's Media Gradle lock", failure)
        }
        probe.waitFor() != 0
    } else {
        false
    }
    if (!lockIsAlreadyHeld) {
        val lockHolder = java.io.File(settingsDir, "scripts/gradle-host-lock.sh")
        if (!lockHolder.canExecute()) {
            throw GradleException("Media Gradle host-lock helper is unavailable")
        }
        val process = try {
            ProcessBuilder(lockHolder.absolutePath, lockFile.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        } catch (failure: java.io.IOException) {
            throw GradleException("Could not start the Media Gradle host lock", failure)
        }
        val ready = try {
            process.inputStream.bufferedReader(Charsets.UTF_8).readLine()
        } catch (failure: java.io.IOException) {
            process.toHandle().descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            throw GradleException("Could not read the Media Gradle lock handshake", failure)
        }
        if (ready != "LOCKED") {
            process.toHandle().descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            throw GradleException("Could not acquire the Media Gradle host lock")
        }
        gradle.buildFinished {
            try {
                process.outputStream.close()
            } catch (_: java.io.IOException) {
                // A dead holder already released or is releasing the OS lock.
            }
            if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                process.toHandle().descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }
}

// Detect build mode
val isStandaloneBuild = gradle.parent == null
val siblingGhatanaRoot = File(rootDir.parentFile, "ghatana")
val monorepoRoot = if (isStandaloneBuild) {
    siblingGhatanaRoot.takeIf { it.isDirectory } ?: rootDir
} else {
    rootDir.parentFile.parentFile
}
val productProjectPrefix = if (isStandaloneBuild) "services:media" else "media"

val mediaDependencyProfile = providers.gradleProperty("ghatana.media.dependencyProfile")
    .orElse("DEV_SOURCE_COMPOSITE")
    .get()
if (mediaDependencyProfile !in setOf(
        "DEV_SOURCE_COMPOSITE",
        "DEV_ARTIFACT_ONLY",
        "RELEASE_ARTIFACT_ONLY"
    )) {
    throw GradleException(
        "Unknown ghatana.media.dependencyProfile '$mediaDependencyProfile'; " +
            "use DEV_SOURCE_COMPOSITE, DEV_ARTIFACT_ONLY, or RELEASE_ARTIFACT_ONLY"
    )
}
val sourceCompositeEnabled = mediaDependencyProfile == "DEV_SOURCE_COMPOSITE"
// These optional Media integration projects are source-bound to Ghatana services
// that are outside the DEV_ARTIFACT_ONLY dependency set. Keep them in the normal
// source-composite build; omit only those projects when validating the installed
// launcher against the pinned Shared, Tools and launcher-support artifacts.
val artifactOnlyExcludedProjectPaths = setOf(
    "adapters/data-cloud-media",
    "adapters/ledger",
    "integration-tests",
    "modules/integration-tests"
)
fun isArtifactOnlyExcludedProject(relativePath: String): Boolean =
    mediaDependencyProfile == "DEV_ARTIFACT_ONLY" && relativePath in artifactOnlyExcludedProjectPaths

val mediaDevArtifactVersions = linkedMapOf<String, String>()
val mediaDevArtifactRepositoryUri = if (mediaDependencyProfile == "DEV_ARTIFACT_ONLY") {
    @Suppress("UNCHECKED_CAST")
    val dependencyProfilePolicy = groovy.json.JsonSlurper()
        .parse(file("config/dependency-profile-policy.json")) as? Map<String, Any?>
        ?: throw GradleException("dependency-profile-policy.json must be a JSON object")
    @Suppress("UNCHECKED_CAST")
    val profiles = dependencyProfilePolicy["profiles"] as? Map<String, Map<String, Any?>>
        ?: throw GradleException("dependency-profile-policy.json must define profiles")
    val artifactProfile = profiles["DEV_ARTIFACT_ONLY"]
        ?: throw GradleException("dependency-profile-policy.json must define DEV_ARTIFACT_ONLY")
    val status = artifactProfile["status"] as? String ?: "missing"
    if (status != "READY") {
        val blockers = (artifactProfile["blockers"] as? List<*>)
            ?.filterIsInstance<String>()
            .orEmpty()
        throw GradleException(
            "DEV_ARTIFACT_ONLY is fail-closed (status=$status): ${blockers.joinToString("; ")}. " +
                "No sibling-source fallback is permitted."
        )
    }

    val repositoryProperty = artifactProfile["repositoryProperty"] as? String
        ?: throw GradleException("DEV_ARTIFACT_ONLY must declare its explicit repository property")
    if (repositoryProperty != "ghatana.media.devMavenRepository") {
        throw GradleException("DEV_ARTIFACT_ONLY repository property must be ghatana.media.devMavenRepository")
    }
    val repositoryValue = providers.gradleProperty(repositoryProperty).orNull
        ?: throw GradleException("DEV_ARTIFACT_ONLY requires -P$repositoryProperty=file:///absolute/path/to/maven")
    val repositoryUri = try {
        java.net.URI(repositoryValue)
    } catch (invalid: IllegalArgumentException) {
        throw GradleException("DEV_ARTIFACT_ONLY repository must be a valid file: URI", invalid)
    }
    if (!repositoryUri.isAbsolute || repositoryUri.scheme != "file" || repositoryUri.rawQuery != null
        || repositoryUri.rawFragment != null || repositoryUri.rawAuthority != null) {
        throw GradleException("DEV_ARTIFACT_ONLY repository must be an absolute local file: URI without query or fragment")
    }
    val repositoryPath = try {
        java.nio.file.Paths.get(repositoryUri).toAbsolutePath().normalize()
    } catch (invalid: IllegalArgumentException) {
        throw GradleException("DEV_ARTIFACT_ONLY repository URI is not a local filesystem path", invalid)
    }
    val repositoryRoot = repositoryPath.toFile().canonicalFile
    if (!repositoryRoot.isDirectory || repositoryRoot.toPath() != repositoryPath) {
        throw GradleException("DEV_ARTIFACT_ONLY repository must be an existing, non-symlink directory: $repositoryPath")
    }

    fun record(value: Any?, label: String): Map<*, *> = value as? Map<*, *>
        ?: throw GradleException("DEV_ARTIFACT_ONLY $label must be an object")
    fun text(value: Map<*, *>, key: String, label: String): String = value[key] as? String
        ?: throw GradleException("DEV_ARTIFACT_ONLY $label.$key must be a string")
    fun sourceRevision(value: Map<*, *>, label: String): String {
        val revision = text(value, "sourceRevision", label)
        if (!revision.matches(Regex("[0-9a-f]{40}"))) {
            throw GradleException("DEV_ARTIFACT_ONLY $label.sourceRevision must be a full lowercase Git SHA-1")
        }
        val version = text(value, "version", label)
        if (!version.endsWith("-dev.$revision")) {
            throw GradleException("DEV_ARTIFACT_ONLY $label.version must end in -dev.<sourceRevision>")
        }
        return revision
    }
    fun sha256(path: java.nio.file.Path): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        java.nio.file.Files.newInputStream(path).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    @Suppress("UNCHECKED_CAST")
    val requiredArtifacts = (artifactProfile["requiredArtifacts"] as? List<*>)
        ?.map { record(it, "requiredArtifacts[]") as Map<String, Any?> }
        ?: throw GradleException("DEV_ARTIFACT_ONLY must declare requiredArtifacts")
    @Suppress("UNCHECKED_CAST")
    val artifactPins = (artifactProfile["artifactPins"] as? List<*>)
        ?.map { record(it, "artifactPins[]") as Map<String, Any?> }
        ?: throw GradleException("DEV_ARTIFACT_ONLY must declare artifactPins")
    val requiredById = requiredArtifacts.associateBy { text(it, "id", "requiredArtifacts[]") }
    val pinsById = artifactPins.associateBy { text(it, "id", "artifactPins[]") }
    val unresolvedArtifactIds = (artifactProfile["unresolvedArtifactIds"] as? List<*>)
        ?.filterIsInstance<String>()
        .orEmpty()
    if (unresolvedArtifactIds.isNotEmpty()) {
        throw GradleException("DEV_ARTIFACT_ONLY is missing required producer artifact(s): ${unresolvedArtifactIds.sorted().joinToString()}")
    }
    if (requiredById.size != requiredArtifacts.size || pinsById.size != artifactPins.size
        || requiredById.keys != pinsById.keys) {
        throw GradleException("DEV_ARTIFACT_ONLY artifact pins must cover each required GAV exactly once")
    }
    mediaDevArtifactVersions.putAll(requiredById.mapValues { (id, value) -> text(value, "version", id) })
    for ((id, required) in requiredById) {
        val pin = pinsById[id] ?: throw GradleException("DEV_ARTIFACT_ONLY is missing artifact pin $id")
        val requiredGroup = text(required, "group", id)
        val requiredName = text(required, "name", id)
        val requiredVersion = text(required, "version", id)
        val requiredRevision = sourceRevision(required, id)
        if (id != "$requiredGroup:$requiredName" || text(pin, "group", id) != requiredGroup
            || text(pin, "name", id) != requiredName || text(pin, "version", id) != requiredVersion
            || sourceRevision(pin, id) != requiredRevision) {
            throw GradleException("DEV_ARTIFACT_ONLY pin $id does not match its required source-derived GAV")
        }
        val groupPath = requiredGroup.split('.').joinToString("/")
        @Suppress("UNCHECKED_CAST")
        val files = (pin["files"] as? Map<String, Map<String, String>>)
            ?: throw GradleException("DEV_ARTIFACT_ONLY pin $id must declare file hashes")
        if (files.keys != setOf("jar", "pom", "module")) {
            throw GradleException("DEV_ARTIFACT_ONLY pin $id must hash its JAR, POM and Gradle module metadata")
        }
        for (extension in listOf("jar", "pom", "module")) {
            val expectedPath = "$groupPath/$requiredName/$requiredVersion/$requiredName-$requiredVersion.$extension"
            val filePin = files[extension] ?: throw GradleException("DEV_ARTIFACT_ONLY pin $id is missing .$extension hash")
            val relativePath = filePin["path"]
                ?: throw GradleException("DEV_ARTIFACT_ONLY pin $id .$extension path is missing")
            val expectedDigest = filePin["sha256"]
                ?: throw GradleException("DEV_ARTIFACT_ONLY pin $id .$extension SHA-256 is missing")
            if (relativePath != expectedPath || !expectedDigest.matches(Regex("[0-9a-f]{64}"))) {
                throw GradleException("DEV_ARTIFACT_ONLY pin $id .$extension path or SHA-256 is malformed")
            }
            val artifactPath = repositoryRoot.toPath().resolve(relativePath).normalize()
            if (!artifactPath.startsWith(repositoryRoot.toPath())) {
                throw GradleException("DEV_ARTIFACT_ONLY pin $id .$extension escapes the repository root")
            }
            var pathCursor = repositoryRoot.toPath()
            for (part in repositoryRoot.toPath().relativize(artifactPath)) {
                pathCursor = pathCursor.resolve(part)
                if (java.nio.file.Files.isSymbolicLink(pathCursor)) {
                    throw GradleException("DEV_ARTIFACT_ONLY pin $id .$extension path contains a symlink")
                }
            }
            if (!java.nio.file.Files.isRegularFile(artifactPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw GradleException("DEV_ARTIFACT_ONLY pinned artifact is missing: $relativePath")
            }
            val actualDigest = sha256(artifactPath)
            if (actualDigest != expectedDigest) {
                throw GradleException("DEV_ARTIFACT_ONLY artifact SHA-256 mismatch: $relativePath")
            }
        }
    }

    fun artifactVersionById(id: String): String = requiredById[id]?.let { text(it, "version", id) }
        ?: throw GradleException("DEV_ARTIFACT_ONLY is missing required artifact $id")
    val sharedVersion = providers.gradleProperty("ghatana.media.dev.shared.version").orNull
        ?: throw GradleException("DEV_ARTIFACT_ONLY requires an artifact-specific Shared version pin")
    if (sharedVersion != artifactVersionById("com.ghatana.platform:core")) {
        throw GradleException("DEV_ARTIFACT_ONLY Shared version property does not match its pinned source-derived GAV")
    }
    val toolsVersion = providers.gradleProperty("ghatana.media.dev.tools.version").orNull
        ?: throw GradleException("DEV_ARTIFACT_ONLY requires an artifact-specific Tools version pin")
    if (toolsVersion != artifactVersionById("com.ghatana.platform:tool-runtime")) {
        throw GradleException("DEV_ARTIFACT_ONLY Tools version property does not match its pinned source-derived GAV")
    }
    val launcherSupportVersion = providers.gradleProperty("ghatana.media.dev.launcherSupport.version").orNull
        ?: throw GradleException("DEV_ARTIFACT_ONLY requires an artifact-specific launcher-support version pin")
    if (launcherSupportVersion != artifactVersionById("com.ghatana:launcher-support")) {
        throw GradleException("DEV_ARTIFACT_ONLY launcher-support version does not match its pinned source-derived GAV")
    }
    val pluginVersion = providers.gradleProperty("ghatana.media.dev.sharedPlugin.version").orNull
        ?: throw GradleException("DEV_ARTIFACT_ONLY requires an artifact-specific Shared convention-plugin version pin")
    if (pluginVersion != artifactVersionById("com.ghatana.build:conventions")) {
        throw GradleException("DEV_ARTIFACT_ONLY convention-plugin version does not match its pinned source-derived GAV")
    }
    repositoryUri.toASCIIString()
} else null

if (mediaDependencyProfile == "DEV_ARTIFACT_ONLY") {
    // Media's own project components share the com.ghatana namespace. Pin only
    // external Ghatana artifacts; never rewrite Media-local project dependencies
    // into missing Maven coordinates.
    val mediaInternalProjectGroups = setOf(
        "com.ghatana.audio-video",
        "com.ghatana.audio.video",
        "com.ghatana.media",
        "com.ghatana.services"
    )
    gradle.beforeProject {
        configurations.configureEach {
            resolutionStrategy.eachDependency {
                val group = requested.group.orEmpty()
                if ((group == "com.ghatana" || group.startsWith("com.ghatana."))
                    && group !in mediaInternalProjectGroups) {
                    val coordinate = "$group:${requested.name}"
                    val pinnedVersion = mediaDevArtifactVersions[coordinate]
                        ?: throw GradleException("DEV_ARTIFACT_ONLY has no source-derived artifact pin for $coordinate")
                    if (requested.version != pinnedVersion) useVersion(pinnedVersion)
                }
            }
        }
    }
}

val mediaCompositeScope = providers.gradleProperty("ghatana.media.compositeScope")
    .map { it.trim().uppercase() }
    .orElse("FULL")
    .get()
if (mediaCompositeScope !in setOf("FOCUSED", "FULL")) {
    throw GradleException(
        "Unknown ghatana.media.compositeScope '$mediaCompositeScope'; use FOCUSED or FULL"
    )
}

val focusedModulesProperty = providers.gradleProperty("ghatana.media.focusedModules").orNull
val focusedModules = focusedModulesProperty
    ?.split(',')
    ?.map { it.trim().lowercase() }
    ?.filter { it.isNotEmpty() }
    ?.toSet()
    .orEmpty()
val focusedModuleBuilds = mapOf(
    // Core modality modules use Shared primitives only. The launcher selector below
    // adds its one required Tool-backed test adapter; unrelated adapters stay FULL-only.
    "stt" to setOf("ghatana-shared"),
    "tts" to setOf("ghatana-shared"),
    "vision" to setOf("ghatana-shared"),
    "multimodal" to setOf("ghatana-shared"),
    "observability" to setOf("ghatana-shared"),
    // Launcher tests compile the agent-tools Media adapter and its canonical
    // Tool API, so keep that exact source build in the focused launcher lane.
    "launcher" to setOf("ghatana-shared", "ghatana-tools"),
    // Runtime integration uses the same exact launcher adapter sources, while
    // staying outside unrelated Ghatana services, Kernel, and Lifecycle graphs.
    "runtime-integration" to setOf("ghatana-shared", "ghatana-tools")
)
val focusedModuleProjectSources = mapOf(
    "launcher" to setOf(":platform:java:launcher-support"),
    "runtime-integration" to setOf(":platform:java:launcher-support")
)
val focusedModuleProjectClosure = mapOf(
    "stt" to setOf(
        ":services:media:modules:speech:stt-service",
        ":services:media:runtime-contracts",
        ":services:media:audio-video-observability",
        ":services:media:libs:common",
        ":services:media:libs:java:common",
        ":services:media:modules:infrastructure:persistence"
    ),
    "tts" to setOf(
        ":services:media:modules:speech:tts-service",
        ":services:media:runtime-contracts",
        ":services:media:audio-video-observability",
        ":services:media:libs:common",
        ":services:media:libs:java:common",
        ":services:media:modules:infrastructure:persistence"
    ),
    "vision" to setOf(
        ":services:media:modules:vision:vision-service",
        ":services:media:runtime-contracts",
        ":services:media:audio-video-observability",
        ":services:media:libs:common",
        ":services:media:libs:java:common",
        ":services:media:modules:infrastructure:persistence"
    ),
    "multimodal" to setOf(
        ":services:media:modules:intelligence:multimodal-service",
        ":services:media:modules:vision:vision-service",
        ":services:media:modules:speech:stt-service",
        ":services:media:runtime-contracts",
        ":services:media:audio-video-observability",
        ":services:media:libs:common",
        ":services:media:libs:java:common",
        ":services:media:modules:infrastructure:persistence"
    ),
    "observability" to setOf(
        ":services:media:audio-video-observability",
        ":services:media:runtime-contracts",
        ":services:media:libs:common",
        ":services:media:libs:java:common"
    ),
    "launcher" to setOf(
        ":services:media:launcher",
        ":services:media:providers:aws-postgresql",
        ":services:media:runtime-contracts",
        ":services:media:audio-video-observability",
        ":services:media:modules:audio-streaming",
        ":services:media:modules:video-streaming",
        ":services:media:modules:speech:stt-service",
        ":services:media:modules:speech:tts-service",
        ":services:media:modules:vision:vision-service",
        ":services:media:modules:intelligence:multimodal-service",
        ":services:media:modules:infrastructure:messaging",
        ":services:media:modules:infrastructure:persistence",
        ":services:media:modules:infrastructure:cache",
        ":services:media:modules:infrastructure:security",
        ":services:media:adapters:agent-tools-media",
        ":services:media:libs:common",
        ":services:media:libs:java:common",
        ":platform:java:launcher-support"
    ),
    "runtime-integration" to setOf(
        ":services:media:integration-tests",
        ":services:media:launcher",
        ":services:media:providers:aws-postgresql",
        ":services:media:runtime-contracts",
        ":services:media:audio-video-observability",
        ":services:media:modules:audio-streaming",
        ":services:media:modules:video-streaming",
        ":services:media:modules:speech:stt-service",
        ":services:media:modules:speech:tts-service",
        ":services:media:modules:vision:vision-service",
        ":services:media:modules:intelligence:multimodal-service",
        ":services:media:modules:infrastructure:messaging",
        ":services:media:modules:infrastructure:persistence",
        ":services:media:modules:infrastructure:cache",
        ":services:media:modules:infrastructure:security",
        ":services:media:adapters:agent-tools-media",
        ":services:media:libs:common",
        ":services:media:libs:java:common",
        ":platform:java:launcher-support"
    )
)
if (mediaCompositeScope == "FOCUSED") {
    if (!sourceCompositeEnabled || !isStandaloneBuild) {
        throw GradleException("FOCUSED requires a standalone DEV_SOURCE_COMPOSITE Media build")
    }
    if (focusedModules.isEmpty()) {
        throw GradleException(
            "FOCUSED requires -Pghatana.media.focusedModules=" +
                "<stt,tts,vision,multimodal,observability,launcher,runtime-integration>; " +
                "these names select a fixed source dependency allowlist, not Gradle task-name parsing"
        )
    }
    val unknownFocusedModules = focusedModules - focusedModuleBuilds.keys
    if (unknownFocusedModules.isNotEmpty()) {
        throw GradleException(
            "Unsupported focused Media module(s): $unknownFocusedModules; " +
                "other adapters and aggregate builds require compositeScope=FULL"
        )
    }
    val allFocusedCoreProjects = focusedModuleProjectClosure.values.flatten().toSet()
    val allowedFocusedCoreProjects = focusedModules
        .flatMap { focusedModuleProjectClosure.getValue(it) }
        .toSet()
    val focusedAggregateTaskPaths = setOf(
        ":services:media:buildMediaJvm",
        ":services:media:buildFull",
        ":services:media:buildAll"
    )
    gradle.taskGraph.whenReady {
        val requestedAggregates = allTasks.map { it.path }.toSet() intersect focusedAggregateTaskPaths
        if (requestedAggregates.isNotEmpty()) {
            throw GradleException(
                "Aggregate task(s) $requestedAggregates require compositeScope=FULL"
            )
        }
        val requestedCoreProjects = allTasks.map { it.project.path }.toSet() intersect allFocusedCoreProjects
        val unexpectedCoreProjects = requestedCoreProjects - allowedFocusedCoreProjects
        if (unexpectedCoreProjects.isNotEmpty()) {
            throw GradleException(
                "FOCUSED source allowlist $focusedModules does not cover selected Media core project(s) " +
                    "$unexpectedCoreProjects; select the matching focusedModules or use compositeScope=FULL"
            )
        }
    }
} else if (focusedModulesProperty != null) {
    throw GradleException("ghatana.media.focusedModules is valid only with compositeScope=FOCUSED")
}

val focusedRequiredBuilds = focusedModules.flatMap { focusedModuleBuilds.getValue(it) }.toSet()
val focusedRequiredProjectSources = focusedModules
    .flatMap { focusedModuleProjectSources[it].orEmpty() }
    .toSet()
val focusedSourceProjectDirectories = mapOf(
    ":platform:java:launcher-support" to File(monorepoRoot, "platform/java/launcher-support")
)
val unknownFocusedProjectSources = focusedRequiredProjectSources - focusedSourceProjectDirectories.keys
if (unknownFocusedProjectSources.isNotEmpty()) {
    throw GradleException("FOCUSED selector references unsupported source project(s): $unknownFocusedProjectSources")
}
if (mediaCompositeScope == "FOCUSED") {
    focusedRequiredProjectSources.forEach { projectPath ->
        val sourceDirectory = focusedSourceProjectDirectories.getValue(projectPath)
        val sourceBuildFile = sequenceOf("build.gradle.kts", "build.gradle")
            .map { File(sourceDirectory, it) }
            .firstOrNull(File::isFile)
        if (!sourceDirectory.isDirectory || sourceBuildFile == null) {
            throw GradleException(
                "FOCUSED selector requires canonical source project $projectPath at $sourceDirectory; " +
                    "published-artifact fallback is forbidden"
            )
        }
    }
}
val requiredSourceBuilds = if (mediaCompositeScope == "FULL") {
    setOf("ghatana-shared", "ghatana-kernel", "ghatana-tools", "ghatana-services")
} else {
    focusedRequiredBuilds
}
val includeLifecycleSource = providers.gradleProperty("ghatana.media.includeLifecycle")
    .map { it.toBooleanStrict() }
    .orElse(false)
    .get()
if (includeLifecycleSource && mediaCompositeScope != "FULL") {
    throw GradleException("Lifecycle source is an optional FULL-scope dependency only")
}

if (isStandaloneBuild && sourceCompositeEnabled && mediaCompositeScope == "FOCUSED"
    && ("launcher" in focusedModules || "runtime-integration" in focusedModules)) {
    val launcherDirectory = File(rootDir, "launcher")
    val launcherBuildFile = sequenceOf("build.gradle.kts", "build.gradle")
        .map { File(launcherDirectory, it) }
        .firstOrNull(File::isFile)
    if (!launcherDirectory.isDirectory || launcherBuildFile == null) {
        throw GradleException(
            "FOCUSED launcher selection requires Media launcher sources at $launcherDirectory"
        )
    }
    val awsProviderDirectory = File(rootDir, "providers/aws-postgresql")
    val awsProviderBuildFile = sequenceOf("build.gradle.kts", "build.gradle")
        .map { File(awsProviderDirectory, it) }
        .firstOrNull(File::isFile)
    if (!awsProviderDirectory.isDirectory || awsProviderBuildFile == null) {
        throw GradleException(
            "FOCUSED launcher selection requires Media aws-postgresql provider sources at $awsProviderDirectory"
        )
    }
}

if (mediaDependencyProfile == "RELEASE_ARTIFACT_ONLY") {
    val lockPath = providers.gradleProperty("ghatana.media.releaseArtifactLock")
        .orElse("config/dependency-admission/release-artifact-lock.json")
        .get()
    val lockFile = file(lockPath)
    if (!lockFile.isFile) {
        throw GradleException(
            "RELEASE_ARTIFACT_ONLY requires an admitted immutable artifact lock at $lockPath"
        )
    }
    @Suppress("UNCHECKED_CAST")
    val lock = groovy.json.JsonSlurper().parse(lockFile) as? Map<String, Any?>
        ?: throw GradleException("RELEASE_ARTIFACT_ONLY artifact lock must be a JSON object")
    if (lock["schemaVersion"] != "media.release-artifact-lock.v1"
        || lock["profile"] != "RELEASE_ARTIFACT_ONLY"
        || lock["status"] != "ADMITTED") {
        throw GradleException(
            "RELEASE_ARTIFACT_ONLY is not admitted: artifact lock status is ${lock["status"] ?: "missing"}"
        )
    }
    @Suppress("UNCHECKED_CAST")
    val policy = groovy.json.JsonSlurper().parse(file("config/dependency-profile-policy.json")) as Map<String, Any?>
    @Suppress("UNCHECKED_CAST")
    val profiles = policy["profiles"] as Map<String, Map<String, Any?>>
    @Suppress("UNCHECKED_CAST")
    val releasePolicy = profiles["RELEASE_ARTIFACT_ONLY"] as Map<String, Any?>
    if (releasePolicy["status"] != "ADMITTED" || releasePolicy["releaseEligible"] != true) {
        throw GradleException("RELEASE_ARTIFACT_ONLY is not enabled by dependency-profile-policy.json")
    }
    @Suppress("UNCHECKED_CAST")
    val requiredIds = (releasePolicy["requiredDependencyIds"] as List<String>).toSet()
    @Suppress("UNCHECKED_CAST")
    val artifacts = lock["artifacts"] as? List<Map<String, Any?>> ?: emptyList()
    val artifactIds = artifacts.mapNotNull { it["dependencyId"] as? String }
    if (artifactIds.toSet() != requiredIds || artifactIds.size != artifactIds.toSet().size) {
        throw GradleException("RELEASE_ARTIFACT_ONLY lock must contain each required dependency exactly once")
    }
    val missingEvidence = artifacts.flatMap { artifact ->
        listOf("owner", "ownerDecisionRef", "coordinates", "version", "artifactSha256", "licenseExpression", "licenseReportRef", "sbomSha256", "installedConsumerTestRef")
            .filter { field -> artifact[field] !is String || (artifact[field] as String).isBlank() }
            .map { field -> "${artifact["dependencyId"] ?: "unknown"}.$field" }
    }
    val nonIsolatedConsumers = artifacts.filter { it["sourceFree"] != true }.map { it["dependencyId"] }
    val invalidDigests = artifacts.filter { artifact ->
        val artifactDigest = artifact["artifactSha256"] as? String
        val sbomDigest = artifact["sbomSha256"] as? String
        artifactDigest?.matches(Regex("sha256:[a-f0-9]{64}")) != true
            || sbomDigest?.matches(Regex("sha256:[a-f0-9]{64}")) != true
            || (artifact["version"] as? String)?.contains("SNAPSHOT") != false
    }.map { it["dependencyId"] }
    if (missingEvidence.isNotEmpty() || nonIsolatedConsumers.isNotEmpty() || invalidDigests.isNotEmpty()) {
        throw GradleException(
            "RELEASE_ARTIFACT_ONLY lock is incomplete; missing fields=$missingEvidence, " +
                "consumers still use source bindings=$nonIsolatedConsumers, invalid artifact/version digests=$invalidDigests"
        )
    }
}
extra["mediaDependencyProfile"] = mediaDependencyProfile
logger.lifecycle("Media dependency profile: $mediaDependencyProfile")
// Standalone builds retain the monorepo project coordinates so existing media
// build files and dependency declarations remain identical in both modes.

// Store context
extra["isStandaloneBuild"] = isStandaloneBuild
extra["monorepoRoot"] = monorepoRoot

fun includeProject(projectPath: String, projectDir: File) {
    include(projectPath)
    project(":$projectPath").projectDir = projectDir
}

// Stable project coordinates: :services:media in a standalone composite,
// :media when included by the canonical monorepo. Parent projects are
// synthetic namespace nodes, not extra runtime implementations.
include(productProjectPrefix)
// The standalone root project already owns rootDir. Use a synthetic
// namespace parent so child paths remain addressable without assigning
// the same directory to two Gradle project identities.
if (isStandaloneBuild) {
    project(":services").projectDir = rootDir.parentFile.parentFile
}
includeProject("$productProjectPrefix:examples", File(rootDir, "examples"))
includeProject("$productProjectPrefix:examples:media-creative-preview", File(rootDir, "examples/media-creative-preview"))
includeProject("$productProjectPrefix:examples:media-storyboard-draft", File(rootDir, "examples/media-storyboard-draft"))
includeProject("$productProjectPrefix:examples:media-reference-guided-draft", File(rootDir, "examples/media-reference-guided-draft"))
project(":$productProjectPrefix").projectDir = rootDir.parentFile
include("$productProjectPrefix:modules")
project(":$productProjectPrefix:modules").projectDir = File(rootDir, "modules")
include("$productProjectPrefix:modules:audio-streaming")
project(":$productProjectPrefix:modules:audio-streaming").projectDir = File(rootDir, "modules/audio-streaming")
include("$productProjectPrefix:modules:speech")
project(":$productProjectPrefix:modules:speech").projectDir = File(rootDir, "modules/speech")
include("$productProjectPrefix:modules:speech:stt-service")
project(":$productProjectPrefix:modules:speech:stt-service").projectDir = File(rootDir, "modules/speech/stt-service")
include("$productProjectPrefix:modules:speech:tts-service")
project(":$productProjectPrefix:modules:speech:tts-service").projectDir = File(rootDir, "modules/speech/tts-service")
include("$productProjectPrefix:modules:vision")
project(":$productProjectPrefix:modules:vision").projectDir = File(rootDir, "modules/vision")
include("$productProjectPrefix:modules:vision:vision-service")
project(":$productProjectPrefix:modules:vision:vision-service").projectDir = File(rootDir, "modules/vision/vision-service")
include("$productProjectPrefix:modules:intelligence")
project(":$productProjectPrefix:modules:intelligence").projectDir = File(rootDir, "modules/intelligence")
include("$productProjectPrefix:api")
project(":$productProjectPrefix:api").projectDir = File(rootDir, "api")
include("$productProjectPrefix:api:grpc-api")
project(":$productProjectPrefix:api:grpc-api").projectDir = File(rootDir, "api/grpc-api")
include("$productProjectPrefix:modules:infrastructure:messaging")
project(":$productProjectPrefix:modules:infrastructure:messaging").projectDir = File(rootDir, "modules/infrastructure/messaging")
include("$productProjectPrefix:modules:infrastructure:persistence")
project(":$productProjectPrefix:modules:infrastructure:persistence").projectDir = File(rootDir, "modules/infrastructure/persistence")
include("$productProjectPrefix:modules:infrastructure:cache")
project(":$productProjectPrefix:modules:infrastructure:cache").projectDir = File(rootDir, "modules/infrastructure/cache")
include("$productProjectPrefix:modules:infrastructure:security")
project(":$productProjectPrefix:modules:infrastructure:security").projectDir = File(rootDir, "modules/infrastructure/security")
include("$productProjectPrefix:libs")
project(":$productProjectPrefix:libs").projectDir = File(rootDir, "libs")
include("$productProjectPrefix:adapters")
project(":$productProjectPrefix:adapters").projectDir = File(rootDir, "adapters")

// Include contracts (needed by domain-models and other libs)
val contractsDir = File(if (isStandaloneBuild) rootDir else monorepoRoot, "contracts")
if (contractsDir.exists()) {
    include("contracts")
    project(":contracts").projectDir = contractsDir

    // Include contract modules
    listOf("proto", "pojos", "mappers", "json-schemas").forEach { name ->
        val contractDir = File(contractsDir, name)
        if (contractDir.exists()) {
            include("contracts:$name")
            project(":contracts:$name").projectDir = contractDir
        }
    }
}

// platform/contracts and platform/java are provided by ghatana-shared composite build

// shared-services are provided by ghatana-shared composite build

// platform/java modules are provided by ghatana-shared composite build

// Include audio-video modules
fileTree("modules") {
    include("**/build.gradle.kts")
    include("**/build.gradle")
}.forEach { buildFile ->
    val projectDir = buildFile.parentFile
    val relativePath = projectDir.relativeTo(rootDir).path
    val projectName = "$productProjectPrefix:${relativePath.replace("/", ":")}"
    if ((mediaCompositeScope == "FULL" || relativePath != "modules/integration-tests")
        && !isArtifactOnlyExcludedProject(relativePath)) {
        includeProject(projectName, projectDir)
    }
}

// Include audio-video libs (including nested java/ subdirectory)
fileTree("libs") {
    include("**/build.gradle.kts")
    include("**/build.gradle")
}.forEach { buildFile ->
    val projectDir = buildFile.parentFile
    val relativePath = projectDir.relativeTo(rootDir).path
    // Handle both libs/xxx and libs/java/xxx patterns
    val projectName = "$productProjectPrefix:${relativePath.replace("/", ":")}"
    includeProject(projectName, projectDir)
}

// General adapter projects have platform-owned source dependencies and belong
// to the full source composite. The focused launcher lane includes only the
// agent-tools adapter needed to compile the launcher's real adapter tests.
if (mediaCompositeScope == "FULL") {
    fileTree("adapters") {
        include("**/build.gradle.kts")
        include("**/build.gradle")
    }.forEach { buildFile ->
        val projectDir = buildFile.parentFile
        val relativePath = projectDir.relativeTo(rootDir).path
        val projectName = "$productProjectPrefix:${relativePath.replace("/", ":")}"
        if (!isArtifactOnlyExcludedProject(relativePath)) {
            includeProject(projectName, projectDir)
        }
    }
} else if (mediaCompositeScope == "FOCUSED"
    && ("launcher" in focusedModules || "runtime-integration" in focusedModules)) {
    val adapterDir = File(rootDir, "adapters/agent-tools-media")
    includeProject("$productProjectPrefix:adapters:agent-tools-media", adapterDir)
}

// Include provider implementations (for example the AWS PostgreSQL provider)
// used by the standalone launcher dependency graph.
include("$productProjectPrefix:providers")
project(":$productProjectPrefix:providers").projectDir = File(rootDir, "providers")
if (mediaCompositeScope == "FULL") {
    fileTree("providers") {
        include("**/build.gradle.kts")
        include("**/build.gradle")
    }.forEach { buildFile ->
        val projectDir = buildFile.parentFile
        val relativePath = projectDir.relativeTo(rootDir).path
        val projectName = "$productProjectPrefix:${relativePath.replace("/", ":")}"
        includeProject(projectName, projectDir)
    }
} else if (mediaCompositeScope == "FOCUSED"
    && ("launcher" in focusedModules || "runtime-integration" in focusedModules)) {
    val providerDir = File(rootDir, "providers/aws-postgresql")
    includeProject("$productProjectPrefix:providers:aws-postgresql", providerDir)
}

// Include top-level audio-video submodules (e.g. audio-video-observability, benchmarks, etc.)
fileTree(rootDir) {
    include("*/build.gradle.kts")
    include("*/build.gradle")
    exclude("modules/**")
    exclude("libs/**")
    exclude("apps/**")
}.forEach { buildFile ->
    val projectDir = buildFile.parentFile
    if (projectDir != rootDir) {
        val relativePath = projectDir.relativeTo(rootDir).path
        val focusedExcludedProjects = setOf("adapters", "launcher", "providers", "integration-tests")
        val selectedFocusedLauncher = relativePath == "launcher"
            && ("launcher" in focusedModules || "runtime-integration" in focusedModules)
        val selectedRuntimeIntegration = relativePath == "integration-tests"
            && "runtime-integration" in focusedModules
        val excludedForFocused = mediaCompositeScope == "FOCUSED"
            && ((relativePath in focusedExcludedProjects
                && !selectedFocusedLauncher && !selectedRuntimeIntegration) ||
                relativePath.startsWith("providers/"))
        if (!excludedForFocused && !isArtifactOnlyExcludedProject(relativePath)) {
            val projectName = "$productProjectPrefix:${relativePath.replace("/", ":")}"
            includeProject(projectName, projectDir)
        }
    }
}

// ============================================================================
// Composite Build — ghatana-shared
// ============================================================================
// In standalone mode, include ghatana-shared as a composite build so that
// shared platform modules and services are available.
val ghatanaSharedPath = File(monorepoRoot.parentFile, "ghatana-shared")
if (isStandaloneBuild && sourceCompositeEnabled && "ghatana-shared" in requiredSourceBuilds) {
    if (!ghatanaSharedPath.isDirectory) {
        throw GradleException(
            "DEV_SOURCE_COMPOSITE requires the canonical ghatana-shared checkout at $ghatanaSharedPath; " +
                "published artifact fallback is forbidden"
        )
    }
    logger.lifecycle("Including ghatana-shared composite build from: $ghatanaSharedPath")
    includeBuild(ghatanaSharedPath) {
        name = "ghatana-shared"
        // Keep Media's declared Maven coordinates while compiling the canonical
        // Shared projects directly from the sibling checkout. These paths and
        // coordinates are verified against ghatana-shared/settings.gradle.kts.
        dependencySubstitution {
            val sharedProjects = mapOf(
                "contracts" to ":platform:contracts",
                "health-contract" to ":platform:java:health-contract",
                "core" to ":platform:java:core",
                "config" to ":platform:java:config",
                "database" to ":platform:java:database",
                "http" to ":platform:java:http",
                "grpc-client" to ":platform:java:grpc-client",
                "observability" to ":platform:java:observability",
                "runtime" to ":platform:java:runtime",
                "security" to ":platform:java:security",
                "audit" to ":platform:java:audit",
                "cache" to ":platform:java:cache",
                "messaging" to ":platform:java:messaging",
                "schema" to ":platform:java:schema",
                "agent-core" to ":platform:java:agent-core",
                "agent-runtime" to ":platform:java:agent-runtime",
                "workflow" to ":platform:java:workflow",
                "platform-bom" to ":platform:java:platform-bom",
                "governance" to ":platform:java:governance",
                "testing" to ":platform:java:testing",
                "testing-activej" to ":platform:java:testing-activej",
                "testing-integration" to ":platform:java:testing-integration"
            )
            sharedProjects.forEach { (artifact, projectPath) ->
                substitute(module("com.ghatana.platform:$artifact"))
                    .using(project(projectPath))
            }
            substitute(module("com.ghatana.shared-services:auth-gateway"))
                .using(project(":shared-services:auth-gateway"))
        }
    }
} else if (isStandaloneBuild && !sourceCompositeEnabled) {
    logger.lifecycle("Using published Shared artifacts; source composite substitution is disabled")
}

// Kernel's published product API currently uses a stable 0.1.0 coordinate,
// unlike the sibling Shared and Tools workspaces which are at SNAPSHOT versions.
val ghatanaKernelPath = providers.gradleProperty("ghatana.kernel.path")
    .map { file(it) }
    .orElse(File(monorepoRoot.parentFile, "ghatana-kernel"))
    .get()
if (isStandaloneBuild && sourceCompositeEnabled && "ghatana-kernel" in requiredSourceBuilds) {
    if (!ghatanaKernelPath.isDirectory) {
        throw GradleException(
            "Selected Media composite scope requires ghatana-kernel source at $ghatanaKernelPath; " +
                "published artifact fallback is forbidden"
        )
    }
    logger.lifecycle("Including ghatana-kernel composite build from: $ghatanaKernelPath")
    includeBuild(ghatanaKernelPath) {
        name = "ghatana-kernel"
        dependencySubstitution {
            substitute(module("com.ghatana.kernel:kernel-product-api"))
                .using(project(":platform-kernel:kernel-product-api"))
        }
    }
} else if (isStandaloneBuild && !sourceCompositeEnabled) {
    logger.lifecycle("Using the published Kernel API; source composite substitution is disabled")
} else if (isStandaloneBuild && mediaCompositeScope == "FOCUSED") {
    logger.lifecycle("Kernel source omitted by the selected FOCUSED dependency allowlist")
}

// ============================================================================
// Composite Build — ghatana-tools
// ============================================================================
// ToolHandler and ToolExecutor are owned by the sibling ghatana-tools
// repository. Standalone media builds must compile against that canonical
// source; no compatibility copies are maintained in this repository.
val ghatanaToolsPath = providers.gradleProperty("ghatana.tools.path")
    .map { file(it) }
    .orElse(File(monorepoRoot.parentFile, "ghatana-tools"))
    .get()
if (isStandaloneBuild && sourceCompositeEnabled && "ghatana-tools" in requiredSourceBuilds) {
    if (!ghatanaToolsPath.isDirectory) {
        throw GradleException(
            "Selected Media composite scope requires ghatana-tools source at $ghatanaToolsPath; " +
                "published artifact fallback is forbidden"
        )
    }
    logger.lifecycle("Including ghatana-tools composite build from: $ghatanaToolsPath")
    includeBuild(ghatanaToolsPath) {
        name = "ghatana-tools"
        dependencySubstitution {
            mapOf(
                "tool-contracts" to ":runtime:java:tool-contracts",
                "tool-runtime-api" to ":runtime:java:tool-runtime-api",
                "tool-runtime" to ":runtime:java:tool-runtime",
                "tool-runtime-approval-jdbc" to ":runtime:java:tool-runtime-approval-jdbc",
                "tool-runtime-persistence-jdbc" to ":runtime:java:tool-runtime-persistence-jdbc",
                "tool-test-support" to ":runtime:java:tool-test-support",
                "tool-transport-http" to ":runtime:java:tool-transport-http",
                "tool-transport-grpc" to ":runtime:java:tool-transport-grpc",
                "tool-transport-mcp" to ":runtime:java:tool-transport-mcp"
            ).forEach { (artifact, projectPath) ->
                substitute(module("com.ghatana.platform:$artifact"))
                    .using(project(projectPath))
            }
        }
    }
} else if (isStandaloneBuild && !sourceCompositeEnabled) {
    logger.lifecycle("Using published Tools artifacts; source composite substitution is disabled")
}

// ============================================================================
// Composite Build — ghatana-lifecycle
// ============================================================================
// Lifecycle is an independent sibling repository (not part of Tools). Media
// currently has no direct Lifecycle dependency; including its source build
// makes Lifecycle projects available to local development without introducing
// a product dependency or changing Lifecycle's published coordinates.
val ghatanaLifecyclePath = providers.gradleProperty("ghatana.lifecycle.path")
    .map { file(it) }
    .orElse(File(monorepoRoot.parentFile, "ghatana-lifecycle"))
    .get()
if (isStandaloneBuild && sourceCompositeEnabled && includeLifecycleSource) {
    if (!ghatanaLifecyclePath.isDirectory) {
        throw GradleException(
            "ghatana.media.includeLifecycle=true requires a source checkout at $ghatanaLifecyclePath"
        )
    }
    logger.lifecycle("Including ghatana-lifecycle composite build from: $ghatanaLifecyclePath")
    includeBuild(ghatanaLifecyclePath) {
        name = "ghatana-lifecycle"
    }
} else if (isStandaloneBuild) {
    logger.lifecycle("Lifecycle source build omitted; Media has no direct Lifecycle project dependency")
}

// Standalone media sources still use a small set of platform/Data Cloud
// project coordinates. Map those coordinates to their canonical monorepo
// sources so configuring the media graph does not silently fall back to
// duplicate or stale compatibility artifacts.
if (isStandaloneBuild && sourceCompositeEnabled && "ghatana-services" in requiredSourceBuilds) {
    val externalProjectPaths = mapOf(
        "platform/java/launcher-support" to File(monorepoRoot, "platform/java/launcher-support"),
        "integration-tests/service-contract-test-utils" to
            File(monorepoRoot, "integration-tests/service-contract-test-utils"),
        "services/event-plane/contracts" to File(monorepoRoot, "services/event-plane/contracts"),
        "services/data-cloud/planes/shared-spi" to
            File(monorepoRoot, "services/data-cloud/planes/shared-spi"),
        "services/data-cloud/planes/intelligence/analytics" to
            File(monorepoRoot, "services/data-cloud/planes/intelligence/analytics"),
        "services/data-cloud/delivery/api" to File(monorepoRoot, "services/data-cloud/delivery/api"),
        "services/ai-inference/delivery/api" to File(monorepoRoot, "services/ai-inference/delivery/api")
    )
    val missingExternalProjects = externalProjectPaths.filterValues { !it.isDirectory }.keys
    if (missingExternalProjects.isNotEmpty()) {
        throw GradleException(
            "FULL DEV_SOURCE_COMPOSITE requires Ghatana source projects under $monorepoRoot; " +
                "missing: $missingExternalProjects. Published-artifact fallback is forbidden"
        )
    }
    include(":platform:java:launcher-support")
    include(":integration-tests:service-contract-test-utils")
    project(":platform").projectDir = File(monorepoRoot, "platform")
    project(":platform:java").projectDir = File(monorepoRoot, "platform/java")
    project(":platform:java:launcher-support").projectDir =
        File(monorepoRoot, "platform/java/launcher-support")

    project(":integration-tests").projectDir = File(monorepoRoot, "integration-tests")
    project(":integration-tests:service-contract-test-utils").projectDir =
        File(monorepoRoot, "integration-tests/service-contract-test-utils")

    val externalProjects = mapOf(
        ":services:event-plane:contracts" to "services/event-plane/contracts",
        ":services:data-cloud:planes:shared-spi" to "services/data-cloud/planes/shared-spi",
        ":services:data-cloud:planes:intelligence:analytics" to
            "services/data-cloud/planes/intelligence/analytics",
        ":services:data-cloud:delivery:api" to "services/data-cloud/delivery/api",
        ":services:ai-inference:delivery:api" to "services/ai-inference/delivery/api"
    )
    externalProjects.keys.forEach(::include)
    project(":services:event-plane").projectDir = File(monorepoRoot, "services/event-plane")
    project(":services:data-cloud").projectDir = File(monorepoRoot, "services/data-cloud")
    project(":services:data-cloud:delivery").projectDir = File(monorepoRoot, "services/data-cloud/delivery")
    project(":services:data-cloud:planes").projectDir = File(monorepoRoot, "services/data-cloud/planes")
    project(":services:data-cloud:planes:intelligence").projectDir =
        File(monorepoRoot, "services/data-cloud/planes/intelligence")
    project(":services:ai-inference").projectDir = File(monorepoRoot, "services/ai-inference")
    project(":services:ai-inference:delivery").projectDir = File(monorepoRoot, "services/ai-inference/delivery")
    externalProjects.forEach { (projectPath, relativePath) ->
        project(projectPath).projectDir = File(monorepoRoot, relativePath)
    }
}

// Focused launcher selectors include only canonical launcher support plus the
// single Tool-backed adapter required to compile the launcher's test sources.
// Keep them independent from the broader Ghatana services source set.
if (isStandaloneBuild && sourceCompositeEnabled && mediaCompositeScope == "FOCUSED") {
    focusedRequiredProjectSources.forEach { projectPath ->
        val sourceDirectory = focusedSourceProjectDirectories.getValue(projectPath)
        include(projectPath)
        when (projectPath) {
            ":platform:java:launcher-support" -> {
                project(":platform").projectDir = File(monorepoRoot, "platform")
                project(":platform:java").projectDir = File(monorepoRoot, "platform/java")
            }
        }
        project(projectPath).projectDir = sourceDirectory
    }
}

// Plugin management - use version catalog from root
pluginManagement {
    repositories {
        val pluginDependencyProfile = gradle.startParameter.projectProperties["ghatana.media.dependencyProfile"]
            ?: "DEV_SOURCE_COMPOSITE"
        if (pluginDependencyProfile == "DEV_ARTIFACT_ONLY") {
            val artifactRepositoryUri = providers.gradleProperty("ghatana.media.devMavenRepository").orNull
                ?: throw GradleException("DEV_ARTIFACT_ONLY requires -Pghatana.media.devMavenRepository=file:///absolute/path/to/maven")
            exclusiveContent {
                forRepository {
                    maven {
                        name = "MediaDevArtifactOnlyConventionPlugins"
                        url = uri(artifactRepositoryUri)
                    }
                }
                filter {
                    includeModule("com.ghatana.build", "conventions")
                }
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
    val sharedBuildLogic = (if (gradle.parent == null) {
        File(rootDir.parentFile, "ghatana-shared/build-logic")
    } else {
        File(rootDir.parentFile.parentFile.parentFile, "ghatana-shared/build-logic")
    }).canonicalFile
    val pluginDependencyProfile = gradle.startParameter.projectProperties["ghatana.media.dependencyProfile"]
        ?: "DEV_SOURCE_COMPOSITE"
    if (pluginDependencyProfile == "DEV_SOURCE_COMPOSITE" && !sharedBuildLogic.isDirectory) {
        throw GradleException(
            "DEV_SOURCE_COMPOSITE requires Shared build logic at $sharedBuildLogic; " +
                "published plugin/artifact fallback is forbidden"
        )
    }
    if (pluginDependencyProfile == "DEV_SOURCE_COMPOSITE") {
        includeBuild(sharedBuildLogic)
    }
    if (pluginDependencyProfile == "DEV_ARTIFACT_ONLY") {
        val pluginVersion = providers.gradleProperty("ghatana.media.dev.sharedPlugin.version").orNull
            ?: throw GradleException("DEV_ARTIFACT_ONLY requires its pinned Shared convention-plugin version")
        resolutionStrategy {
            eachPlugin {
                if (requested.id.id in setOf(
                        "java-module", "java-application", "protobuf-module", "integration-test-profile",
                        "shared-service", "contract-module", "repo-boundary", "development-completion-policy",
                        "root-governance", "jmh-benchmark-diagnostics", "no-product-leak"
                    )) {
                    useModule("com.ghatana.build:conventions:$pluginVersion")
                }
            }
        }
    }
    plugins {
        id("com.google.protobuf").version("0.9.4")
    }
}

// Dependency resolution
dependencyResolutionManagement {
    repositories {
        if (mediaDependencyProfile == "DEV_ARTIFACT_ONLY") {
            val artifactRepositoryUri = mediaDevArtifactRepositoryUri
                ?: throw GradleException("DEV_ARTIFACT_ONLY artifact repository validation did not complete")
            exclusiveContent {
                forRepository {
                    maven {
                        name = "MediaDevArtifactOnlyDependencies"
                        url = uri(artifactRepositoryUri)
                    }
                }
                filter {
                    includeGroupByRegex("com\\.ghatana(\\..*)?")
                }
            }
        }
        mavenCentral()
    }

    // Version catalog auto-discovered from gradle/libs.versions.toml (via symlink)
}
