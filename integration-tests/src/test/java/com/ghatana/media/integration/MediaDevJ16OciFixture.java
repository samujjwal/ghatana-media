package com.ghatana.media.integration;

import com.ghatana.media.production.rendering.ProtectedRecorderToolchain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Optional isolated launcher for J16 when protected recorder tools exist in a local OCI image. */
final class MediaDevJ16OciFixture {
    private static final String IMAGE = System.getenv("MEDIA_DEV_J16_RECORDER_IMAGE");
    private static final String ENCODER = "/opt/media-recorder/ffmpeg";
    private static final String PROBE = "/opt/media-recorder/ffprobe";
    private static final String ENCODER_PIN = System.getenv("MEDIA_DEV_J16_RECORDER_FFMPEG_SHA256");
    private static final String PROBE_PIN = System.getenv("MEDIA_DEV_J16_RECORDER_FFPROBE_SHA256");

    private MediaDevJ16OciFixture() { }

    static boolean enabled() { return IMAGE != null && !IMAGE.isBlank(); }

    private static void validate() {
        if (!enabled() || !IMAGE.matches("sha256:[a-f0-9]{64}") || ENCODER_PIN == null || PROBE_PIN == null
                || !ENCODER_PIN.matches("[a-f0-9]{64}") || !PROBE_PIN.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("J16 OCI image and both recorder digests must be pinned");
        }
    }

    /** Runs the production proof inside the same non-root, read-only image before any inference. */
    static void prove() throws Exception {
        validate();
        String cp = System.getProperty("media.child.classpath", "");
        if (cp.isBlank()) throw new IllegalStateException("J16 child classpath is missing");
        Path tests = Path.of(MediaDevJ16OciFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var command = base("none");
        mountClasspath(command, cp, List.of(tests));
        command.addAll(List.of("--env", "J16_ENCODER_PIN=" + ENCODER_PIN, "--env", "J16_PROBE_PIN=" + PROBE_PIN,
                "--entrypoint", "/opt/java/openjdk/bin/java", IMAGE, "-cp", tests + java.io.File.pathSeparator + cp,
                Probe.class.getName()));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IOException("J16 OCI proof timed out"); }
        if (p.exitValue() != 0) throw new IOException("J16 OCI protected recorder proof failed: "
                + new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            if (args.length > 0 && args[0].equals("speech")) {
                var provider = com.ghatana.tts.local.LocalKokoroTtsProvider.fromEnvironment(System.getenv());
                if (!provider.ready()) {
                    var install = provider.install();
                    String python = System.getenv("MEDIA_KOKORO_PYTHON");
                    String script = System.getenv("MEDIA_KOKORO_SCRIPT");
                    throw new IllegalStateException("Kokoro unavailable: " + install.state() + " " + install.detail()
                            + "; pythonExecutable=" + (python != null && Files.isExecutable(Path.of(python)))
                            + "; scriptRegular=" + (script != null && Files.isRegularFile(Path.of(script))));
                }
                Process g2p = new ProcessBuilder(System.getenv("MEDIA_KOKORO_PYTHON"), "-I", "-c",
                        "from misaki import espeak; espeak.EspeakG2P(language='es')")
                        .redirectErrorStream(true).start();
                if (!g2p.waitFor(30, TimeUnit.SECONDS)) {
                    g2p.destroyForcibly();
                    throw new IOException("Spanish phonemizer preflight timed out");
                }
                if (g2p.exitValue() != 0) throw new IOException("Spanish phonemizer preflight failed: "
                        + new String(g2p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                return;
            }
            ProtectedRecorderToolchain.prove(Path.of(ENCODER), Path.of(PROBE),
                    System.getenv("J16_ENCODER_PIN"), System.getenv("J16_PROBE_PIN"));
        }
    }

    /** Verifies the installed speech provider in the same read-only mounts before running model inference. */
    static void proveSpeech(Path repo, Path models) throws Exception {
        Path services = Files.createTempDirectory(repo.resolve("integration-tests/build"), "j16-speech-probe-");
        Path log = services.resolve("probe.log");
        Path unused = services.resolve("unused");
        Files.writeString(unused, "unused");
        try {
            var env = new java.util.HashMap<>(MediaDevVoiceJourneySupport.kokoroEnvironment(models));
            env.put("MEDIA_KOKORO_WORKER", "true");
            env.put("MEDIA_DEV_LICENSE_EVIDENCE_ROOT", repo.toString());
            env.put("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE", unused.toString());
            env.put("MEDIA_DEV_RENDER_FFMPEG", System.getenv("MEDIA_DEV_RENDER_FFMPEG"));
            env.put("MEDIA_DEV_RENDER_FFPROBE", System.getenv("MEDIA_DEV_RENDER_FFPROBE"));
            String tests = Path.of(MediaDevJ16OciFixture.class.getProtectionDomain().getCodeSource()
                    .getLocation().toURI()).toString();
            String cp = tests + java.io.File.pathSeparator + System.getProperty("media.child.classpath", "");
            Process p = start("media-j16-speech-probe-" + java.util.UUID.randomUUID(), cp, env, services, log,
                    Probe.class.getName(), "speech");
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("J16 OCI speech preflight timed out");
            }
            if (p.exitValue() != 0) throw new IOException("J16 OCI speech preflight failed: " + Files.readString(log));
        } finally {
            Files.deleteIfExists(log);
            Files.deleteIfExists(unused);
            Files.deleteIfExists(services);
        }
    }

    static void configure(Map<String, String> env) {
        validate();
        env.put("MEDIA_DEV_RECORDER_FFMPEG", ENCODER);
        env.put("MEDIA_DEV_RECORDER_FFPROBE", PROBE);
        env.put("MEDIA_DEV_RECORDER_FFMPEG_SHA256", ENCODER_PIN);
        env.put("MEDIA_DEV_RECORDER_FFPROBE_SHA256", PROBE_PIN);
    }

    static Process start(String name, String cp, Map<String, String> env, Path services, Path log) throws Exception {
        return start(name, cp, env, services, log, "com.ghatana.media.launcher.MediaLauncher");
    }

    private static Process start(String name, String cp, Map<String, String> env, Path services, Path log,
                                 String mainClass, String... args) throws Exception {
        validate();
        Path repo = Path.of(env.get("MEDIA_DEV_LICENSE_EVIDENCE_ROOT")).toAbsolutePath().normalize();
        Path models = Path.of(env.get("MEDIA_LOCAL_MODEL_ROOT")).toAbsolutePath().normalize();
        Path interpreter = Path.of(env.get("MEDIA_KOKORO_PYTHON")).toAbsolutePath().normalize();
        // Preserve the symlink target's spelling when mounting. UV may use an unversioned
        // directory alias, whose absolute path must also exist inside the container.
        Path target = Files.isSymbolicLink(interpreter)
                ? interpreter.getParent().resolve(Files.readSymbolicLink(interpreter)).normalize() : interpreter;
        Path python = target.getParent().getParent();
        var command = base("host");
        command.addAll(List.of("--name", name, "--workdir", repo.toString()));
        var roots = new ArrayList<>(List.of(repo, models.resolve("models"), models.resolve("runtimes/kokoro-venv"),
                models.resolve("runtimes/whisper.cpp-src"), python, services, Path.of("/usr/lib/x86_64-linux-gnu"),
                Path.of(env.get("MEDIA_DEV_RENDER_FFMPEG")), Path.of(env.get("MEDIA_DEV_RENDER_FFPROBE")),
                Path.of(env.get("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE"))));
        mountClasspath(command, cp, roots);
        mount(command, Path.of("/usr/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2"), "/lib64/ld-linux-x86-64.so.2");
        for (String key : env.keySet()) command.addAll(List.of("--env", key));
        command.addAll(List.of("--entrypoint", "/opt/java/openjdk/bin/java", IMAGE, "-Xmx2g", "-cp", cp, mainClass));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        builder.environment().putAll(env);
        return builder.start();
    }

    private static List<String> base(String network) throws IOException {
        long uid = ((Number) Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid")).longValue();
        long gid = ((Number) Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:gid")).longValue();
        if (uid == 0) throw new IllegalStateException("J16 OCI proof requires a non-root test user");
        // The Spanish phonemizer loads a private copy of libespeak-ng from its temporary directory.
        return new ArrayList<>(List.of("docker", "run", "--rm", "--pull=never", "--network", network,
                "--read-only", "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=2g", "--cap-drop=ALL",
                "--security-opt=no-new-privileges", "--user", uid + ":" + gid));
    }

    private static void mountClasspath(List<String> command, String cp, List<Path> roots) throws IOException {
        var paths = new LinkedHashSet<Path>();
        for (Path root : roots) paths.add(root.toAbsolutePath().normalize());
        for (String entry : cp.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            if (!entry.isBlank()) paths.add(Path.of(entry).toAbsolutePath().normalize());
        }
        var mounted = new ArrayList<Path>();
        for (Path path : paths.stream().sorted(java.util.Comparator.comparingInt(Path::getNameCount)).toList()) {
            if (!Files.exists(path) || mounted.stream().anyMatch(path::startsWith)) continue;
            mount(command, path, path.toString());
            mounted.add(path);
        }
    }

    private static void mount(List<String> command, Path source, String destination) throws IOException {
        if (source.toString().contains(",") || destination.contains(",")) throw new IOException("invalid J16 mount path");
        command.addAll(List.of("--mount", "type=bind,src=" + source.toRealPath() + ",dst=" + destination + ",readonly"));
    }

    static void stop(String name, Process launcher) throws Exception {
        Process stop = new ProcessBuilder("docker", "stop", "--time", "10", name).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!stop.waitFor(20, TimeUnit.SECONDS)) stop.destroyForcibly();
        if (!launcher.waitFor(15, TimeUnit.SECONDS)) {
            launcher.destroyForcibly();
            throw new IOException("J16 OCI launcher did not stop");
        }
    }

    static List<ProcessHandle> workers(String name) {
        try {
            Process top = new ProcessBuilder("docker", "top", name, "-eo", "pid,args").redirectErrorStream(true).start();
            String output = new String(top.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            if (!top.waitFor(5, TimeUnit.SECONDS) || top.exitValue() != 0) return List.of();
            return output.lines().filter(line -> line.contains("kokoro_worker.py"))
                    .map(line -> line.strip().split("\\s+", 2)[0]).filter(pid -> pid.matches("[0-9]+"))
                    .map(Long::parseLong).map(ProcessHandle::of).flatMap(java.util.Optional::stream).toList();
        } catch (Exception unavailable) { return List.of(); }
    }
}
