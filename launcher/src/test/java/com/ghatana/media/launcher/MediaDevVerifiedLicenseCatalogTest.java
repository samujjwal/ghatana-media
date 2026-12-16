package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts;
import com.ghatana.media.runtime.MediaSourceRightsAdministration.OperationPurposePair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaDevVerifiedLicenseCatalogTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> J18_PURPOSES = Set.of(
            MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE,
            MediaDevRightsRuntime.J18_CANONICAL_RENDER_PURPOSE);
    @TempDir Path tempDir;

    @Test
    void missingCatalogLeavesHumanRightsRoutesAvailableButDisablesLicenseRegistration() {
        assertThat(MediaDevVerifiedLicenseCatalog.load(Map.of()).ready()).isFalse();
    }

    @Test
    void currentSourceCatalogEvidenceMatchesExactRepositoryFiles() {
        Path repository = mediaRepositoryRoot();
        var catalog = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                repository.resolve("config/development/verified-source-license-catalog.json").toString()));

        catalog.verifyEvidence(repository);
        var performers = catalog.entry("blender-tears-of-steel-j06-cross-modal-source");
        assertThat(performers.requiresHumanConsent()).isTrue();
        assertThat(catalog.consentRequiredDigests()).contains(performers.preparedArtifactSha256())
                .doesNotContain(catalog.entry("blender-big-buck-bunny-j19-reference").preparedArtifactSha256());
    }

    @Test
    void openImagesEntriesAreBoundToExactImagesAndOnlyVisionAnalysis() throws Exception {
        Path repository = mediaRepositoryRoot();
        var catalog = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                repository.resolve("config/development/verified-source-license-catalog.json").toString()));
        Path pack = repository.resolve("examples/media-reference-pack/open-images-vision-pilot-v1");
        for (String imageId : List.of("00a36f96e31731c4", "02d3d8579d152a67", "06070528d72660ea")) {
            var entry = catalog.entry("open-images-vision-" + imageId);
            assertThat(entry.preparedArtifactSha256()).isEqualTo(sha256(Files.readAllBytes(pack.resolve(imageId + ".jpg"))));
            assertThat(entry.licenseId()).isEqualTo("CC-BY-2.0");
            assertThat(entry.licenseVersion()).isEqualTo("2.0");
            assertThat(entry.requiresHumanConsent()).isFalse();
            assertThat(entry.allowedProcessingPurposes()).containsExactly(
                    MediaSourceAuthorizationContracts.VISION_ANALYSIS_PURPOSE);
            assertThat(entry.requiredAttribution()).contains("CC BY 2.0", "CC BY 4.0", entry.sourceOwner());
        }
        assertThat(catalog.entry("open-images-vision-097d056ffa82fced")).isNull();
    }

    @Test
    void verifiesMountedEvidenceBytesAndRejectsDigestMismatchOrMissingEvidence() throws Exception {
        Path evidenceRoot = tempDir.resolve("evidence-root");
        Path evidenceFile = evidenceRoot.resolve("licenses/publisher-license.txt");
        Path preparationManifest = evidenceRoot.resolve("licenses/preparation-manifest.json");
        Files.createDirectories(evidenceFile.getParent());
        byte[] evidence = "publisher license evidence\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] manifest = "{\"transform\":\"deterministic fixture preparation\"}\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(evidenceFile, evidence);
        Files.write(preparationManifest, manifest);
        String catalogText = validCatalog("")
                .replace("fixture:license-evidence", "repo:licenses/publisher-license.txt")
                .replace("fixture:preparation-manifest", "repo:licenses/preparation-manifest.json")
                .replace("e".repeat(64), sha256(evidence))
                .replace("f".repeat(64), sha256(manifest));
        MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                write(catalogText).toString())).verifyEvidence(evidenceRoot);

        var mismatched = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                write(catalogText.replace(sha256(evidence), "f".repeat(64))).toString()));
        assertThatThrownBy(() -> mismatched.verifyEvidence(evidenceRoot))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("digest does not match");

        var missing = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                write(catalogText.replace("licenses/publisher-license.txt", "licenses/missing.txt")).toString()));
        assertThatThrownBy(() -> missing.verifyEvidence(evidenceRoot))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("regular file");

        var mismatchedManifest = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                write(catalogText.replace(sha256(manifest), "1".repeat(64))).toString()));
        assertThatThrownBy(() -> mismatchedManifest.verifyEvidence(evidenceRoot))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("preparation manifest digest does not match");
    }

    @Test
    void rejectsEvidencePathsOutsideMountedRootAndSymlinkComponents() throws Exception {
        Path evidenceRoot = tempDir.resolve("evidence-root");
        Files.createDirectories(evidenceRoot.resolve("licenses"));
        Path outside = tempDir.resolve("outside.txt");
        Files.writeString(outside, "publisher license evidence\n");
        String escapedCatalog = validCatalog("")
                .replace("fixture:license-evidence", "repo:../outside.txt")
                .replace("e".repeat(64), sha256(Files.readAllBytes(outside)));
        var escaped = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                write(escapedCatalog).toString()));
        assertThatThrownBy(() -> escaped.verifyEvidence(evidenceRoot))
                .isInstanceOf(IllegalArgumentException.class);

        Path link = evidenceRoot.resolve("linked");
        Files.createSymbolicLink(link, outside);
        String linkedCatalog = validCatalog("")
                .replace("fixture:license-evidence", "repo:linked")
                .replace("e".repeat(64), sha256(Files.readAllBytes(outside)));
        var linked = MediaDevVerifiedLicenseCatalog.load(Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV,
                write(linkedCatalog).toString()));
        assertThatThrownBy(() -> linked.verifyEvidence(evidenceRoot))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("symlink");
    }

    @Test
    void exactCatalogEntryCanBeReusedAcrossArtifactWorkspacesAndBindsResolvedOwner() throws Exception {
        Path catalogFile = write(validCatalog(""));
        MediaDevVerifiedLicenseCatalog catalog = MediaDevVerifiedLicenseCatalog.load(
                Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogFile.toString()));

        assertThat(catalog.ready()).isTrue();
        var entry = catalog.entry("fixture-asset");
        assertThat(entry).isNotNull();
        assertThat(entry.tenantId()).isEmpty();
        assertThat(entry.workspaceId()).isEmpty();
        var provenance = entry.provenance("oidc:verified-owner", "workspace-from-artifact-row");
        assertThat(provenance.artifactOwnerPrincipalId()).isEqualTo("oidc:verified-owner");
        assertThat(provenance.workspaceId()).isEqualTo("workspace-from-artifact-row");
        assertThat(provenance.preparedArtifactSha256()).isEqualTo("d".repeat(64));
        assertThat(provenance.allowedProcessingPurposes()).containsExactly("audio.restore");
    }

    @Test
    void productCatalogUsesTheSameVerifiedEntriesAndMatchesOnlyExactPreparedBytes() throws Exception {
        Path catalogFile = write(validCatalog(""));
        MediaDevVerifiedLicenseCatalog catalog = MediaDevVerifiedLicenseCatalog.loadProduct(
                Map.of(MediaDevVerifiedLicenseCatalog.PRODUCT_FILE_ENV, catalogFile.toString()));

        assertThat(catalog.matchingPreparedArtifactSha256("d".repeat(64)))
                .extracting(MediaDevVerifiedLicenseCatalog.Entry::id)
                .containsExactly("fixture-asset");
        assertThat(catalog.matchingPreparedArtifactSha256("D".repeat(64))).isEmpty();
        var provenance = catalog.entry("fixture-asset").provenance("oidc:verified-owner", "workspace-fixture");
        assertThat(provenance.preparationManifestRef()).isEqualTo("fixture:preparation-manifest");
        assertThat(provenance.preparationManifestSha256()).isEqualTo("f".repeat(64));
    }

    @Test
    void productCatalogRequiresPreparationManifestSchemaButLegacyDevCatalogsRemainReadable() throws Exception {
        String legacy = validCatalog("")
                .replace("\"schemaVersion\":2", "\"schemaVersion\":1")
                .replaceAll(",\\s*\"preparationManifestRef\":\"fixture:preparation-manifest\","
                        + "\\s*\"preparationManifestSha256\":\"" + "f".repeat(64) + "\"", "");
        Path catalogFile = write(legacy);

        var devCatalog = MediaDevVerifiedLicenseCatalog.load(Map.of(
                MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogFile.toString()));
        assertThat(devCatalog.entry("fixture-asset").provenance(
                "oidc:verified-owner", "workspace-from-artifact-row").preparationManifestRef()).isEmpty();
        assertThatThrownBy(() -> MediaDevVerifiedLicenseCatalog.loadProduct(Map.of(
                MediaDevVerifiedLicenseCatalog.PRODUCT_FILE_ENV, catalogFile.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("schemaVersion 2");
    }

    @Test
    void optionalTenantAndWorkspacePinsNarrowCatalogEntry() throws Exception {
        Path catalogFile = write(validCatalog(",\"tenantId\":\"tenant-fixture\",\"workspaceId\":\"workspace-fixture\""));
        var entry = MediaDevVerifiedLicenseCatalog.load(
                Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogFile.toString())).entry("fixture-asset");
        assertThat(entry.tenantId()).isEqualTo("tenant-fixture");
        assertThat(entry.workspaceId()).isEqualTo("workspace-fixture");
    }

    @Test
    void floorsCatalogExpiryToPostgresMicrosecondPrecision() throws Exception {
        Path catalogFile = write(validCatalog("")
                .replace("2099-01-01T00:00:00Z", "2099-01-01T00:00:00.123456789Z"));
        var entry = MediaDevVerifiedLicenseCatalog.load(
                Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogFile.toString())).entry("fixture-asset");

        assertThat(entry.expiresAt()).isEqualTo(java.time.Instant.parse("2099-01-01T00:00:00.123456Z"));
    }

    @Test
    void acceptsOpenLicensesWithRequiredAttributionAndModificationEvidence() throws Exception {
        String by = validCatalog("")
                .replace("\"licenseId\":\"CC0-1.0\"", "\"licenseId\":\"CC-BY-3.0\"")
                .replace("\"licenseVersion\":\"1.0\"", "\"licenseVersion\":\"3.0\"")
                .replace("\"requiredAttribution\":\"\"", "\"requiredAttribution\":\"Xiph.Org Foundation; Blender Foundation\"")
                .replace("fixture:license-evidence", "fixture:license-and-modification-evidence");
        Path catalogFile = write(by);
        var entry = MediaDevVerifiedLicenseCatalog.load(
                Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogFile.toString())).entry("fixture-asset");
        var provenance = entry.provenance("oidc:verified-owner", "workspace-derived-from-artifact");
        assertThat(provenance.licenseId()).isEqualTo("CC-BY-3.0");
        assertThat(provenance.licenseVersion()).isEqualTo("3.0");
        assertThat(provenance.requiredAttribution()).isEqualTo("Xiph.Org Foundation; Blender Foundation");
        assertThat(provenance.verificationEvidenceRef()).isEqualTo("fixture:license-and-modification-evidence");
    }

    @Test
    void acceptsPublisherVerifiedPublicDomainMarkWithoutInventingAttribution() throws Exception {
        Path catalogFile = write(validCatalog("")
                .replace("\"licenseId\":\"CC0-1.0\"", "\"licenseId\":\"PDM-1.0\""));
        var entry = MediaDevVerifiedLicenseCatalog.load(
                Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, catalogFile.toString())).entry("fixture-asset");

        assertThat(entry.provenance("oidc:verified-owner", "workspace-derived-from-artifact").licenseId())
                .isEqualTo("PDM-1.0");
    }

    @Test
    void rejectsCreativeCommonsByCatalogEntriesWithoutRequiredAttribution() throws Exception {
        String byWithoutAttribution = validCatalog("")
                .replace("\"licenseId\":\"CC0-1.0\"", "\"licenseId\":\"CC-BY-3.0\"")
                .replace("\"licenseVersion\":\"1.0\"", "\"licenseVersion\":\"3.0\"");

        assertInvalid(byWithoutAttribution);
        assertInvalid(byWithoutAttribution.replace("\"CC-BY-3.0\"", "\"CC-BY-2.0\"")
                .replace("\"licenseVersion\":\"3.0\"", "\"licenseVersion\":\"2.0\""));
    }

    @Test
    void rejectsUnverifiedCatalogShapeAndBroadOrUnsafeLicenseEntries() throws Exception {
        assertInvalid(validCatalog("").replace("\"PROCESSING\"", "\"EXTERNAL_DELIVERY\""));
        assertInvalid(validCatalog("").replace("https://example.test/asset", "http://example.test/asset"));
        assertInvalid(validCatalog("").replace("audio.restore", "*"));
        assertInvalid(validCatalog("").replace("\"CC0-1.0\"", "\"CC-BY-NC-ND-4.0\""));
        assertInvalid(validCatalog("").replace("\"licenseVersion\":\"1.0\"", "\"licenseVersion\":\"4.0\""));
        assertInvalid(validCatalog("").replace("\"id\":\"fixture-asset\"", "\"id\":\"fixture-asset\",\"selfAssertedUrl\":\"https://evil.test\""));
        assertInvalid(validCatalog("").replace("\"scope\":\"PROCESSING\"", "\"scope\":\"PROCESSING\",\"upstreamArchiveSha256\":\"x\""));
    }

    @Test
    void rejectsDuplicateCatalogIdsAndSymlinkedCatalogFiles() throws Exception {
        String single = validCatalog("");
        String entry = single.substring(single.indexOf('[') + 1, single.lastIndexOf(']')).trim();
        assertInvalid("{\"schemaVersion\":1,\"entries\":[" + entry + "," + entry + "]}");

        Path real = write(validCatalog(""));
        Path link = tempDir.resolve("catalog-link.json");
        Files.createSymbolicLink(link, real.getFileName());
        assertThatThrownBy(() -> MediaDevVerifiedLicenseCatalog.load(
                Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, link.toString())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void licensedSourceUseMapsOnlyExactDeclaredPurposePairs() {
        OperationPurposePair attach = new OperationPurposePair(
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_OPERATION,
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE);
        OperationPurposePair j18Render = new OperationPurposePair(
                MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                MediaDevRightsRuntime.J18_CANONICAL_RENDER_PURPOSE);
        OperationPurposePair projectRender = new OperationPurposePair(
                MediaSourceAuthorizationContracts.PROJECT_RENDER_OPERATION,
                MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE);

        assertThat(MediaDevRightsRuntime.licensedSourceUsePairs(J18_PURPOSES))
                .containsExactlyInAnyOrder(attach, j18Render);
        assertThat(MediaDevRightsRuntime.licensedSourceUsePairs(
                Set.of(MediaDevRightsRuntime.J18_CANONICAL_RENDER_PURPOSE)))
                .containsExactly(j18Render);
        assertThat(MediaDevRightsRuntime.licensedSourceUsePairs(
                Set.of(MediaSourceAuthorizationContracts.PROJECT_RENDER_PURPOSE)))
                .containsExactly(projectRender);
        OperationPurposePair groundedAnswer = new OperationPurposePair(
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_OPERATION,
                MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE);
        assertThat(MediaDevRightsRuntime.licensedSourceUsePairs(
                Set.of(MediaSourceAuthorizationContracts.GROUNDED_ANSWER_PURPOSE)))
                .containsExactly(groundedAnswer);
        assertThat(MediaDevRightsRuntime.licensedSourceUsePairs(Set.of("master.mix"))).isEmpty();
        var transcode = MediaDevRightsRuntime.licensedSourceUsePairs(Set.of("master.mix", "media.deliver.transcode"));
        assertThat(transcode).containsExactly(new OperationPurposePair("TRANSCODE", "media.deliver.transcode"));
        assertThat(com.ghatana.media.runtime.MediaSourceRightsAdministration.licensedRetentions(transcode))
                .containsExactly(com.ghatana.media.runtime.MediaRuntimeContracts.ProviderDataRetention.TRANSIENT);
        assertThat(MediaDevRightsRuntime.licensedSourceUsePairs(Set.of("delivery"))).isEmpty();
        assertThat(MediaDevRightsRuntime.licensedSourceUsePairs(Set.of("media.deliver.transcode",
                MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE))).containsExactly(attach);
    }

    @Test
    void j18CatalogEntriesBindOnlyExactPreparedCandidatesAndPreserveOtherLicenseScopes() throws Exception {
        Path repository = mediaRepositoryRoot();
        Path prepared = repository.resolve("examples/media-reference-pack/j18-licensed-v1/prepared");
        JsonNode manifest = JSON.readTree(Files.readAllBytes(prepared.resolve("manifest.json")));
        JsonNode catalog = JSON.readTree(Files.readAllBytes(
                repository.resolve("config/development/verified-source-license-catalog.json")));
        assertThat(manifest.path("acceptance").asString()).startsWith("PREPARED_ONLY;");
        assertThat(manifest.path("sourceRightsStatus").asString())
                .isEqualTo("PUBLISHER_LICENSE_BASIS_VERIFIED; EXACT_MEDIA_REGISTRATION_NOT_PERFORMED");
        assertThat(manifest.path("ownerAuthoredOverlay").path("status").asString()).isEqualTo("NOT_PROVIDED");
        assertThat(manifest.path("humanVoiceOrRecording").asString()).isEqualTo("NONE");

        Set<String> expectedCandidateFiles = Set.of(
                "video-a.mp4", "video-b.mp4", "music-jingle.wav", "digital-tone.wav", "captions.vtt");
        Set<String> observedCandidateFiles = new HashSet<>();
        Set<String> expectedEntryIds = new HashSet<>();
        for (JsonNode file : manifest.path("files")) {
            String path = file.path("path").asString();
            observedCandidateFiles.add(path);
            String entryId = file.path("proposedCatalogEntryId").asString();
            expectedEntryIds.add(entryId);
            JsonNode entry = onlyCatalogEntry(catalog, entryId);
            String preparedSha = file.path("sha256").asString();
            assertThat(sha256(Files.readAllBytes(prepared.resolve(path)))).isEqualTo(preparedSha);
            assertThat(entry.path("preparedArtifactSha256").asString()).isEqualTo(preparedSha);
            assertThat(entry.path("scope").asString()).isEqualTo("PROCESSING");
            assertThat(stringValues(entry.path("allowedProcessingPurposes")))
                    .containsExactly(MediaSourceAuthorizationContracts.ATTACH_SOURCE_PURPOSE,
                            MediaDevRightsRuntime.J18_CANONICAL_RENDER_PURPOSE);
            assertThat(file.path("registration").asString()).isEqualTo("NOT_PERFORMED");

            JsonNode license = file.path("license");
            assertThat(entry.path("licenseId").asString()).isEqualTo(license.path("licenseId").asString());
            assertThat(entry.path("licenseVersion").asString()).isEqualTo(license.path("licenseVersion").asString());
            assertThat(entry.path("sourceOwner").asString()).isEqualTo(license.path("sourceOwner").asString());
            assertThat(entry.path("publisher").asString()).isEqualTo(license.path("publisher").asString());
            String sourceUrl = license.path("sourceUrl").asString();
            if (sourceUrl.isBlank()) sourceUrl = license.path("sourceSequenceUrl").asString();
            if (sourceUrl.isBlank()) sourceUrl = license.path("sourceUrls").get(0).asString();
            assertThat(entry.path("sourceUrl").asString()).isEqualTo(sourceUrl);
            assertThat(entry.path("requiredAttribution").asString())
                    .isEqualTo(license.path("attribution").isMissingNode()
                            ? license.path("requiredAttribution").asString()
                            : license.path("attribution").asString());
            assertThat(entry.path("upstreamAssetSha256").asString())
                    .isEqualTo(expectedJ18UpstreamAssetSha(file));
            assertThat(stringValues(entry.path("upstreamFileSha256s")))
                    .containsExactlyInAnyOrderElementsOf(expectedJ18UpstreamFiles(file));
            assertThat(entry.path("verificationEvidenceSha256").asString())
                    .isEqualTo(expectedJ18EvidenceSha(file, manifest));
            assertThat(entry.path("verificationEvidenceRef").asString())
                    .isEqualTo(expectedJ18EvidenceRef(file));
            assertThat(entry.path("preparationManifestRef").asString())
                    .isEqualTo("repo:examples/media-reference-pack/j18-licensed-v1/prepared/manifest.json");
            assertThat(entry.path("preparationManifestSha256").asString())
                    .isEqualTo(sha256(Files.readAllBytes(prepared.resolve("manifest.json"))));
        }
        assertThat(observedCandidateFiles).containsExactlyInAnyOrderElementsOf(expectedCandidateFiles);
        Set<String> actualJ18EntryIds = new HashSet<>();
        for (JsonNode entry : catalog.path("entries")) {
            if (entry.path("id").asString().startsWith("media.verified-license.j18.")) {
                actualJ18EntryIds.add(entry.path("id").asString());
            }
        }
        assertThat(actualJ18EntryIds).containsExactlyInAnyOrderElementsOf(expectedEntryIds);

        assertCatalogPurposes(catalog, "kenney-music-jingles-j07-clean-reference", Set.of("audio.restore"));
        assertCatalogPurposes(catalog, "kenney-music-jingles-j07-degraded-source", Set.of("audio.restore"));
        for (String id : List.of("kenney-impact-sounds-j17-kick", "kenney-digital-audio-j17-bass",
                "kenney-digital-audio-j17-pad", "kenney-digital-audio-j17-texture")) {
            assertCatalogPurposes(catalog, id, Set.of("master.mix", "media.deliver.transcode"));
        }
    }

    private static JsonNode onlyCatalogEntry(JsonNode catalog, String id) {
        List<JsonNode> found = new ArrayList<>();
        for (JsonNode entry : catalog.path("entries")) {
            if (id.equals(entry.path("id").asString())) found.add(entry);
        }
        assertThat(found).as("one verified-license entry for %s", id).hasSize(1);
        return found.getFirst();
    }

    private static void assertCatalogPurposes(JsonNode catalog, String id, Set<String> expected) {
        assertThat(stringValues(onlyCatalogEntry(catalog, id).path("allowedProcessingPurposes")))
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    private static String expectedJ18UpstreamAssetSha(JsonNode file) {
        JsonNode license = file.path("license");
        if (license.has("sourceSha256")) return license.path("sourceSha256").asString();
        if (license.has("sourceChecksumManifestSha256")) return license.path("sourceChecksumManifestSha256").asString();
        return license.path("upstreamAssetSha256").asString();
    }

    private static Set<String> expectedJ18UpstreamFiles(JsonNode file) {
        JsonNode license = file.path("license");
        JsonNode frames = license.has("frameSha256s") ? license.path("frameSha256s")
                : license.has("upstreamFrameSha256s") ? license.path("upstreamFrameSha256s") : null;
        if (frames != null && frames.isArray()) return new HashSet<>(stringValues(frames));
        return Set.of(license.path("sourceSha256").asString());
    }

    private static String expectedJ18EvidenceSha(JsonNode file, JsonNode manifest) {
        JsonNode license = file.path("license");
        if (license.has("licenseEvidenceSha256")) return license.path("licenseEvidenceSha256").asString();
        if (license.has("evidenceSha256")) return license.path("evidenceSha256").asString();
        return manifest.path("attributionFileSha256").asString();
    }

    private static String expectedJ18EvidenceRef(JsonNode file) {
        JsonNode license = file.path("license");
        if (license.has("licenseEvidencePath")) {
            return "repo:" + license.path("licenseEvidencePath").asString();
        }
        if (license.has("evidence")) {
            return license.path("creatorLicenseStatementUrl").asString() + ";repo:"
                    + license.path("evidence").asString();
        }
        return "https://peach.blender.org/about/;repo:"
                + "examples/media-reference-pack/j18-licensed-v1/prepared/ATTRIBUTION.txt";
    }

    private static List<String> stringValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private static Path mediaRepositoryRoot() {
        Path candidate = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (candidate != null && !Files.isRegularFile(
                candidate.resolve("config/development/verified-source-license-catalog.json"))) {
            candidate = candidate.getParent();
        }
        if (candidate == null) throw new IllegalStateException("Media repository root is unavailable");
        return candidate;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private void assertInvalid(String contents) throws Exception {
        Path path = write(contents);
        assertThatThrownBy(() -> MediaDevVerifiedLicenseCatalog.load(
                Map.of(MediaDevVerifiedLicenseCatalog.FILE_ENV, path.toString())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private Path write(String contents) throws Exception {
        Path path = tempDir.resolve("catalog-" + System.nanoTime() + ".json");
        Files.writeString(path, contents);
        return path;
    }

    private static String validCatalog(String optionalPins) {
        return """
                {"schemaVersion":2,"entries":[{
                  "id":"fixture-asset","catalogVersion":"2026-12-12"%s,
                  "sourceOwner":"Fixture Source Owner","publisher":"Fixture Publisher",
                  "licenseId":"CC0-1.0","licenseVersion":"1.0",
                  "sourceUrl":"https://example.test/asset","upstreamAssetSha256":"%s",
                  "upstreamFileSha256s":["%s"],"preparedArtifactSha256":"%s",
                  "verificationEvidenceRef":"fixture:license-evidence","verificationEvidenceSha256":"%s",
                  "preparationManifestRef":"fixture:preparation-manifest","preparationManifestSha256":"%s",
                  "requiredAttribution":"","scope":"PROCESSING",
                  "allowedProcessingPurposes":["audio.restore"],"expiresAt":"2099-01-01T00:00:00Z"
                }]}
                """.formatted(optionalPins, "a".repeat(64), "b".repeat(64), "d".repeat(64),
                "e".repeat(64), "f".repeat(64));
    }
}
