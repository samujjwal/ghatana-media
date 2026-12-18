package com.ghatana.audio.video.vision.eval;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Descriptive readback of the frozen capped results, with one requested class per image. */
class MapEvaluatorFrozenDinoResultTest {
    private static final String MANIFEST_SHA = "be89ee2d704d636a0d2f2f89d162727e20308ed753b37a60e08c61473ca5b68a";
    private static final String RESULT_SHA = "6c9e7a29df012f26852274a3d2d9d4a7d6bab9b69fc986d09656d71a975d2adb";
    private static final double IOU = 0.5;

    private static Path pack() {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("examples/media-reference-pack/open-images-vision-followup-heldout-v1/manifest.json"))) {
            root = root.getParent();
        }
        return java.util.Objects.requireNonNull(root, "media repository root")
                .resolve("examples/media-reference-pack/open-images-vision-followup-heldout-v1");
    }

    private static JsonNode pinned(Path path, String expected) throws Exception {
        byte[] bytes = Files.readAllBytes(path);
        assertEquals(expected, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        return JsonMapper.builder().build().readTree(bytes);
    }

    private static double[] xywh(JsonNode xyxy) {
        assertEquals(4, xyxy.size());
        double x = xyxy.get(0).asDouble(), y = xyxy.get(1).asDouble();
        double right = xyxy.get(2).asDouble(), bottom = xyxy.get(3).asDouble();
        assertTrue(x >= 0 && y >= 0 && right <= 1 && bottom <= 1 && right > x && bottom > y);
        return new double[]{x, y, right - x, bottom - y};
    }

    @Test void computesRequestedClassCappedMapAtOneHalfFromFrozenOutputs() throws Exception {
        Path pack = pack();
        JsonNode manifest = pinned(pack.resolve("manifest.json"), MANIFEST_SHA);
        JsonNode result = pinned(pack.resolve("grounding-dino-capped-query-result-cpu.json"), RESULT_SHA);
        assertEquals(MANIFEST_SHA, result.path("manifestSha256").asString());
        assertEquals("SINGLE_REQUESTED_CLASS_TARGET_ANNOTATIONS_ONLY", result.path("scope").asString());
        assertEquals(IOU, manifest.path("evaluation").path("iouThreshold").asDouble());
        JsonNode sources = manifest.path("samples"), outputs = result.path("samples");
        assertEquals(8, sources.size());
        assertEquals(sources.size(), outputs.size());
        List<MapEvaluator.GroundTruth> truth = new ArrayList<>();
        List<MapEvaluator.Prediction> predictions = new ArrayList<>();
        int ignoredPredictions = 0;
        for (int i = 0; i < sources.size(); i++) {
            JsonNode source = sources.get(i), output = outputs.get(i);
            String image = source.path("imageId").asString(), label = source.path("targetLabel").asString();
            assertEquals(image, output.path("imageId").asString());
            List<double[]> eligible = new ArrayList<>(), ignored = new ArrayList<>();
            for (JsonNode annotation : source.path("boxes")) {
                boolean excluded = annotation.path("group").asBoolean() || annotation.path("inside").asBoolean()
                        || annotation.path("depiction").asBoolean();
                (excluded ? ignored : eligible).add(xywh(annotation.path("xyxy")));
            }
            // This frozen subset has one eligible annotation per requested class and image.
            assertEquals(1, eligible.size());
            truth.add(new MapEvaluator.GroundTruth(image, label, eligible.get(0)));
            List<MapEvaluator.Prediction> imagePredictions = new ArrayList<>();
            for (JsonNode detection : output.path("predictions")) {
                assertEquals(label, detection.path("label").asString());
                double score = detection.path("score").asDouble();
                assertTrue(score > 0.2);
                imagePredictions.add(new MapEvaluator.Prediction(image, label, xywh(detection.path("box")), score));
            }
            imagePredictions.sort(Comparator.comparingDouble(MapEvaluator.Prediction::confidence).reversed());
            boolean matched = false;
            for (var prediction : imagePredictions) {
                double[] box = prediction.box();
                if (!matched && MapEvaluator.iou(box, eligible.get(0)) >= IOU) {
                    matched = true;
                } else if (ignored.stream().anyMatch(excluded -> MapEvaluator.iou(box, excluded) >= IOU)) {
                    ignoredPredictions++;
                    continue;
                }
                predictions.add(prediction);
            }
        }
        assertEquals(8, truth.stream().map(MapEvaluator.GroundTruth::className).distinct().count());
        assertEquals(1, ignoredPredictions);
        assertEquals(11, predictions.size());
        var measured = MapEvaluator.computeMap(truth, predictions, IOU);
        // VOC 11-point AP at IoU 0.5 for this sparse, capped, requested-class subset.
        assertEquals(0.875, measured.mAp(), 1e-9);
        assertEquals(0.0, measured.apFor("knife"), 1e-9);
        for (String label : Arrays.asList("lamp", "fork", "spoon", "vase", "guitar", "train", "piano")) {
            assertEquals(1.0, measured.apFor(label), 1e-9);
        }
    }
}
