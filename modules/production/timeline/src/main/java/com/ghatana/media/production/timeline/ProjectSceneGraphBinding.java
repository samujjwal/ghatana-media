package com.ghatana.media.production.timeline;

import com.ghatana.media.runtime.MediaProjectTimelineContracts.Actor;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Revision;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.SourceVersion;

import java.util.List;
import java.util.Objects;

import static com.ghatana.media.runtime.MediaProjectTimelineContracts.requiredOpaqueId;

/** Owner-scoped creation of immutable SceneGraphs and their project asset membership. */
public final class ProjectSceneGraphBinding {
    private ProjectSceneGraphBinding() { }

    public record GraphDraft(String sceneGraphId, String semanticVersion, byte[] content,
                             List<SourceVersion> sources) {
        public GraphDraft {
            sceneGraphId = requiredOpaqueId(sceneGraphId, "sceneGraphId");
            if (semanticVersion == null || !semanticVersion.matches("[A-Za-z0-9][A-Za-z0-9.+:-]{0,127}")
                    || semanticVersion.matches("(?i)^sha256:[a-f0-9]{64}$")) {
                throw new IllegalArgumentException("semanticVersion must be an opaque semantic version");
            }
            content = Objects.requireNonNull(content, "content").clone();
            sources = List.copyOf(Objects.requireNonNull(sources, "sources"));
            if (content.length == 0 || content.length > 1_048_576 || sources.isEmpty() || sources.size() > 256
                    || sources.stream().distinct().count() != sources.size()) {
                throw new IllegalArgumentException("graph content and distinct exact sources are required within limits");
            }
        }

        @Override public byte[] content() { return content.clone(); }
    }

    public record Request(String projectId, String expectedHeadRevisionId, String timelineId,
                          String requestId, List<GraphDraft> graphs) {
        public Request {
            projectId = requiredOpaqueId(projectId, "projectId");
            expectedHeadRevisionId = requiredOpaqueId(expectedHeadRevisionId, "expectedHeadRevisionId");
            timelineId = requiredOpaqueId(timelineId, "timelineId");
            requestId = requiredOpaqueId(requestId, "requestId");
            graphs = List.copyOf(Objects.requireNonNull(graphs, "graphs"));
            if (graphs.isEmpty() || graphs.size() > 256
                    || graphs.stream().map(GraphDraft::sceneGraphId).distinct().count() != graphs.size()
                    || graphs.stream().mapToLong(graph -> graph.content.length).sum() > 4_194_304) {
                throw new IllegalArgumentException("distinct scene graphs are required within limits");
            }
        }
    }

    /** Must resolve current source rights for this actor and project; unavailable must return false. */
    @FunctionalInterface public interface CurrentSourceAuthority {
        boolean allows(Actor actor, String projectId, SourceVersion source);
    }

    /** Implementations must check ownership, head, actual timeline clips and rights before atomic append. */
    public interface Authority {
        Revision bind(Actor actor, Request request, CurrentSourceAuthority rights);
    }
}
