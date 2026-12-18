package com.ghatana.media.integration;

import com.ghatana.media.production.rendering.ProtectedRecorderToolchain;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Optional isolated launcher for J16 when protected recorder tools exist in a local OCI image. */
final class MediaDevJ16OciFixture {
    private static final String IMAGE = System.getenv("MEDIA_DEV_J16_RECORDER_IMAGE");
    private static final String ENCODER = "/opt/media-recorder/ffmpeg";
    private static final String PROBE = "/opt/media-recorder/ffprobe";
    private static final String ENCODER_PIN = System.getenv("MEDIA_DEV_J16_RECORDER_FFMPEG_SHA256");
    private static final String PROBE_PIN = System.getenv("MEDIA_DEV_J16_RECORDER_FFPROBE_SHA256");
    private static boolean recorderProven;

    private MediaDevJ16OciFixture() { }

    static boolean enabled() { return IMAGE != null && !IMAGE.isBlank(); }

    private static boolean bridge() { return "true".equals(System.getenv("MEDIA_DEV_J16_RECORDER_BRIDGE")); }

    /** Loopback-only TCP relays for Docker Desktop hosts without host networking. */
    public static final class BridgeLauncher {
        public static void main(String[] args) throws Exception {
            InetAddress gateway = InetAddress.getByName("host.docker.internal");
            var ports = new java.util.HashSet<Integer>();
            for (String key : List.of("MEDIA_POSTGRES_JDBC_URL", "MEDIA_PROJECT_TIMELINE_POSTGRES_JDBC_URL",
                    "MEDIA_S3_ENDPOINT", "MEDIA_OIDC_ISSUER", "MEDIA_OIDC_JWKS_URI", "AUTH_GATEWAY_URL",
                    "MEDIA_DEV_LICENSE_REGISTRAR_TOKEN_URL", "MEDIA_LOCAL_VISION_SIDECAR_URL")) {
                String value = System.getenv(key);
                if (value == null || value.isBlank()) continue;
                URI uri = URI.create(value.startsWith("jdbc:") ? value.substring(5) : value);
                if (!Set.of("localhost", "127.0.0.1").contains(uri.getHost()) || uri.getPort() < 1) {
                    throw new IOException("J16 bridge requires a loopback endpoint for " + key);
                }
                ports.add(uri.getPort());
            }
            for (int port : ports) {
                ServerSocket listener = new ServerSocket();
                listener.bind(new InetSocketAddress("127.0.0.1", port));
                Thread.ofVirtual().start(() -> {
                    try (listener) {
                        while (!listener.isClosed()) {
                            Socket incoming = listener.accept();
                            Thread.ofVirtual().start(() -> relay(incoming, gateway, port));
                        }
                    } catch (IOException failure) {
                        throw new IllegalStateException("J16 loopback relay stopped", failure);
                    }
                });
            }
            com.ghatana.media.launcher.MediaLauncher.main(args);
        }

        private static void relay(Socket incoming, InetAddress gateway, int port) {
            try (incoming; Socket outgoing = new Socket()) {
                outgoing.connect(new InetSocketAddress(gateway, port), 5000);
                Thread upstream = Thread.ofVirtual().start(() -> copy(incoming, outgoing));
                copy(outgoing, incoming);
                upstream.join();
            } catch (IOException ignored) {
                // A failed connection is surfaced to the actual client by the closed socket.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private static void copy(Socket source, Socket destination) {
            try {
                source.getInputStream().transferTo(destination.getOutputStream());
                destination.shutdownOutput();
            } catch (IOException ignored) { }
        }
    }

    private static void validate() {
        if (!enabled() || !IMAGE.matches("sha256:[a-f0-9]{64}") || ENCODER_PIN == null || PROBE_PIN == null
                || !ENCODER_PIN.matches("[a-f0-9]{64}") || !PROBE_PIN.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("J16 OCI image and both recorder digests must be pinned");
        }
    }

    /** Runs the production proof inside the same non-root, read-only image before any inference. */
    static synchronized void prove() throws Exception {
        validate();
        // The image ID and both pins are immutable for this test JVM.
        if (recorderProven) return;
        String cp = System.getProperty("media.child.classpath", "");
        if (cp.isBlank()) throw new IllegalStateException("J16 child classpath is missing");
        Path tests = Path.of(MediaDevJ16OciFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var command = base("none");
        String name = "media-j16-proof-" + java.util.UUID.randomUUID();
        command.addAll(List.of("--name", name));
        mountClasspath(command, cp, List.of(tests));
        command.addAll(List.of("--env", "J16_ENCODER_PIN=" + ENCODER_PIN, "--env", "J16_PROBE_PIN=" + PROBE_PIN,
                "--entrypoint", "/opt/java/openjdk/bin/java", IMAGE, "-cp", tests + java.io.File.pathSeparator + cp,
                Probe.class.getName()));
        Path log = Files.createTempFile("media-j16-proof-", ".log");
        Process p = null;
        try {
            p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            if (!p.waitFor(180, TimeUnit.SECONDS)) throw new IOException("J16 OCI proof timed out: " + Files.readString(log));
            if (p.exitValue() != 0) throw new IOException("J16 OCI protected recorder proof failed: " + Files.readString(log));
            recorderProven = true;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
                p.waitFor(15, TimeUnit.SECONDS);
                Process cleanup = new ProcessBuilder("docker", "rm", "--force", name)
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (!cleanup.waitFor(20, TimeUnit.SECONDS)) cleanup.destroyForcibly();
            }
            Files.deleteIfExists(log);
        }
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
            proveTempo();
        }

        /** Exercise the exact WAV/atempo operation before loading the large models. */
        private static void proveTempo() throws Exception {
            Path work = Files.createTempDirectory("j16-tempo-probe-");
            try {
                Path input = work.resolve("input.wav"), output = work.resolve("output.wav"), log = work.resolve("ffmpeg.log");
                int samples = 24_000;
                var wav = java.nio.ByteBuffer.allocate(44 + samples * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                wav.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + samples * 2);
                wav.put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16);
                wav.putShort((short) 1).putShort((short) 1).putInt(24_000).putInt(48_000);
                wav.putShort((short) 2).putShort((short) 16);
                wav.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(samples * 2);
                for (int i = 0; i < samples; i++) wav.putShort((short) (8_000 * Math.sin(i * Math.PI / 24)));
                Files.write(input, wav.array());
                Process process = new ProcessBuilder(ENCODER, "-nostdin", "-v", "error", "-i", input.toString(),
                        "-filter:a", "atempo=1.2000", "-ar", "24000", "-ac", "1", "-c:a", "pcm_s16le",
                        "-f", "wav", "-y", output.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(10, TimeUnit.SECONDS);
                    throw new IOException("J16 protected tempo probe timed out");
                }
                if (process.exitValue() != 0 || !Files.isRegularFile(output)
                        || Files.size(output) <= 44 || Files.size(output) >= Files.size(input)) {
                    throw new IOException("J16 protected recorder cannot produce tempo-adjusted WAV");
                }
            } finally {
                MediaDevLiveFixtures.deleteTree(work);
            }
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
            configure(env);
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
            MediaDevLiveFixtures.deleteTree(services);
        }
    }

    static void configure(Map<String, String> env) {
        validate();
        env.put("MEDIA_DEV_RECORDER_FFMPEG", ENCODER);
        env.put("MEDIA_DEV_RECORDER_FFPROBE", PROBE);
        env.put("MEDIA_DEV_RENDER_FFMPEG", ENCODER);
        env.put("MEDIA_DEV_RENDER_FFPROBE", PROBE);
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
        Path nativeLibraries = services.resolve("native-libs");
        if (!Files.isRegularFile(nativeLibraries.resolve(".complete"))) {
            Path venv = interpreter.getParent().getParent();
            var stage = new ArrayList<>(List.of("python3", repo.resolve("scripts/qualification/stage-j16-oci-libraries.py").toString(),
                    nativeLibraries.toString(), interpreter.toString(), venv.toString()));
            String whisper = env.get("MEDIA_WHISPER_CPP_BIN");
            if (whisper != null && Files.isRegularFile(Path.of(whisper))) stage.add(whisper);
            Process process = new ProcessBuilder(stage).redirectErrorStream(true).start();
            if (!process.waitFor(180, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("J16 native library staging timed out");
            }
            if (process.exitValue() != 0) throw new IOException("J16 native library staging failed: "
                    + new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
        boolean bridgeLauncher = bridge() && mainClass.equals("com.ghatana.media.launcher.MediaLauncher");
        Path tests = Path.of(MediaDevJ16OciFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        cp = tests + java.io.File.pathSeparator + cp;
        var command = base(bridgeLauncher ? "bridge" : "host");
        command.addAll(List.of("--name", name, "--workdir", repo.toString()));
        if (bridgeLauncher) {
            String port = env.get("MEDIA_HTTP_PORT");
            if (port == null || !port.matches("[0-9]{1,5}")) throw new IOException("J16 launcher port is missing");
            command.addAll(List.of("--publish", "127.0.0.1:" + port + ":" + port));
        }
        var roots = new ArrayList<>(List.of(repo, models.resolve("models"),
                models.resolve("runtimes/kokoro-venv").toRealPath(),
                models.resolve("runtimes/whisper.cpp-src").toRealPath(), python, services,
                Path.of(env.get("MEDIA_DEV_RENDER_FFMPEG")), Path.of(env.get("MEDIA_DEV_RENDER_FFPROBE")),
                Path.of(env.get("MEDIA_DEV_LICENSE_REGISTRAR_CLIENT_SECRET_FILE"))));
        if (env.containsKey("MEDIA_WHISPER_MODEL_ROOT")) {
            roots.add(Path.of(env.get("MEDIA_WHISPER_MODEL_ROOT")).toAbsolutePath().normalize());
        }
        if (env.containsKey("MEDIA_LOCAL_VISION_MODELS_ROOT")) {
            roots.add(Path.of(env.get("MEDIA_LOCAL_VISION_MODELS_ROOT")).toRealPath());
        }
        mountClasspath(command, cp, roots);
        mount(command, nativeLibraries, "/usr/lib/x86_64-linux-gnu");
        mount(command, nativeLibraries.resolve("ld-linux-x86-64.so.2"), "/lib64/ld-linux-x86-64.so.2");
        var childEnv = new java.util.HashMap<>(env);
        for (String key : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) childEnv.remove(key);
        for (String key : childEnv.keySet()) command.addAll(List.of("--env", key));
        command.addAll(List.of("--entrypoint", "/opt/java/openjdk/bin/java", IMAGE));
        if (mainClass.equals("com.ghatana.media.launcher.MediaLauncher")) {
            Path options = services.resolve("launcher-private.jvmargs");
            if (!Files.isRegularFile(options)) throw new IOException("J16 private JVM options are unavailable");
            command.add("@" + options);
        }
        command.addAll(List.of("-Xmx2g", "-cp", cp, bridgeLauncher ? BridgeLauncher.class.getName() : mainClass));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        builder.environment().putAll(childEnv);
        for (String key : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) builder.environment().remove(key);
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

}
