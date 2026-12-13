package com.ghatana.media.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaDevVerifiedLicenseCatalogTest {
    @TempDir Path tempDir;

    @Test
    void missingCatalogLeavesHumanRightsRoutesAvailableButDisablesLicenseRegistration() {
        assertThat(MediaDevVerifiedLicenseCatalog.load(Map.of()).ready()).isFalse();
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
                {"schemaVersion":1,"entries":[{
                  "id":"fixture-asset","catalogVersion":"2026-12-12"%s,
                  "sourceOwner":"Fixture Source Owner","publisher":"Fixture Publisher",
                  "licenseId":"CC0-1.0","licenseVersion":"1.0",
                  "sourceUrl":"https://example.test/asset","upstreamAssetSha256":"%s",
                  "upstreamFileSha256s":["%s"],"preparedArtifactSha256":"%s",
                  "verificationEvidenceRef":"fixture:license-evidence","verificationEvidenceSha256":"%s",
                  "requiredAttribution":"","scope":"PROCESSING",
                  "allowedProcessingPurposes":["audio.restore"],"expiresAt":"2099-01-01T00:00:00Z"
                }]}
                """.formatted(optionalPins, "a".repeat(64), "b".repeat(64), "d".repeat(64), "e".repeat(64));
    }
}
