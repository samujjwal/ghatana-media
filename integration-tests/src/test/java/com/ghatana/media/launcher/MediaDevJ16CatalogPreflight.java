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
        require(catalog, "media-verified-generated-j16-animated-video-project-v3",
                "b6ccabfd2382b2756e9eacd35ee470751965dafdbfc365d19b65fcb649b2b774",
                "media.project.source-asset.attach", "media.project.render");
        require(catalog, "media-verified-generated-j16-animation-speech-v4",
                "ba21aa680fa6aec37873c49f4a0c9ac58285e1128f321bc65bbfab124ac01fc5",
                "transcription", "media.dev.translation.translate.v1", "media.dev.dub.create.v1",
                "media.dev.dub.animate.v1");
        require(catalog, "media-verified-generated-j16-animation-face-v4",
                "5c0dea9cb2ab1217d6714175bfaa3946933ec06ac32871da53df66a918d896a6",
                "media.dev.dub.animate.v1");
    }

    private static void require(MediaDevVerifiedLicenseCatalog catalog, String id, String sha256, String... purposes) {
        var entry = catalog.entry(id);
        if (entry == null || !sha256.equals(entry.preparedArtifactSha256())
                || !entry.allowedProcessingPurposes().containsAll(java.util.Set.of(purposes))) {
            throw new IllegalArgumentException("J16 catalog lacks the exact pinned source or processing purposes: " + id);
        }
    }
}
