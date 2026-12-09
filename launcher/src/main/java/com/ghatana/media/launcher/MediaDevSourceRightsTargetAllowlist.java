package com.ghatana.media.launcher;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Root-managed exact target allowlist checked before ServiceLoader can construct or migrate a provider. */
final class MediaDevSourceRightsTargetAllowlist {
    static final String FILE_ENV = "MEDIA_DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_FILE";
    static final String SCHEMA = "media.dev.source-rights-target-allowlist.v1";
    private static final long MAX_FILE_BYTES = 16 * 1024;
    private static final String VERIFIED_TLS_JDBC_QUERY =
            "sslmode=verify-full&sslrootcert=/run/media/ca.crt";
    private static final Set<String> ROOT_KEYS = Set.of("schema", "targets");
    private static final Set<String> TARGET_KEYS = Set.of("environment",
            "postgresHost", "postgresPort", "postgresDatabase", "s3Endpoint", "s3Bucket", "s3Prefix");
    private static final Set<PosixFilePermission> WRITE_PERMISSIONS = Set.of(
            PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE);
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();

    private MediaDevSourceRightsTargetAllowlist() { }

    static void requireExactDevTarget(Map<String, String> environment) {
        String configuredPath = environment.get(FILE_ENV);
        if (configuredPath == null || configuredPath.isBlank() || !configuredPath.equals(configuredPath.strip())) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
        try {
            Path file = Path.of(configuredPath).toAbsolutePath().normalize();
            requireNoSymlinkPath(file);
            requireRootOwnedNotWritable(file.getParent());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) < 1
                    || Files.size(file) > MAX_FILE_BYTES) {
                throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
            }
            requireRootOwnedNotWritable(file);
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            if (!permissions.contains(PosixFilePermission.OWNER_READ)) {
                throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
            }
            Map<String, Object> document = JSON.readValue(Files.readAllBytes(file), new TypeReference<>() { });
            if (!document.keySet().equals(ROOT_KEYS) || !SCHEMA.equals(document.get("schema"))) {
                throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
            }
            Object targetsValue = document.get("targets");
            if (!(targetsValue instanceof List<?> targets) || targets.isEmpty() || targets.size() > 32) {
                throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
            }
            Set<Target> admitted = new HashSet<>();
            for (Object value : targets) admitted.add(parseTarget(value));
            Target active = activeTarget(environment);
            if (!admitted.contains(active)) {
                throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_NOT_ALLOWLISTED");
            }
        } catch (TargetGuardException refusal) {
            throw refusal;
        } catch (IOException | UnsupportedOperationException | SecurityException | IllegalArgumentException invalid) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
    }

    static Target parseTarget(Object raw) {
        if (!(raw instanceof Map<?, ?> value)) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        }
        if (!value.keySet().equals(TARGET_KEYS)) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        }
        if (!"development".equals(string(value.get("environment")))) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        }
        String host = string(value.get("postgresHost"));
        int port = Math.toIntExact(integer(value.get("postgresPort")));
        if (port < 1 || port > 65_535) throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        String database = string(value.get("postgresDatabase"));
        String endpoint = canonicalEndpoint(string(value.get("s3Endpoint")));
        String bucket = string(value.get("s3Bucket"));
        String prefix = normalizePrefix(string(value.get("s3Prefix")));
        return new Target(normalizeHost(host), port, database, endpoint, bucket, prefix);
    }

    static Target activeTarget(Map<String, String> environment) {
        String jdbc = required(environment.get("MEDIA_POSTGRES_JDBC_URL"));
        String prefix = normalizePrefix(environment.getOrDefault("MEDIA_S3_PREFIX", "media-runtime"));
        String bucket = required(environment.get("MEDIA_S3_BUCKET"));
        String endpoint = required(environment.get("MEDIA_S3_ENDPOINT"));
        final URI postgres;
        try {
            if (!jdbc.startsWith("jdbc:") || jdbc.indexOf('#') >= 0)
                throw new IllegalArgumentException("PostgreSQL URL fragment is not admitted by target binding");
            postgres = URI.create(jdbc.substring("jdbc:".length()));
        } catch (RuntimeException malformed) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
        String query = postgres.getRawQuery();
        if (query != null && !VERIFIED_TLS_JDBC_QUERY.equals(query)) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
        if (!"postgresql".equalsIgnoreCase(postgres.getScheme()) || postgres.getHost() == null
                || postgres.getUserInfo() != null || postgres.getPort() < -1
                || postgres.getRawFragment() != null) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
        String path = postgres.getPath();
        if (path == null || path.length() < 2 || path.substring(1).contains("/")) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
        URI s3 = URI.create(endpoint);
        if (s3.getHost() == null || s3.getUserInfo() != null || s3.getRawQuery() != null
                || s3.getRawFragment() != null || !Set.of("http", "https").contains(s3.getScheme().toLowerCase())) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
        return new Target(normalizeHost(postgres.getHost()), postgres.getPort() == -1 ? 5432 : postgres.getPort(),
                path.substring(1), canonicalEndpoint(endpoint), bucket, prefix);
    }

    private static void requireNoSymlinkPath(Path path) {
        Path current = Objects.requireNonNull(path.getRoot(), "allowlist path must be absolute");
        for (Path segment : path) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
    }

    private static void requireRootOwnedNotWritable(Path path) throws IOException {
        for (Path current = path; current != null; current = current.getParent()) {
            if (!"root".equals(Files.getOwner(current, LinkOption.NOFOLLOW_LINKS).getName())) {
                throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
            }
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(current, LinkOption.NOFOLLOW_LINKS);
            if (permissions.stream().anyMatch(WRITE_PERMISSIONS::contains)) {
                throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
            }
        }
    }

    private static String canonicalEndpoint(String value) {
        URI uri = URI.create(value);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        String host = normalizeHost(uri.getHost());
        int port = uri.getPort();
        if (!Set.of("http", "https").contains(scheme) || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || port == 0 || port > 65_535) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        }
        int defaultPort = "https".equals(scheme) ? 443 : 80;
        String authority = port == -1 || port == defaultPort ? host : host + ":" + port;
        String path = uri.getRawPath() == null || "/".equals(uri.getRawPath()) ? "" : uri.normalize().getRawPath();
        return scheme + "://" + authority + path;
    }

    private static String normalizePrefix(String value) {
        String normalized = required(value).replaceAll("^/+|/+$", "");
        if (normalized.isBlank() || normalized.contains("..")) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        }
        return normalized;
    }

    private static String normalizeHost(String value) {
        return required(value).toLowerCase(java.util.Locale.ROOT);
    }

    private static String required(String value) {
        if (value == null || value.isBlank() || !value.equals(value.strip())
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_REQUIRED");
        }
        return value;
    }

    private static String string(Object value) {
        if (!(value instanceof String text)) throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        return required(text);
    }

    private static long integer(Object value) {
        if (!(value instanceof Number number)) throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        try {
            return new java.math.BigDecimal(number.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new TargetGuardException("DEV_SOURCE_RIGHTS_TARGET_ALLOWLIST_INVALID");
        }
    }

    record Target(String postgresHost, int postgresPort, String postgresDatabase,
            String s3Endpoint, String s3Bucket, String s3Prefix) { }

    static final class TargetGuardException extends RuntimeException {
        private final String code;
        TargetGuardException(String code) { super(code); this.code = code; }
        String code() { return code; }
    }
}
