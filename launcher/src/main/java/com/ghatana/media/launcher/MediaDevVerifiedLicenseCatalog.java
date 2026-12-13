package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only, server-side catalog of exact licensed assets admitted for DEV_ONLY PROCESSING registration. */
final class MediaDevVerifiedLicenseCatalog {
    static final String FILE_ENV = "MEDIA_DEV_LICENSE_SOURCE_CATALOG_FILE";
    static final String REGISTRAR_SUBJECT_ENV = "MEDIA_DEV_LICENSE_REGISTRAR_SUBJECT";
    static final String REGISTRATION_PERMISSION = "media:source-rights:dev:license-register";
    static final int MAX_FILE_BYTES = 2 * 1024 * 1024;

    private static final Set<String> ROOT_FIELDS = Set.of("schemaVersion", "entries");
    private static final Set<String> ENTRY_REQUIRED_FIELDS = Set.of("id", "catalogVersion",
            "sourceOwner", "publisher", "licenseId", "licenseVersion", "sourceUrl", "upstreamAssetSha256",
            "upstreamFileSha256s", "preparedArtifactSha256", "verificationEvidenceRef",
            "verificationEvidenceSha256", "requiredAttribution", "scope", "allowedProcessingPurposes", "expiresAt");
    private static final Set<String> ENTRY_FIELDS = Set.of("id", "catalogVersion", "tenantId", "workspaceId",
            "sourceOwner", "publisher", "licenseId", "licenseVersion", "sourceUrl", "upstreamAssetSha256",
            "upstreamFileSha256s", "upstreamArchiveSha256", "preparedArtifactSha256", "verificationEvidenceRef",
            "verificationEvidenceSha256", "requiredAttribution", "scope", "allowedProcessingPurposes", "expiresAt");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    /**
     * License conditions this resolver actually knows how to preserve. Licenses with additional or
     * unmodeled clauses (for example NC, ND, or SA variants) stay unavailable until their conditions
     * are represented by this same authoritative rights path.
     */
    private static final Map<String, LicensePolicy> SUPPORTED_LICENSES = Map.of(
            "CC0-1.0", new LicensePolicy(Set.of("1.0"), false),
            "PDM-1.0", new LicensePolicy(Set.of("1.0"), false),
            "CC-BY-3.0", new LicensePolicy(Set.of("3.0", "3.0 Unported"), true),
            "CC-BY-4.0", new LicensePolicy(Set.of("4.0", "4.0 International"), true));
    private static final ObjectMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build();

    private record LicensePolicy(Set<String> versions, boolean attributionRequired) { }

    record Entry(
            String id,
            String catalogVersion,
            String tenantId,
            String workspaceId,
            String sourceOwner,
            String publisher,
            String licenseId,
            String licenseVersion,
            String sourceUrl,
            String upstreamAssetSha256,
            Set<String> upstreamFileSha256s,
            String upstreamArchiveSha256,
            String preparedArtifactSha256,
            String verificationEvidenceRef,
            String verificationEvidenceSha256,
            String requiredAttribution,
            Set<String> allowedProcessingPurposes,
            Instant expiresAt) {
        Entry {
            id = required(id, "id", 128);
            if (!ID.matcher(id).matches()) throw new IllegalArgumentException("catalog entry id is malformed");
            catalogVersion = required(catalogVersion, "catalogVersion", 64);
            tenantId = optionalPin(tenantId, "tenantId", 128);
            workspaceId = optionalPin(workspaceId, "workspaceId", 128);
            sourceOwner = required(sourceOwner, "sourceOwner", 255);
            publisher = required(publisher, "publisher", 255);
            licenseId = required(licenseId, "licenseId", 255);
            licenseVersion = required(licenseVersion, "licenseVersion", 128);
            sourceUrl = required(sourceUrl, "sourceUrl", 2048);
            upstreamAssetSha256 = required(upstreamAssetSha256, "upstreamAssetSha256", 64);
            upstreamFileSha256s = Set.copyOf(Objects.requireNonNull(upstreamFileSha256s, "upstreamFileSha256s"));
            upstreamArchiveSha256 = upstreamArchiveSha256 == null ? "" : upstreamArchiveSha256;
            preparedArtifactSha256 = required(preparedArtifactSha256, "preparedArtifactSha256", 64);
            verificationEvidenceRef = required(verificationEvidenceRef, "verificationEvidenceRef", 512);
            verificationEvidenceSha256 = required(verificationEvidenceSha256, "verificationEvidenceSha256", 64);
            requiredAttribution = requiredAttribution == null ? "" : requiredAttribution;
            allowedProcessingPurposes = Set.copyOf(
                    Objects.requireNonNull(allowedProcessingPurposes, "allowedProcessingPurposes"));
            Objects.requireNonNull(expiresAt, "expiresAt");
        }

        VerifiedLicenseProvenance provenance(String artifactOwnerPrincipalId, String artifactWorkspaceId) {
            return new VerifiedLicenseProvenance(id, catalogVersion, artifactOwnerPrincipalId, artifactWorkspaceId,
                    sourceOwner, publisher, licenseId, licenseVersion, sourceUrl, upstreamAssetSha256,
                    upstreamFileSha256s, upstreamArchiveSha256, preparedArtifactSha256, verificationEvidenceRef,
                    verificationEvidenceSha256, requiredAttribution, allowedProcessingPurposes);
        }
    }

    private final Map<String, Entry> entries;

    private MediaDevVerifiedLicenseCatalog(Map<String, Entry> entries) { this.entries = Map.copyOf(entries); }

    static MediaDevVerifiedLicenseCatalog load(Map<String, String> environment) {
        String configured = environment.get(FILE_ENV);
        if (configured == null || configured.isBlank()) return new MediaDevVerifiedLicenseCatalog(Map.of());
        if (!configured.equals(configured.strip())) throw new IllegalArgumentException(FILE_ENV + " is malformed");
        Path file = Path.of(configured);
        if (!file.isAbsolute() || Files.isSymbolicLink(file)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(FILE_ENV + " must name a mounted regular file");
        }
        try {
            long size = Files.size(file);
            if (size < 2 || size > MAX_FILE_BYTES) throw new IllegalArgumentException("license catalog size is invalid");
            byte[] json = Files.readAllBytes(file);
            if (json.length != size) throw new IllegalArgumentException("license catalog changed while being read");
            Map<String, Object> root = MAPPER.readValue(json, new TypeReference<>() { });
            requireExactFields(root, ROOT_FIELDS, "catalog");
            if (!(root.get("schemaVersion") instanceof Number version) || version.intValue() != 1
                    || version.doubleValue() != 1.0) {
                throw new IllegalArgumentException("license catalog schemaVersion must be 1");
            }
            if (!(root.get("entries") instanceof List<?> rows) || rows.size() > 4096) {
                throw new IllegalArgumentException("license catalog entries must be a bounded list");
            }
            Map<String, Entry> entries = new LinkedHashMap<>();
            for (Object row : rows) {
                if (!(row instanceof Map<?, ?> raw)) throw new IllegalArgumentException("license catalog entry must be an object");
                Map<String, Object> value = stringMap(raw);
                if (!ENTRY_FIELDS.containsAll(value.keySet()) || !value.keySet().containsAll(ENTRY_REQUIRED_FIELDS)) {
                    throw new IllegalArgumentException("license catalog entry has missing or unknown fields");
                }
                Entry entry = parseEntry(value);
                if (entries.putIfAbsent(entry.id(), entry) != null) {
                    throw new IllegalArgumentException("license catalog entry ids must be unique");
                }
            }
            return new MediaDevVerifiedLicenseCatalog(entries);
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof IllegalArgumentException invalid) throw invalid;
            throw new IllegalArgumentException("license catalog could not be loaded", failure);
        }
    }

    Entry entry(String id) { return entries.get(id); }

    boolean ready() { return !entries.isEmpty(); }

    private static Entry parseEntry(Map<String, Object> value) {
        if (!"PROCESSING".equals(value.get("scope"))) {
            throw new IllegalArgumentException("verified-license catalog entries must grant PROCESSING only");
        }
        String licenseId = string(value, "licenseId");
        String licenseVersion = string(value, "licenseVersion");
        LicensePolicy licensePolicy = SUPPORTED_LICENSES.get(licenseId);
        if (licensePolicy == null || !licensePolicy.versions().contains(licenseVersion)) {
            throw new IllegalArgumentException("license identifier and version are not supported by the resolver");
        }
        String requiredAttribution = optionalString(value, "requiredAttribution");
        if (licensePolicy.attributionRequired() && requiredAttribution.isBlank()) {
            throw new IllegalArgumentException("this verified-license catalog entry requires attribution");
        }
        Entry entry = new Entry(string(value, "id"), string(value, "catalogVersion"), optionalString(value, "tenantId"),
                optionalString(value, "workspaceId"), string(value, "sourceOwner"), string(value, "publisher"),
                licenseId, licenseVersion, string(value, "sourceUrl"),
                string(value, "upstreamAssetSha256"), stringSet(value, "upstreamFileSha256s"),
                optionalString(value, "upstreamArchiveSha256"), string(value, "preparedArtifactSha256"),
                string(value, "verificationEvidenceRef"), string(value, "verificationEvidenceSha256"),
                requiredAttribution, stringSet(value, "allowedProcessingPurposes"),
                // PostgreSQL timestamps have microsecond precision. Floor the catalog bound before
                // persistence so an exact replay compares identically and can never extend a grant.
                Instant.parse(string(value, "expiresAt")).truncatedTo(ChronoUnit.MICROS));
        // Reuse the contract validators once at startup. The owner placeholder is never persisted.
        entry.provenance("catalog-validation-only",
                entry.workspaceId().isEmpty() ? "catalog-validation-workspace" : entry.workspaceId());
        return entry;
    }

    private static Set<String> stringSet(Map<String, Object> map, String field) {
        Object raw = map.get(field);
        if (!(raw instanceof List<?> values) || values.isEmpty()) {
            throw new IllegalArgumentException(field + " must be a non-empty list");
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Object value : values) {
            if (!(value instanceof String text) || !out.add(text)) {
                throw new IllegalArgumentException(field + " must contain unique strings");
            }
        }
        return Set.copyOf(out);
    }

    private static String string(Map<String, Object> map, String field) {
        Object value = map.get(field);
        if (!(value instanceof String text)) throw new IllegalArgumentException(field + " must be a string");
        return text;
    }

    private static String optionalString(Map<String, Object> map, String field) {
        Object value = map.get(field);
        if (value == null) return "";
        if (!(value instanceof String text)) throw new IllegalArgumentException(field + " must be a string");
        return text;
    }

    private static String optionalPin(String value, String field, int max) {
        if (value == null || value.isEmpty()) return "";
        return required(value, field, max);
    }

    private static Map<String, Object> stringMap(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> item : map.entrySet()) {
            if (!(item.getKey() instanceof String key)) throw new IllegalArgumentException("catalog keys must be strings");
            out.put(key, item.getValue());
        }
        return out;
    }

    private static void requireExactFields(Map<String, ?> map, Set<String> expected, String field) {
        if (!map.keySet().equals(expected)) throw new IllegalArgumentException(field + " has missing or unknown fields");
    }

    private static String required(String value, String field, int max) {
        Objects.requireNonNull(value, field);
        if (value.isBlank() || !value.equals(value.strip()) || value.length() > max
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " is malformed");
        }
        return value;
    }
}
