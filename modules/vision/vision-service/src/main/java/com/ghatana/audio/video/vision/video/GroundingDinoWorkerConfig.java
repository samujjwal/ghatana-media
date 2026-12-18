package com.ghatana.audio.video.vision.video;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Server-owned pins for the isolated DEV candidate. No request can supply a mount or image. */
record GroundingDinoWorkerConfig(String profileId, String image, Path appRoot, Path modelRoot, UserPrincipal owner) {
    static final String WORKER = "tools/model-runtimes/vision/grounding_dino_oci_worker.py";
    static final String WORKER_SHA = "24fc09774a9b5236309a2e314d4e5613154128217882a88cdb756a633fd7b99a";
    static final String MODEL_ID = "IDEA-Research/grounding-dino-tiny";
    static final String REVISION = "a2bb814dd30d776dcf7e30523b00659f4f141c71";
    static final String FILE_SET_SHA = "e6e9230ddaa1829b440023e999092a72b4dcca17c502e2f54542e521f100f008";
    static final Set<String> CLASSES = Set.of("table", "dog", "flower", "candle", "lamp", "fork",
            "spoon", "knife", "vase", "guitar", "train", "piano");
    private static final String VISION = "tools/model-runtimes/vision/";
    private static final String MODEL_CONFIG = "config/qualification/grounding-dino-tiny-candidate.v1.json";
    private static final Map<String, String> APP_PINS = Map.of(
            WORKER, WORKER_SHA,
            VISION + "grounding_dino.py", "ace976f48dfcb18d572bfb39278e1c6d34c534bc4012c5855deffb20bd3f7766",
            VISION + "grounding_dino_capped.py", "17d6e450b088dae2593394a760303fcace61e5d3808b2e6e263bbe3d6dd63453",
            VISION + "grounding_dino_sidecar.py", "b1b7cc185ba4dae987e9595479bcb5915bc52f2820705f39ec47f236cda23c7e",
            VISION + "vision_sidecar.py", "d51e10c7be87da800813dd311b9e862f4fe832177788e04a8b339838a8b47c3f",
            MODEL_CONFIG, "ca042ddae92977b2c0af258459f40cf968c19d05ee654127578200fdf4bb7bb0",
            "config/qualification/grounding-dino-capped-query.v1.json",
            "e3221dfa04e97a77ed39fe7557d37b23b1983ef8e3668747fe7bd43f87bd1875");
    private static final String PREFIX = "MEDIA_OCI_BROKER_DINO_";

    static Optional<GroundingDinoWorkerConfig> load(Map<String, String> env, Set<String> images, UserPrincipal owner) {
        try {
            if (!"DEV_ONLY".equals(env.get(PREFIX + "SCOPE"))) return Optional.empty();
            String profile = env.get(PREFIX + "PROFILE_ID");
            String image = env.get(PREFIX + "IMAGE");
            if (profile == null || !profile.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || image == null || !image.matches("sha256:[a-f0-9]{64}") || !images.contains(image)) {
                return Optional.empty();
            }
            Path app = root(Path.of(env.get(PREFIX + "APP_ROOT")), owner);
            Path model = root(Path.of(env.get(PREFIX + "MODEL_ROOT")), owner);
            if (app.startsWith(model) || model.startsWith(app)) return Optional.empty();
            var config = new GroundingDinoWorkerConfig(profile, image, app, model, owner);
            config.verify();
            return Optional.of(config);
        } catch (IOException | RuntimeException invalid) {
            return Optional.empty();
        }
    }

    /** Recheck the protected trees before dispatch. The worker also verifies the model when loading it. */
    void verify() throws IOException {
        verifyTree(appRoot, owner, APP_PINS);
        var json = JsonMapper.builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
        var model = json.readTree(appRoot.resolve(MODEL_CONFIG).toFile());
        if (!MODEL_ID.equals(model.path("modelId").asString()) || !REVISION.equals(model.path("revision").asString())
                || !FILE_SET_SHA.equals(model.path("fileSetSha256").asString()) || !model.path("files").isObject()) {
            throw new IOException("DINO candidate identity mismatch");
        }
        Map<String, String> pins = new HashMap<>();
        model.path("files").properties().forEach(entry -> pins.put(entry.getKey(), entry.getValue().asString()));
        verifyTree(modelRoot, owner, pins);
    }

    private static Path root(Path path, UserPrincipal owner) throws IOException {
        if (owner == null || !path.isAbsolute() || !path.normalize().equals(path)
                || !path.toRealPath().equals(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || path.toString().matches("(?s).*[\\r\\n,].*")) throw new IOException("Invalid DINO root");
        protectedPath(path, owner);
        for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
            UserPrincipal parentOwner = Files.getOwner(parent, LinkOption.NOFOLLOW_LINKS);
            if (!parentOwner.equals(owner) && !"root".equals(parentOwner.getName())) {
                throw new IOException("DINO root has an untrusted ancestor");
            }
            int mode = (Integer) Files.getAttribute(parent, "unix:mode", LinkOption.NOFOLLOW_LINKS);
            if ((mode & 0022) != 0 && !("root".equals(parentOwner.getName()) && (mode & 01000) != 0)) {
                throw new IOException("DINO root has a writable ancestor");
            }
        }
        return path;
    }

    private static void verifyTree(Path root, UserPrincipal owner, Map<String, String> pins) throws IOException {
        root(root, owner);
        Set<String> actual = new java.util.HashSet<>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                protectedPath(path, owner);
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue;
                String relative = root.relativize(path).toString().replace('\\', '/');
                String pin = pins.get(relative);
                if (pin == null || !pin.matches("[a-f0-9]{64}") || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        || !pin.equals(sha256(path))) throw new IOException("DINO file identity mismatch");
                actual.add(relative);
            }
        }
        if (pins.isEmpty() || !actual.equals(pins.keySet())) throw new IOException("DINO file set mismatch");
    }

    private static void protectedPath(Path path, UserPrincipal owner) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(owner)) {
            throw new IOException("DINO path is not broker-owned");
        }
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new IOException("DINO path is writable by another identity");
        }
    }

    static String sha256(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
