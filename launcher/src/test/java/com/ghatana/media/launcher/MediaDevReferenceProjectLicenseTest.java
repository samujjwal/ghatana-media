package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaRightsConsentContracts.Attestation;
import com.ghatana.media.runtime.MediaRightsConsentContracts.VerifiedLicenseProvenance;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MediaDevReferenceProjectLicenseTest {
    @Test void onlyTheExactRenewedProjectCompatibleLicenseIsSelected() {
        var artifact = mock(MediaArtifact.class);
        when(artifact.tenantId()).thenReturn("tenant");
        when(artifact.principalId()).thenReturn("owner");
        when(artifact.artifactId()).thenReturn("artifact");
        when(artifact.versionId()).thenReturn("version");
        when(artifact.sha256()).thenReturn("digest");
        var attestation = mock(Attestation.class);
        when(attestation.tenantId()).thenReturn("tenant");
        when(attestation.artifactId()).thenReturn("artifact");
        when(attestation.artifactVersion()).thenReturn("version");
        when(attestation.contentSha256()).thenReturn("digest");
        var license = mock(VerifiedLicenseProvenance.class);
        when(attestation.verifiedLicenseProvenance()).thenReturn(license);
        when(license.artifactOwnerPrincipalId()).thenReturn("owner");
        when(license.catalogEntryId()).thenReturn("blender-big-buck-bunny-j10-reference-frame-02401");
        when(license.catalogVersion()).thenReturn("1.4");
        when(license.allowedProcessingPurposes()).thenReturn(Set.of("reference-scene.run", "media.project.source-asset.attach"));
        assertThat(MediaDevReferenceSceneRuntime.projectCompatibleLicense(attestation, artifact)).isTrue();
        when(license.catalogVersion()).thenReturn("1.3");
        assertThat(MediaDevReferenceSceneRuntime.projectCompatibleLicense(attestation, artifact)).isFalse();
        when(license.catalogVersion()).thenReturn("1.4");
        when(license.allowedProcessingPurposes()).thenReturn(Set.of("reference-scene.run"));
        assertThat(MediaDevReferenceSceneRuntime.projectCompatibleLicense(attestation, artifact)).isFalse();
        when(license.allowedProcessingPurposes()).thenReturn(Set.of("reference-scene.run", "media.project.source-asset.attach"));
        when(attestation.artifactVersion()).thenReturn("other-version");
        assertThat(MediaDevReferenceSceneRuntime.projectCompatibleLicense(attestation, artifact)).isFalse();
    }
}
