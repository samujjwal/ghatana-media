package com.ghatana.media.launcher;

import java.nio.file.Path;
import java.util.Map;

/** Test-only preflight using the same catalog parser and evidence checks as the launched runtime. */
public final class MediaDevJ16CatalogPreflight {
    private MediaDevJ16CatalogPreflight() { }

    public static void verify(Map<String, String> environment) {
        var catalog = MediaDevVerifiedLicenseCatalog.load(environment);
        catalog.verifyEvidence(Path.of(environment.get(MediaDevVerifiedLicenseCatalog.EVIDENCE_ROOT_ENV)));
        require(catalog, "media-verified-generated-j16-stock-speech-project-v1",
                "1ce6942625a39df70e2663907111cc661a542127fa86a67abfd55a888e7d5fbe",
                "media.project.source-asset.attach", "media.project.render");
        require(catalog, "media-verified-generated-j16-stock-video-project-v2",
                "139e3052ed399f692c16ce539cf42ddd01f5cc44c3c34d81eae8fbcbf914f96e",
                "media.project.source-asset.attach", "media.project.render");
    }

    private static void require(MediaDevVerifiedLicenseCatalog catalog, String id, String sha256, String... purposes) {
        var entry = catalog.entry(id);
        if (entry == null || !sha256.equals(entry.preparedArtifactSha256())
                || !entry.allowedProcessingPurposes().containsAll(java.util.Set.of(purposes))) {
            throw new IllegalArgumentException("J16 catalog lacks the exact pinned source or project purposes: " + id);
        }
    }
}
