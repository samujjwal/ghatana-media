package com.ghatana.media.provider.aws;

import com.ghatana.media.production.timeline.ProjectSceneGraphBinding;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PostgresqlDevManagedProjectTimelineStoreTest {
    @Test
    void delegatesGraphBindingAndTheCurrentRightsCheckToTheCanonicalStore() {
        var canonical = mock(PostgresqlProjectTimelineStore.class);
        var selections = mock(PostgresqlDevWorkspaceSelectionStore.class);
        var managed = new PostgresqlDevManagedProjectTimelineStore(canonical, selections);
        var actor = new Actor("tenant", "owner");
        var source = new SourceVersion("artifact", "version");
        var graph = new ProjectSceneGraphBinding.GraphDraft("graph", "v1", new byte[] {1}, List.of(source));
        var request = new ProjectSceneGraphBinding.Request("project", "revision", "timeline", "request", List.of(graph));
        ProjectSceneGraphBinding.CurrentSourceAuthority rights = (a, p, s) -> false;
        var expected = mock(Revision.class);
        when(canonical.bind(actor, request, rights)).thenReturn(expected);

        assertThat(managed.bind(actor, request, rights)).isSameAs(expected);
        verify(canonical).bind(actor, request, rights);
    }
}
