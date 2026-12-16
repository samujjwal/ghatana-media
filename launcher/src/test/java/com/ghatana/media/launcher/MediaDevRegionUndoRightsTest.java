package com.ghatana.media.launcher;

import com.ghatana.media.runtime.InMemoryMediaRegionEditLedger;
import com.ghatana.media.runtime.MediaRegionEditLedgerContracts.Kind;
import com.ghatana.media.runtime.MediaRegionEditLedgerContracts.Proposal;
import com.ghatana.media.runtime.MediaRightsConsentContracts;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifact;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercises the undo and historical replay authority boundary without media tools or services. */
class MediaDevRegionUndoRightsTest {
    private static final String TENANT = "tenant", OWNER = "owner", LINEAGE = "lineage";

    @Test
    void undoAndHistoricalReplayRequireCurrentRightsOnTheRestoredVersion() {
        var base = artifact("base", "a");
        var edited = artifact("edited", "b");
        var later = artifact("later", "c");
        var artifacts = Map.of(base.artifactId(), base, edited.artifactId(), edited, later.artifactId(), later);
        var runtime = mock(MediaRuntime.class);
        when(runtime.devAdmission()).thenReturn(new MediaDevRenderAdmission(new SimpleMeterRegistry(), 2, 2));
        artifacts.forEach((id, artifact) -> when(runtime.artifact(TENANT, OWNER, id)).thenReturn(Optional.of(artifact)));
        var revoked = new AtomicReference<String>();
        var rights = new MediaRightsConsentContracts.RightsConsentResolver() {
            @Override public String resolverId() { return "test-rights"; }
            @Override public boolean ready() { return true; }
            @Override public MediaRightsConsentContracts.Resolution resolve(MediaRightsConsentContracts.ResolutionRequest request) {
                if (request.artifactId().equals(revoked.get()) && "region.undo".equals(request.purpose())) {
                    return new MediaRightsConsentContracts.Resolution(MediaRightsConsentContracts.Verdict.REVOKED,
                            Set.of(MediaRightsConsentContracts.Reason.REVOKED), List.of(), resolverId());
                }
                return new MediaRightsConsentContracts.Resolution(MediaRightsConsentContracts.Verdict.ADMITTED,
                        Set.of(), List.of("att-" + request.artifactId()), resolverId());
            }
        };
        try (var versions = new InMemoryMediaRegionEditLedger(); var requests = MediaDevRequestLedger.inMemory()) {
            versions.createLineage(TENANT, OWNER, LINEAGE, "base-request", base.artifactId(), base.versionId(),
                    base.sha256(), base.sizeBytes(), "{}");
            appendEdit(versions, 1, "edit-request", edited);
            var edits = new MediaDevRegionEditRuntime(runtime, Path.of("/unused/ffmpeg"), Path.of("/unused/ffprobe"),
                    versions, requests, rights, (context, request, key, bytes) -> { throw new AssertionError("no render"); });
            var principal = new AuthenticatedPrincipal(TENANT, OWNER, Instant.now(), AssuranceSource.SHARED_SECRET_JWT);
            var context = new MediaDevProjectRenderRuntime.RegistrationContext(principal, "workspace", "undo-request",
                    scope -> new MediaDevProjectRenderRuntime.RegistrationAuthority(TENANT, OWNER, "workspace", scope,
                            MediaDevProjectRenderRuntime.RegistrationAuthority.AuthorityKind.LOCAL_DEV_OWNER,
                            null, null, null, null));
            var undo = new MediaDevRegionEditRuntime.UndoRequest("undo-request", 2);
            revoked.set(base.artifactId());
            assertThatThrownBy(() -> edits.undo(context, TENANT, OWNER, LINEAGE, undo))
                    .isInstanceOf(MediaDevRegionEditRuntime.RegionEditRefusedException.class)
                    .hasMessageContaining("rights and consent");
            assertThat(versions.versions(TENANT, OWNER, LINEAGE)).hasSize(2);
            revoked.set(null);
            assertThat(edits.undo(context, TENANT, OWNER, LINEAGE, undo).version().artifactId()).isEqualTo(base.artifactId());
            appendEdit(versions, 3, "later-request", later);
            revoked.set(base.artifactId());
            assertThatThrownBy(() -> edits.undo(context, TENANT, OWNER, LINEAGE, undo))
                    .isInstanceOf(MediaDevRegionEditRuntime.RegionEditRefusedException.class)
                    .hasMessageContaining("rights and consent");
            assertThat(versions.versions(TENANT, OWNER, LINEAGE)).hasSize(4);
        }
    }

    private static MediaArtifact artifact(String id, String hex) {
        Instant now = Instant.now();
        return new MediaArtifact(TENANT, OWNER, id, MediaArtifact.issueVersionId(), id + ".mp4", "video/mp4", 10,
                hex.repeat(64), "local:" + id, "INTERNAL", now, now.plusSeconds(3600), Map.of());
    }

    private static void appendEdit(InMemoryMediaRegionEditLedger ledger, int head, String request, MediaArtifact artifact) {
        ledger.append(TENANT, OWNER, LINEAGE, head, new Proposal(Kind.EDIT, request, artifact.artifactId(),
                artifact.versionId(), artifact.sha256(), artifact.sizeBytes(), "manifest", MediaArtifact.issueVersionId(),
                null, "{}"));
    }
}
