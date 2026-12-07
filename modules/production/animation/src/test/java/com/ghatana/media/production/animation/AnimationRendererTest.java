package com.ghatana.media.production.animation;

import com.ghatana.media.production.AnimationSpecCompiler.AnimationSpec;
import com.ghatana.media.production.AnimationSpecCompiler.PositiveRational;
import com.ghatana.media.production.AnimationSpecCompiler.StoryTime;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.w3c.dom.Node;
import org.w3c.dom.NamedNodeMap;
import java.io.ByteArrayInputStream;
import java.util.AbstractList;
import java.util.List;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnimationRendererTest {
    private static AnimationSpec spec() {
        return spec("png");
    }

    private static AnimationSpec spec(String renderingFormat) {
        return new AnimationSpec("media.declarative.value.animation-spec.v1",
                "scene/a@v1", "animation/a@v1", "operators/vector@v1", "assets/a@v1",
                List.of("curve/position@v1"),
                new StoryTime("story", "clock", "stream", "origin@v1", "2",
                        new PositiveRational("1", "100")), "render/" + renderingFormat + "@v1");
    }

    private static AnimationRenderer.Scene scene() {
        return new AnimationRenderer.Scene(32, 24, 0xff101820, List.of(
                new AnimationRenderer.Shape("moving-box", AnimationRenderer.Primitive.RECTANGLE,
                        2, 2, 8, 6, 0, 0xffff0000,
                        List.of(
                                new AnimationRenderer.Keyframe(0, 0, 0, 1, 1, 0, 1,
                                        AnimationRenderer.Easing.EASE_IN),
                                new AnimationRenderer.Keyframe(2, 10, 0, 1, 1, 0, 1,
                                        AnimationRenderer.Easing.LINEAR))),
                new AnimationRenderer.Shape("dot", AnimationRenderer.Primitive.ELLIPSE,
                        20, 10, 5, 5, 0, 0xff00ff00, List.of()),
                new AnimationRenderer.Shape("guide", AnimationRenderer.Primitive.LINE,
                        1, 20, 10, 0, 1, 0xff0000ff, List.of())));
    }

    @Test
    void checksCancellationBetweenFramesAndDoesNotReturnPartialOutput() {
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> new AnimationRenderer().render(spec(), scene(),
                new AnimationRenderer.Profile(10, 1, 3), () -> checks.incrementAndGet() >= 3))
                .isInstanceOf(CancellationException.class)
                .hasMessage("animation render cancelled");
        assertThat(checks).hasValue(3);
    }

    @Test
    void rendersDeterministicDecodablePngFramesWithGoldenPixelsCurvesAndExactClocks() throws Exception {
        var renderer = new AnimationRenderer();
        var profile = new AnimationRenderer.Profile(10, 1, 3);
        var first = renderer.render(spec(), scene(), profile);
        var repeated = renderer.render(spec(), scene(), profile);

        assertThat(first.plan().sceneGraphRef()).isEqualTo("scene/a@v1");
        assertThat(first.frames()).hasSize(3);
        for (int index = 0; index < first.frames().size(); index++) {
            var frame = first.frames().get(index);
            assertThat(frame.png()).containsExactly(repeated.frames().get(index).png());
            var decoded = ImageIO.read(new ByteArrayInputStream(frame.png()));
            assertThat(decoded).isNotNull();
            assertThat(decoded.getWidth()).isEqualTo(32);
            assertThat(decoded.getHeight()).isEqualTo(24);
            assertThat(decoded.getRGB(0, 0)).isEqualTo(0xff101820);
            assertThat(decoded.getRGB(22, 12)).isEqualTo(0xff00ff00);
            assertThat(decoded.getRGB(5, 20)).isEqualTo(0xff0000ff);
        }

        assertThat(ImageIO.read(new ByteArrayInputStream(first.frames().get(0).png())).getRGB(3, 3))
                .isEqualTo(0xffff0000);
        assertThat(ImageIO.read(new ByteArrayInputStream(first.frames().get(1).png())).getRGB(8, 3))
                .isEqualTo(0xffff0000); // Ease-in midpoint shifts the rectangle 2.5 pixels.
        assertThat(first.frames().get(1).ptsNumerator()).isEqualTo("1");
        assertThat(first.frames().get(1).ptsDenominator()).isEqualTo("10");
        assertThat(first.frames().get(1).storyTicksNumerator()).isEqualTo("12");
        assertThat(first.frames().get(1).storyTicksDenominator()).isEqualTo("1");
        byte[] exposed = first.frames().get(0).png();
        exposed[0] = 0;
        assertThat(first.frames().get(0).png()[0]).isEqualTo((byte) 0x89);
    }

    @Test
    void samplesLinearAndEasedCurvesAtExactEndpointsAndInterior() {
        var keys = List.of(
                new AnimationRenderer.Keyframe(0, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.EASE_IN),
                new AnimationRenderer.Keyframe(10, 100, 50, 3, 1, 90, 0.5, AnimationRenderer.Easing.LINEAR));
        assertThat(AnimationRenderer.sample(keys, 0).x()).isEqualTo(0);
        var midpoint = AnimationRenderer.sample(keys, 5);
        assertThat(midpoint.x()).isEqualTo(25);
        assertThat(midpoint.y()).isEqualTo(12.5);
        assertThat(midpoint.scaleX()).isEqualTo(1.5);
        assertThat(midpoint.rotationDegrees()).isEqualTo(22.5);
        assertThat(midpoint.opacity()).isEqualTo(0.875);
        assertThat(AnimationRenderer.sample(keys, 10).x()).isEqualTo(100);
    }

    @Test
    void samplesEasingCurvesAtTheirDefinedGoldenCurvePoints() {
        var easeIn = List.of(
                new AnimationRenderer.Keyframe(0, 0, 0, 1, 1, 0, 0.2, AnimationRenderer.Easing.EASE_IN),
                new AnimationRenderer.Keyframe(8, 8, 16, 5, 9, 360, 1, AnimationRenderer.Easing.LINEAR));
        var easeOut = List.of(
                new AnimationRenderer.Keyframe(0, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.EASE_OUT),
                new AnimationRenderer.Keyframe(8, 8, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR));
        var easeInOut = List.of(
                new AnimationRenderer.Keyframe(0, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.EASE_IN_OUT),
                new AnimationRenderer.Keyframe(8, 8, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR));

        var easeInQuarter = AnimationRenderer.sample(easeIn, 2);
        assertThat(easeInQuarter.x()).isEqualTo(0.5);
        assertThat(easeInQuarter.y()).isEqualTo(1.0);
        assertThat(easeInQuarter.scaleX()).isEqualTo(1.25);
        assertThat(easeInQuarter.scaleY()).isEqualTo(1.5);
        assertThat(easeInQuarter.rotationDegrees()).isEqualTo(22.5);
        assertThat(easeInQuarter.opacity()).isEqualTo(0.25);
        assertThat(AnimationRenderer.sample(easeOut, 2).x()).isEqualTo(3.5);
        assertThat(AnimationRenderer.sample(easeInOut, 2).x()).isEqualTo(1.0);
        assertThat(AnimationRenderer.sample(easeInOut, 6).x()).isEqualTo(7.0);
    }

    @Test
    void publicSamplerBoundsActualKeyframeIteration() {
        var key = new AnimationRenderer.Keyframe(0, 7, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR);
        assertThatThrownBy(() -> AnimationRenderer.sample(
                underreportedList(0, AnimationRenderer.MAX_KEYFRAMES_PER_SHAPE + 1, key), 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("keys");
        assertThatThrownBy(() -> AnimationRenderer.sample(
                declaredOversizedList(AnimationRenderer.MAX_KEYFRAMES_PER_SHAPE + 1), 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("keys");
        assertThat(AnimationRenderer.sample(List.of(key), 0).x()).isEqualTo(7);
    }

    @Test
    void publicTransformRejectsNonFiniteAndOutOfRangeValues() {
        assertThatThrownBy(() -> new AnimationRenderer.Transform(Double.NaN, 0, 1, 1, 0, 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("finite");
        assertThatThrownBy(() -> new AnimationRenderer.Transform(0, 0, 65, 1, 0, 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("scale");
        assertThatThrownBy(() -> new AnimationRenderer.Transform(0, 0, 1, 1, 0, 1.01))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("opacity");
        assertThat(new AnimationRenderer.Transform(8_192, -8_192, 64, 0, 36_000, 0).x())
                .isEqualTo(8_192);
    }

    @Test
    void rejectsLineStrokeThatUnderflowsAtTheRasterBoundary() {
        assertThatThrownBy(() -> new AnimationRenderer.Shape("subpixel-line", AnimationRenderer.Primitive.LINE,
                0, 0, 1, 1, Double.MIN_VALUE, 0xffffffff, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive float");
    }

    @Test
    void rejectsMalformedCurvesDimensionsAndExcessiveRasterWorkBeforeRendering() {
        assertThatThrownBy(() -> new AnimationRenderer.Keyframe(0, Double.NaN, 0,
                1, 1, 0, 1, AnimationRenderer.Easing.LINEAR))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("finite");
        assertThatThrownBy(() -> new AnimationRenderer.Scene(2_049, 1, 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("dimensions");
        assertThatThrownBy(() -> new AnimationRenderer.Profile(24, 1, AnimationRenderer.MAX_FRAMES + 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("frameCount");
        assertThatThrownBy(() -> new AnimationRenderer().render(spec(),
                new AnimationRenderer.Scene(2_048, 2_048, 0, List.of()),
                new AnimationRenderer.Profile(24, 1, 9)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("pixel budget");
    }

    @Test
    void recordBoundariesRejectDeclaredAndUnderreportedOversizedLists() {
        var key = new AnimationRenderer.Keyframe(0, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR);
        assertThatThrownBy(() -> new AnimationRenderer.Shape("too-many-keys", AnimationRenderer.Primitive.RECTANGLE,
                0, 0, 1, 1, 0, 0xffffffff,
                underreportedList(0, AnimationRenderer.MAX_KEYFRAMES_PER_SHAPE + 1, key)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("keyframes");
        assertThatThrownBy(() -> new AnimationRenderer.Shape("declared-too-many-keys", AnimationRenderer.Primitive.RECTANGLE,
                0, 0, 1, 1, 0, 0xffffffff,
                declaredOversizedList(AnimationRenderer.MAX_KEYFRAMES_PER_SHAPE + 1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("keyframes");

        var shape = new AnimationRenderer.Shape("s", AnimationRenderer.Primitive.RECTANGLE,
                0, 0, 1, 1, 0, 0xffffffff, List.of());
        var field = new AnimationRenderer.ParticleField("p", 1, 1, 0, 0, 1, 1, 1, 0xffffffff);
        var asset = new AnimationRenderer.RasterAsset("a", 1, 1, new int[] { 0xffffffff });
        assertThatThrownBy(() -> new AnimationRenderer.Scene(2, 2, 0,
                underreportedList(0, AnimationRenderer.MAX_SHAPES + 1, shape)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("shapes");
        assertThatThrownBy(() -> new AnimationRenderer.Scene(2, 2, 0, List.of(),
                underreportedList(0, AnimationRenderer.MAX_PARTICLE_FIELDS + 1, field)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("particleFields");
        assertThatThrownBy(() -> new AnimationRenderer.Scene(2, 2, 0, List.of(), List.of(),
                underreportedList(0, AnimationRenderer.MAX_RASTER_ASSETS + 1, asset)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("assets");
    }

    @Test
    void directFrameAndEncodedAnimationValuesRespectOutputCeilings() {
        assertThatThrownBy(() -> new AnimationRenderer.Frame(AnimationRenderer.MAX_FRAMES, "0", "1", "0", "1",
                new byte[] { 1 }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("index");
        assertThatThrownBy(() -> new AnimationRenderer.Frame(0, "0", "1", "0", "1",
                new byte[AnimationRenderer.MAX_ENCODED_FRAME_BYTES + 1]))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("PNG bytes");

        var plan = new AnimationRenderer().render(spec(), new AnimationRenderer.Scene(2, 2, 0, List.of()),
                new AnimationRenderer.Profile(10, 1, 1)).plan();
        assertThatThrownBy(() -> new AnimationRenderer.EncodedAnimation(plan, "gif", 10, 1, 10,
                AnimationRenderer.MAX_FRAMES + 1, List.of(), "0".repeat(64), new byte[] { 1 }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("metadata");
        var time = new AnimationRenderer.FrameTime(0, "0", "1", "2", "1");
        assertThatThrownBy(() -> new AnimationRenderer.EncodedAnimation(plan, "gif", 10, 1, 10,
                AnimationRenderer.MAX_FRAMES, underreportedList(AnimationRenderer.MAX_FRAMES,
                        AnimationRenderer.MAX_FRAMES + 1, time), "0".repeat(64), new byte[] { 1 }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("frameTimes");
        assertThatThrownBy(() -> new AnimationRenderer.EncodedAnimation(plan, "gif", 10, 1, 10,
                1, List.of(time), "0".repeat(64), new byte[AnimationRenderer.MAX_ENCODED_ANIMATION_BYTES + 1]))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bytes");
    }

    @Test
    void frameClockValuesAndEncodedCadenceMustBeExactAndBounded() {
        assertThatThrownBy(() -> new AnimationRenderer.FrameTime(AnimationRenderer.MAX_FRAMES,
                "0", "1", "0", "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("index");
        assertThatThrownBy(() -> new AnimationRenderer.FrameTime(0,
                "0", "0", "0", "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("denominator");
        assertThatThrownBy(() -> new AnimationRenderer.FrameTime(0,
                "not-an-integer", "1", "0", "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("integer");
        assertThatThrownBy(() -> new AnimationRenderer.Frame(0,
                "-1", "1", "0", "1", new byte[] { 1 }))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nonnegative");
        assertThatThrownBy(() -> new AnimationRenderer.FrameTime(0,
                "0", "1", "9".repeat(65), "1"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bounded");

        var renderer = new AnimationRenderer();
        var profile = new AnimationRenderer.Profile(10, 1, 3);
        var encoded = renderer.renderAnimated(spec("gif"), scene(), profile,
                AnimationRenderer.AnimatedFormat.GIF).encoded().orElseThrow();
        assertThatThrownBy(() -> new AnimationRenderer.EncodedAnimation(encoded.plan(), "gif",
                10, 1, 9, encoded.frameCount(), encoded.frameTimes(), encoded.sha256(), encoded.bytes()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("frame delay");

        var wrongPts = new java.util.ArrayList<>(encoded.frameTimes());
        var second = wrongPts.get(1);
        wrongPts.set(1, new AnimationRenderer.FrameTime(1,
                "2", "10", second.storyTicksNumerator(), second.storyTicksDenominator()));
        assertThatThrownBy(() -> new AnimationRenderer.EncodedAnimation(encoded.plan(), "gif",
                10, 1, 10, encoded.frameCount(), wrongPts, encoded.sha256(), encoded.bytes()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("PTS");

        var wrongStoryTime = new java.util.ArrayList<>(encoded.frameTimes());
        wrongStoryTime.set(1, new AnimationRenderer.FrameTime(1, "1", "10", "13", "1"));
        assertThatThrownBy(() -> new AnimationRenderer.EncodedAnimation(encoded.plan(), "gif",
                10, 1, 10, encoded.frameCount(), wrongStoryTime, encoded.sha256(), encoded.bytes()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("story ticks");
    }

    private static <T> List<T> underreportedList(int reportedSize, int actualSize, T value) {
        return new AbstractList<>() {
            @Override public T get(int index) { throw new UnsupportedOperationException(); }
            @Override public int size() { return reportedSize; }
            @Override public Iterator<T> iterator() {
                return new Iterator<>() {
                    private int next;
                    @Override public boolean hasNext() { return next < actualSize; }
                    @Override public T next() {
                        if (!hasNext()) throw new NoSuchElementException();
                        next++;
                        return value;
                    }
                };
            }
        };
    }

    private static <T> List<T> declaredOversizedList(int size) {
        return new AbstractList<>() {
            @Override public T get(int index) { throw new UnsupportedOperationException(); }
            @Override public int size() { return size; }
        };
    }

    @Test
    void rejectsDuplicateShapeIdsOutOfRangeKeysAndUnsortedKeys() {
        var box = new AnimationRenderer.Shape("same", AnimationRenderer.Primitive.RECTANGLE,
                0, 0, 1, 1, 0, 0xffffffff, List.of());
        assertThatThrownBy(() -> new AnimationRenderer.Scene(4, 4, 0, List.of(box, box)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unique");
        var lateKey = new AnimationRenderer.Shape("late", AnimationRenderer.Primitive.RECTANGLE,
                0, 0, 1, 1, 0, 0xffffffff,
                List.of(new AnimationRenderer.Keyframe(2, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR)));
        assertThatThrownBy(() -> new AnimationRenderer().render(spec(),
                new AnimationRenderer.Scene(4, 4, 0, List.of(lateKey)), new AnimationRenderer.Profile(24, 1, 2)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("less than profile.frameCount");
        assertThatThrownBy(() -> new AnimationRenderer.Scene(4, 4, 0, List.of(
                new AnimationRenderer.Shape("unsorted", AnimationRenderer.Primitive.RECTANGLE,
                        0, 0, 1, 1, 0, 0xffffffff, List.of(
                                new AnimationRenderer.Keyframe(2, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR),
                                new AnimationRenderer.Keyframe(1, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR))))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("strictly increasing");
    }

    @Test
    void rendersSeededProceduralParticlesDeterministicallyAndBoundsTotalDraws() throws Exception {
        var field = new AnimationRenderer.ParticleField("stars", 42L, 80,
                2, 2, 28, 20, 1.5, 0xffffffff);
        var particleScene = new AnimationRenderer.Scene(32, 24, 0xff000000, List.of(), List.of(field));
        var renderer = new AnimationRenderer();
        var profile = new AnimationRenderer.Profile(24, 1, 2);
        var first = renderer.render(spec(), particleScene, profile);
        var again = renderer.render(spec(), particleScene, profile);
        assertThat(first.frames().get(0).png()).containsExactly(again.frames().get(0).png());

        var decoded = ImageIO.read(new ByteArrayInputStream(first.frames().get(0).png()));
        long litPixels = 0;
        for (int y = 0; y < decoded.getHeight(); y++) {
            for (int x = 0; x < decoded.getWidth(); x++) {
                if (decoded.getRGB(x, y) != 0xff000000) {
                    litPixels++;
                }
            }
        }
        assertThat(litPixels).isPositive();

        var largeField = new AnimationRenderer.ParticleField("many-stars", 42L, 5_000,
                0, 0, 32, 24, 1, 0xffffffff);
        assertThatThrownBy(() -> renderer.render(spec(),
                new AnimationRenderer.Scene(32, 24, 0, List.of(), List.of(largeField)),
                new AnimationRenderer.Profile(24, 1, 240)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("procedural draw budget");
    }

    @Test
    void rendersTypedInMemoryRasterAssetsWithNearestNeighborPixelsAndRejectsUnresolvedRefs() throws Exception {
        int[] sourcePixels = { 0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff };
        var asset = new AnimationRenderer.RasterAsset("logo", 2, 2, sourcePixels);
        sourcePixels[0] = 0xff000000;
        assertThat(asset.argbPixels()[0]).isEqualTo(0xffff0000);
        int[] exposedPixels = asset.argbPixels();
        exposedPixels[0] = 0xff000000;

        var imageShape = new AnimationRenderer.Shape("logo-shape", AnimationRenderer.Primitive.RASTER_ASSET,
                1, 1, 4, 4, 0, 0xffffffff, List.of(), "logo");
        var imageScene = new AnimationRenderer.Scene(6, 6, 0xff101820, List.of(imageShape), List.of(), List.of(asset));
        var rendered = new AnimationRenderer().render(spec(), imageScene, new AnimationRenderer.Profile(10, 1, 3));
        assertThat(rendered.frames()).hasSize(3);
        for (var frame : rendered.frames()) {
            var decoded = ImageIO.read(new ByteArrayInputStream(frame.png()));
            assertThat(decoded.getRGB(1, 1)).isEqualTo(0xffff0000);
            assertThat(decoded.getRGB(4, 1)).isEqualTo(0xff00ff00);
            assertThat(decoded.getRGB(1, 4)).isEqualTo(0xff0000ff);
            assertThat(decoded.getRGB(4, 4)).isEqualTo(0xffffffff);
        }

        assertThatThrownBy(() -> new AnimationRenderer.Scene(6, 6, 0, List.of(imageShape)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unresolved raster asset");
        assertThatThrownBy(() -> new AnimationRenderer.RasterAsset("bad", 2, 2, new int[3]))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("pixel count");
    }

    @Test
    void compositesTransparentRasterPixelsOverEarlierShapesInSceneOrder() throws Exception {
        var base = new AnimationRenderer.Shape("blue-base", AnimationRenderer.Primitive.RECTANGLE,
                1, 1, 2, 1, 0, 0xff0000ff, List.of());
        var overlay = new AnimationRenderer.Shape("rgba-overlay", AnimationRenderer.Primitive.RASTER_ASSET,
                1, 1, 2, 1, 0, 0xffffffff, List.of(), "rgba");
        var asset = new AnimationRenderer.RasterAsset("rgba", 2, 1,
                new int[] { 0x00ffffff, 0x80ff0000 });
        var profile = new AnimationRenderer.Profile(10, 1, 1);
        var renderer = new AnimationRenderer();

        var rasterOnTop = ImageIO.read(new ByteArrayInputStream(renderer.render(spec(),
                new AnimationRenderer.Scene(4, 3, 0xff101820, List.of(base, overlay), List.of(), List.of(asset)), profile)
                .frames().getFirst().png()));
        assertThat(rasterOnTop.getRGB(1, 1)).isEqualTo(0xff0000ff); // Transparent white reveals the vector below.
        assertThat(rasterOnTop.getRGB(2, 1)).isEqualTo(0xff80007f); // Half-alpha red over blue.

        var vectorOnTop = ImageIO.read(new ByteArrayInputStream(renderer.render(spec(),
                new AnimationRenderer.Scene(4, 3, 0xff101820, List.of(overlay, base), List.of(), List.of(asset)), profile)
                .frames().getFirst().png()));
        assertThat(vectorOnTop.getRGB(1, 1)).isEqualTo(0xff0000ff);
        assertThat(vectorOnTop.getRGB(2, 1)).isEqualTo(0xff0000ff); // Reversing the list puts the vector on top.
    }

    @Test
    void rasterAssetShapeRequiresAnAssetId() {
        assertThatThrownBy(() -> new AnimationRenderer.Shape("unbound-logo", AnimationRenderer.Primitive.RASTER_ASSET,
                0, 0, 1, 1, 0, 0xffffffff, List.of(), null))
                .isInstanceOf(NullPointerException.class).hasMessage("shape.assetId");
    }

    @Test
    void rasterAndVectorShapesApplyTheSameCenterBasedKeyframeTransform() throws Exception {
        var keyframes = List.of(new AnimationRenderer.Keyframe(0, 0, 0, 2, 1, 0, 1,
                AnimationRenderer.Easing.LINEAR));
        var vector = new AnimationRenderer.Shape("vector", AnimationRenderer.Primitive.RECTANGLE,
                2, 1, 2, 2, 0, 0xffff0000, keyframes);
        var asset = new AnimationRenderer.RasterAsset("red", 2, 2, new int[] {
                0xffff0000, 0xffff0000, 0xffff0000, 0xffff0000
        });
        var raster = new AnimationRenderer.Shape("raster", AnimationRenderer.Primitive.RASTER_ASSET,
                2, 1, 2, 2, 0, 0xffffffff, keyframes, "red");
        var profile = new AnimationRenderer.Profile(10, 1, 1);
        var renderer = new AnimationRenderer();
        var vectorImage = ImageIO.read(new ByteArrayInputStream(renderer.render(spec(),
                new AnimationRenderer.Scene(8, 4, 0xff000000, List.of(vector)), profile)
                .frames().get(0).png()));
        var rasterImage = ImageIO.read(new ByteArrayInputStream(renderer.render(spec(),
                new AnimationRenderer.Scene(8, 4, 0xff000000, List.of(raster), List.of(), List.of(asset)), profile)
                .frames().get(0).png()));

        for (int y = 0; y < vectorImage.getHeight(); y++) {
            for (int x = 0; x < vectorImage.getWidth(); x++) {
                assertThat(rasterImage.getRGB(x, y))
                        .as("raster/vector pixel at (%s,%s)", x, y)
                        .isEqualTo(vectorImage.getRGB(x, y));
            }
        }
        assertThat(rasterImage.getRGB(1, 1)).isEqualTo(0xffff0000);
        assertThat(rasterImage.getRGB(5, 1)).isEqualTo(0xff000000);
    }

    @Test
    void rasterAssetsPreserveFractionalPixelGeometryLikeVectorShapes() throws Exception {
        var vector = new AnimationRenderer.Shape("vector-fractional", AnimationRenderer.Primitive.RECTANGLE,
                2.25, 1.25, 2.25, 1.75, 0, 0xffff0000, List.of());
        var asset = new AnimationRenderer.RasterAsset("fractional-red", 2, 2, new int[] {
                0xffff0000, 0xffff0000, 0xffff0000, 0xffff0000
        });
        var raster = new AnimationRenderer.Shape("raster-fractional", AnimationRenderer.Primitive.RASTER_ASSET,
                2.25, 1.25, 2.25, 1.75, 0, 0xffffffff, List.of(), "fractional-red");
        var profile = new AnimationRenderer.Profile(10, 1, 1);
        var renderer = new AnimationRenderer();
        var vectorImage = ImageIO.read(new ByteArrayInputStream(renderer.render(spec(),
                new AnimationRenderer.Scene(8, 4, 0xff000000, List.of(vector)), profile)
                .frames().get(0).png()));
        var rasterImage = ImageIO.read(new ByteArrayInputStream(renderer.render(spec(),
                new AnimationRenderer.Scene(8, 4, 0xff000000, List.of(raster), List.of(), List.of(asset)), profile)
                .frames().get(0).png()));

        for (int y = 0; y < vectorImage.getHeight(); y++) {
            for (int x = 0; x < vectorImage.getWidth(); x++) {
                assertThat(rasterImage.getRGB(x, y))
                        .as("fractional raster/vector pixel at (%s,%s)", x, y)
                        .isEqualTo(vectorImage.getRGB(x, y));
            }
        }
        assertThat(rasterImage.getRGB(5, 1)).isEqualTo(0xff000000);
    }

    @Test
    void rejectsStoryClockOverflowInsteadOfWrappingFrameTimestamps() {
        var boundarySpec = new AnimationSpec("media.declarative.value.animation-spec.v1",
                "scene/a@v1", "animation/a@v1", "operators/vector@v1", "assets/a@v1",
                List.of(),
                new StoryTime("story", "clock", "stream", "origin@v1", Long.toString(Long.MAX_VALUE),
                        new PositiveRational("1", "1")), "render/png@v1");
        assertThatThrownBy(() -> new AnimationRenderer().render(boundarySpec,
                new AnimationRenderer.Scene(2, 2, 0, List.of()),
                new AnimationRenderer.Profile(1, 1, 2)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("signed-int64");
    }

    @Test
    void exportsDeterministicAnimatedGifWithExactCadenceAndDecoderGoldenFrames() throws Exception {
        var spec = spec("gif");
        var animatedScene = new AnimationRenderer.Scene(4, 2, 0xff000000, List.of(
                new AnimationRenderer.Shape("moving-pixel", AnimationRenderer.Primitive.RECTANGLE,
                        0, 0, 1, 1, 0, 0xffff0000,
                        List.of(
                                new AnimationRenderer.Keyframe(0, 0, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR),
                                new AnimationRenderer.Keyframe(2, 2, 0, 1, 1, 0, 1, AnimationRenderer.Easing.LINEAR)))));
        var profile = new AnimationRenderer.Profile(10, 1, 3);
        var renderer = new AnimationRenderer();
        var first = renderer.renderAnimated(spec, animatedScene, profile, AnimationRenderer.AnimatedFormat.GIF);
        var repeated = renderer.renderAnimated(spec, animatedScene, profile, AnimationRenderer.AnimatedFormat.GIF);

        assertThat(first.status()).isEqualTo(AnimationRenderer.ExportStatus.ENCODED);
        var encoded = first.encoded().orElseThrow();
        assertThat(encoded.format()).isEqualTo("gif");
        assertThat(encoded.plan().renderingRef()).isEqualTo("render/gif@v1");
        assertThat(encoded.framesPerSecondNumerator()).isEqualTo(10);
        assertThat(encoded.framesPerSecondDenominator()).isEqualTo(1);
        assertThat(encoded.frameDelayCentiseconds()).isEqualTo(10);
        assertThat(encoded.frameCount()).isEqualTo(3);
        assertThat(encoded.frameTimes()).extracting(AnimationRenderer.FrameTime::ptsNumerator).containsExactly("0", "1", "1");
        assertThat(encoded.frameTimes()).extracting(AnimationRenderer.FrameTime::ptsDenominator).containsExactly("1", "10", "5");
        assertThat(encoded.frameTimes().get(1).storyTicksNumerator()).isEqualTo("12");
        assertThat(encoded.frameTimes().get(1).storyTicksDenominator()).isEqualTo("1");
        assertThat(encoded.bytes()).containsExactly(repeated.encoded().orElseThrow().bytes());
        assertThat(encoded.sha256()).hasSize(64);

        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
        assertThat(readers.hasNext()).isTrue();
        ImageReader reader = readers.next();
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(encoded.bytes()))) {
            reader.setInput(input, false, false);
            assertThat(reader.getNumImages(true)).isEqualTo(3);
            for (int index = 0; index < 3; index++) {
                var decoded = reader.read(index);
                assertThat(decoded.getWidth()).isEqualTo(4);
                assertThat(decoded.getHeight()).isEqualTo(2);
                assertThat(decoded.getRGB(index, 0)).isEqualTo(0xffff0000);
                assertThat(decoded.getRGB(3, 1)).isEqualTo(0xff000000);
                var metadata = reader.getImageMetadata(index);
                Node root = metadata.getAsTree("javax_imageio_gif_image_1.0");
                Node control = findNode(root, "GraphicControlExtension");
                NamedNodeMap attributes = control.getAttributes();
                assertThat(attributes.getNamedItem("delayTime").getNodeValue()).isEqualTo("10");
                decoded.flush();
            }
        } finally {
            reader.dispose();
        }
    }

    @Test
    void unsupportedCodecAndUnrepresentableGifFrameRateReturnTypedUnavailableOutcomes() {
        var scene = new AnimationRenderer.Scene(2, 2, 0xff000000, List.of());
        var renderer = new AnimationRenderer();
        var unsupported = renderer.renderAnimated(spec("webp"), scene, new AnimationRenderer.Profile(10, 1, 2),
                AnimationRenderer.AnimatedFormat.WEBP);
        assertThat(unsupported.status()).isEqualTo(AnimationRenderer.ExportStatus.UNSUPPORTED_CODEC);
        assertThat(unsupported.failure()).contains(AnimationRenderer.ExportFailure.CODEC_NOT_SUPPORTED);
        assertThat(unsupported.encoded()).isEmpty();

        var inexactRate = renderer.renderAnimated(spec("gif"), scene, new AnimationRenderer.Profile(24, 1, 2),
                AnimationRenderer.AnimatedFormat.GIF);
        assertThat(inexactRate.status()).isEqualTo(AnimationRenderer.ExportStatus.UNSUPPORTED_FRAME_RATE);
        assertThat(inexactRate.failure()).contains(AnimationRenderer.ExportFailure.FRAME_RATE_NOT_EXACTLY_REPRESENTABLE);
        assertThat(inexactRate.encoded()).isEmpty();
    }

    @Test
    void animationExportRejectsEveryMismatchedFailureStatusPair() {
        var expectedFailures = java.util.Map.of(
                AnimationRenderer.ExportStatus.UNSUPPORTED_CODEC, AnimationRenderer.ExportFailure.CODEC_NOT_SUPPORTED,
                AnimationRenderer.ExportStatus.UNSUPPORTED_FRAME_RATE,
                AnimationRenderer.ExportFailure.FRAME_RATE_NOT_EXACTLY_REPRESENTABLE,
                AnimationRenderer.ExportStatus.CODEC_UNAVAILABLE,
                AnimationRenderer.ExportFailure.CODEC_PROVIDER_UNAVAILABLE,
                AnimationRenderer.ExportStatus.ENCODING_FAILED, AnimationRenderer.ExportFailure.ENCODING_FAILED);

        for (var entry : expectedFailures.entrySet()) {
            for (var failure : AnimationRenderer.ExportFailure.values()) {
                if (failure == entry.getValue()) continue;
                assertThatThrownBy(() -> new AnimationRenderer.AnimationExport(entry.getKey(),
                        java.util.Optional.of(failure), java.util.Optional.empty()))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("export status and failure do not match");
            }
        }
    }

    private static Node findNode(Node root, String name) {
        if (name.equals(root.getNodeName())) return root;
        for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            Node match = findNode(child, name);
            if (match != null) return match;
        }
        return null;
    }
}
