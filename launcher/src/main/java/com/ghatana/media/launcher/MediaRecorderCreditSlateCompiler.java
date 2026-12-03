package com.ghatana.media.launcher;

import com.ghatana.media.production.rendering.PngFrameCodec;
import com.ghatana.media.production.rendering.TemporalVideoRestoration.CandidateFrame;
import com.ghatana.media.production.rendering.TemporalVideoRestoration.Roi;
import com.ghatana.media.runtime.MediaArtifactVersionReference;
import com.ghatana.media.runtime.MediaRecorderCreditRegistration;
import com.ghatana.media.runtime.MediaRuntimeContracts.MediaArtifactStore;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextKind;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.AuthoredTextSegment;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clip;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Clock;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.RationalTime;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.Track;
import com.ghatana.media.runtime.MediaProjectTimelineContracts.TrackKind;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Pure private compilation after the calling owner has resolved and authorized every input. */
final class MediaRecorderCreditSlateCompiler {
    static final String PROFILE_ID = "media.recorder.profile.dev-static-credit-slate-preparation";
    static final String PROFILE_VERSION = "1";
    private static final int WIDTH = 640;
    private static final int HEIGHT = 360;
    private static final Rectangle SAFE_AREA = new Rectangle(48, 48, 544, 264);
    private static final RationalTime FIVE_SECONDS = new RationalTime(5, 1, 1, Clock.STORY);

    private MediaRecorderCreditSlateCompiler() { }

    record ToolIdentity(String version, String sha256) {
        ToolIdentity {
            requireText(version, "tool version");
            requireDigest(sha256);
        }
    }

    record Toolchain(ToolIdentity rasterizer, ToolIdentity pngEncoder) {
        Toolchain {
            Objects.requireNonNull(rasterizer);
            Objects.requireNonNull(pngEncoder);
        }
    }

    record Typography(MediaArtifactVersionReference exactFont, String fontSha256, String faceName) {
        Typography {
            Objects.requireNonNull(exactFont);
            requireDigest(fontSha256);
            requireText(faceName, "exact typography face");
        }
    }

    record CreditEdit(String editId, String kind, String layerRef, int layerOrder, RationalTime storyStart,
                      RationalTime storyDuration, String locale, String approvedText, String textVersionRef,
                      String textApprovalRef) { }

    record CreditLineage(String editId, String layerRef, int layerOrder, String textVersionRef,
                         String textApprovalRef) { }

    record CommittedBinding(String principalId, String workspaceId, String timelineId, String timelineVersion,
                            String purpose, String layoutRef, String typographyRef) { }

    record Candidate(MediaCanonicalJobSubmitRequest.ProjectRevisionRef projectRevision,
                     String profileId, String profileVersion, Typography typography, Toolchain tools,
                     RationalTime videoEnd, List<CreditLineage> orderedCredits, byte[] png, String sha256,
                     CommittedBinding committedBinding) {
        Candidate {
            orderedCredits = List.copyOf(orderedCredits);
            png = png.clone();
        }
        @Override public byte[] png() { return png.clone(); }
    }

    record ApprovedText(String versionRef, String locale, String text, String approvalRef,
                        List<String> currentRightsDecisionRefs) {
        ApprovedText {
            currentRightsDecisionRefs = List.copyOf(currentRightsDecisionRefs);
        }
    }

    /** Exact results already resolved and authorized by the calling owner; no approval is issued here. */
    record ApprovedCompilation(MediaCanonicalJobSubmitRequest.ProjectRevisionRef revision, String principalId,
                               String timelineId, String purpose, String profileId, String profileVersion,
                               String layoutRef, String typographyRef, int renderWidth, int renderHeight,
                               Instant validUntil, Map<String, ApprovedText> textByEdit,
                               Typography typography, Toolchain approvedTools, Toolchain measuredTools) {
        ApprovedCompilation {
            textByEdit = Map.copyOf(textByEdit);
        }
    }

    static Candidate compileCommitted(MediaDevProjectTimelineRuntime timeline, AuthenticatedPrincipal actor,
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef requestedRevision, String timelineId,
            String purpose, ApprovedCompilation approval, byte[] exactFontBytes, Instant now) {
        if (!actor.tenantId().equals(requestedRevision.tenantId()) || !requestedRevision.equals(approval.revision())
                || !actor.principalId().equals(approval.principalId()) || !purpose.equals(approval.purpose())
                || !timelineId.equals(approval.timelineId())
                || !approval.validUntil().isAfter(now) || approval.textByEdit().isEmpty()) {
            throw new SecurityException("Exact current credit compilation approval is required");
        }
        requireText(purpose, "compile purpose");
        requireText(approval.layoutRef(), "immutable layout");
        requireText(approval.typographyRef(), "immutable typography");
        var revision = timeline.revision(actor.tenantId(), actor.principalId(),
                requestedRevision.projectId(), requestedRevision.revisionId());
        var snapshot = revision.timelines().stream().filter(value -> value.timelineId().equals(timelineId))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Committed credit timeline is unavailable"));
        var graph = snapshot.graph();
        Map<String, Track> tracks = graph.tracks().stream().collect(Collectors.toMap(Track::trackId, Function.identity()));
        RationalTime videoEnd = graph.clips().stream()
                .filter(clip -> tracks.get(clip.trackId()).kind() == TrackKind.VIDEO)
                .map(Clip::storyEnd).max(Comparator.naturalOrder())
                .orElseThrow(() -> new IllegalArgumentException("Committed credit timeline has no video end"));
        List<CreditEdit> edits = new ArrayList<>();
        for (AuthoredTextSegment edit : graph.authoredTextSegments()) {
            ApprovedText text = approval.textByEdit().get(edit.editOperationId());
            if (text == null) continue;
            Track layer = tracks.get(edit.layerRef());
            if (edit.kind() != AuthoredTextKind.CREDITS || layer == null || layer.kind() != TrackKind.OVERLAY
                    || !approval.layoutRef().equals(edit.layoutRef())
                    || !approval.typographyRef().equals(edit.typographyRef())
                    || !edit.approvedTextVersionRef().equals(text.versionRef()) || !edit.locale().equals(text.locale())
                    || text.currentRightsDecisionRefs().isEmpty()
                    || !new HashSet<>(edit.sourceRightsDecisionRefs()).equals(
                            new HashSet<>(text.currentRightsDecisionRefs()))) {
                throw new SecurityException("Committed credit does not match its exact approved owner inputs");
            }
            edits.add(new CreditEdit(edit.editOperationId(), "credits", edit.layerRef(), layer.order(),
                    edit.storyStart(), edit.storyDuration(), edit.locale(), text.text(), text.versionRef(),
                    text.approvalRef()));
        }
        if (edits.size() != approval.textByEdit().size()) {
            throw new SecurityException("Approved credit selection is absent from the exact committed revision");
        }
        var raw = compile(requestedRevision, approval.profileId(), approval.profileVersion(), edits, videoEnd,
                approval.renderWidth(), approval.renderHeight(), approval.typography(), exactFontBytes,
                approval.approvedTools(), approval.measuredTools());
        String workspaceId = timeline.project(actor.tenantId(), actor.principalId(), requestedRevision.projectId())
                .workspaceId();
        var committed = new CommittedBinding(actor.principalId(), workspaceId, timelineId, snapshot.semanticVersionId(),
                purpose, approval.layoutRef(), approval.typographyRef());
        return new Candidate(raw.projectRevision(), raw.profileId(), raw.profileVersion(), raw.typography(), raw.tools(),
                raw.videoEnd(), raw.orderedCredits(), raw.png(), raw.sha256(), committed);
    }

    static MediaRecorderCreditRegistration.Receipt registerCommitted(MediaArtifactStore artifactOwner,
            Candidate candidate, MediaRecorderCreditRegistration.Request request,
            MediaRecorderCreditRegistration.Authority authority) {
        var committed = candidate.committedBinding();
        var revision = candidate.projectRevision();
        var textInputs = candidate.orderedCredits().stream().map(text -> new MediaRecorderCreditRegistration.TextInput(
                text.editId(), text.layerRef(), text.textVersionRef(), text.textApprovalRef())).toList();
        if (committed == null || !revision.tenantId().equals(request.tenantId())
                || !revision.projectId().equals(request.projectId()) || !revision.revisionId().equals(request.revisionId())
                || !committed.principalId().equals(request.principalId()) || !committed.workspaceId().equals(request.workspaceId())
                || !committed.timelineId().equals(request.timelineId()) || !committed.timelineVersion().equals(request.timelineVersion())
                || !committed.purpose().equals(request.purpose()) || !committed.layoutRef().equals(request.layoutRef())
                || !committed.typographyRef().equals(request.typographyRef()) || !textInputs.equals(request.textInputs())
                || !candidate.typography().exactFont().equals(request.font())
                || !candidate.typography().fontSha256().equals(request.fontDigest())
                || !candidate.sha256().equals(request.digest()) || candidate.png().length != request.byteLength()) {
            throw new SecurityException("Recorder credit registration does not match the private committed candidate");
        }
        return artifactOwner.registerRecorderCredit(request, candidate.png(), authority);
    }

    /** Tool measurements and approvals are inputs from the owning host. This method does not issue any approval. */
    static Candidate compile(
            MediaCanonicalJobSubmitRequest.ProjectRevisionRef projectRevision, String profileId, String profileVersion,
            List<CreditEdit> committedEdits, RationalTime videoEnd, int renderWidth, int renderHeight,
            Typography typography, byte[] exactFontBytes, Toolchain approvedTools, Toolchain measuredTools) {
        Objects.requireNonNull(projectRevision);
        requireText(projectRevision.tenantId(), "tenant");
        requireText(projectRevision.projectId(), "project");
        requireText(projectRevision.revisionId(), "revision");
        if (!PROFILE_ID.equals(profileId) || !PROFILE_VERSION.equals(profileVersion)
                || renderWidth != WIDTH || renderHeight != HEIGHT
                || !Objects.requireNonNull(approvedTools).equals(measuredTools)) {
            throw new IllegalArgumentException("Credit profile, target dimensions, or measured tools do not match");
        }
        List<CreditEdit> ordered = validateEdits(committedEdits, videoEnd);
        Font font = loadFont(typography, exactFontBytes);
        byte[] rgb = rasterize(ordered, font);
        Roi roi = new Roi(0, 0, WIDTH, HEIGHT);
        byte[] png = PngFrameCodec.encode(new CandidateFrame(0, 0, WIDTH, HEIGHT, roi, rgb, sha256(rgb)));
        var decoded = PngFrameCodec.decode(png, new PngFrameCodec.FrameMetadata(0, 0, WIDTH, HEIGHT, roi));
        if (!java.util.Arrays.equals(decoded.rgb(), rgb)) {
            throw new IllegalStateException("Credit PNG did not preserve the exact opaque RGB8 frame");
        }
        return new Candidate(projectRevision, profileId, profileVersion, typography, approvedTools, videoEnd,
                ordered.stream().map(edit -> new CreditLineage(
                        edit.editId(), edit.layerRef(), edit.layerOrder(), edit.textVersionRef(),
                        edit.textApprovalRef())).toList(),
                png, sha256(png), null);
    }

    private static List<CreditEdit> validateEdits(List<CreditEdit> edits, RationalTime videoEnd) {
        if (edits == null || edits.isEmpty() || edits.size() > 9 || videoEnd == null || videoEnd.clock() != Clock.STORY) {
            throw new IllegalArgumentException("Credit slate requires one to nine committed STORY rows");
        }
        var seenLayers = new HashSet<Integer>();
        var seenLayerRefs = new HashSet<String>();
        var seenEdits = new HashSet<String>();
        List<CreditEdit> ordered = List.copyOf(edits);
        for (CreditEdit edit : ordered) {
            requireText(edit.editId(), "credit edit identity");
            requireText(edit.layerRef(), "credit layer identity");
            requireText(edit.textVersionRef(), "approved text version");
            requireText(edit.textApprovalRef(), "text approval reference");
            if (!"credits".equals(edit.kind()) || edit.layerOrder() < 0 || !seenLayers.add(edit.layerOrder())
                    || !seenLayerRefs.add(edit.layerRef()) || !seenEdits.add(edit.editId())
                    || !FIVE_SECONDS.equals(edit.storyDuration())
                    || edit.storyStart() == null || edit.storyStart().clock() != Clock.STORY
                    || !edit.storyStart().plus(FIVE_SECONDS).equals(videoEnd)) {
                throw new IllegalArgumentException("Credit edit must occupy the final five STORY seconds in a distinct layer");
            }
            String text = edit.approvedText();
            if (!"en-US".equals(edit.locale()) || text == null || text.isBlank() || text.length() > 80
                    || !text.chars().allMatch(value -> value >= 0x20 && value <= 0x7e)) {
                throw new IllegalArgumentException("Credit text must be one nonblank row of bounded printable ASCII");
            }
        }
        return ordered.stream().sorted(Comparator.comparingInt(CreditEdit::layerOrder)).toList();
    }

    private static Font loadFont(Typography typography, byte[] supplied) {
        Objects.requireNonNull(typography);
        if (supplied == null || supplied.length == 0 || supplied.length > 16 * 1024 * 1024) {
            throw new IllegalArgumentException("Exact font bytes are missing or exceed the compile ceiling");
        }
        byte[] bytes = supplied.clone();
        if (!sha256(bytes).equals(typography.fontSha256())) {
            throw new IllegalArgumentException("Exact font digest does not match");
        }
        try {
            Font font = Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(bytes));
            if (!font.getFontName(Locale.US).equals(typography.faceName())) {
                throw new IllegalArgumentException("Exact font face does not match the approved typography");
            }
            return font.deriveFont(20f);
        } catch (FontFormatException | IOException invalid) {
            throw new IllegalArgumentException("Exact font cannot be loaded as a physical font", invalid);
        }
    }

    private static byte[] rasterize(List<CreditEdit> ordered, Font font) {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
            graphics.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
            graphics.setColor(Color.WHITE);
            for (int row = 0; row < ordered.size(); row++) {
                String text = ordered.get(row).approvedText();
                if (font.canDisplayUpTo(text) >= 0) {
                    throw new IllegalArgumentException("Exact font lacks a required credit glyph");
                }
                var glyphs = font.createGlyphVector(graphics.getFontRenderContext(), text);
                int baseline = 72 + 28 * row;
                Rectangle ink = glyphs.getPixelBounds(graphics.getFontRenderContext(), 48, baseline);
                if (ink.isEmpty() || !SAFE_AREA.contains(ink)) {
                    throw new IllegalArgumentException("Credit glyph ink is empty or outside the safe area");
                }
                graphics.drawGlyphVector(glyphs, 48, baseline);
            }
        } finally {
            graphics.dispose();
        }
        byte[] rgb = new byte[WIDTH * HEIGHT * 3];
        int[] pixels = image.getRGB(0, 0, WIDTH, HEIGHT, null, 0, WIDTH);
        for (int index = 0; index < pixels.length; index++) {
            rgb[index * 3] = (byte) (pixels[index] >>> 16);
            rgb[index * 3 + 1] = (byte) (pixels[index] >>> 8);
            rgb[index * 3 + 2] = (byte) pixels[index];
        }
        return rgb;
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Missing or invalid " + field);
        }
    }

    private static void requireDigest(String digest) {
        if (digest == null || !digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Expected an exact lowercase SHA-256");
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
