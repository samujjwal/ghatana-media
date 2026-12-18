import com.ghatana.audio.video.vision.tracking.GreedyIouTracker;
import com.ghatana.audio.video.vision.tracking.RegionOfInterest;
import com.ghatana.audio.video.vision.tracking.SourceBox;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/** Qualification bridge to the production tracker and ROI value objects. */
public final class VisionGeometryTrackingProbe {
    private static void refused(String code, Runnable operation) {
        try {
            operation.run();
        } catch (RegionOfInterest.RoiRefusedException expected) {
            if (!code.equals(expected.code())) throw new AssertionError("Unexpected ROI refusal " + expected.code());
            return;
        }
        throw new AssertionError("Expected " + code);
    }

    private static void roiChecks() {
        refused("ROI_MALFORMED", () -> RegionOfInterest.of(0, 0, 1.5, 2));
        refused("ROI_MALFORMED", () -> RegionOfInterest.of("0", 0, 1, 2));
        refused("ROI_MALFORMED", () -> RegionOfInterest.of(0, 0, 1, null));
        refused("ROI_MALFORMED", () -> RegionOfInterest.of(Integer.MAX_VALUE, 0, 1, 1));
        refused("ROI_NEGATIVE", () -> RegionOfInterest.of(-1, 0, 1, 1));
        refused("ROI_ZERO_SIZE", () -> RegionOfInterest.of(0, 0, 0, 1));
        refused("ROI_OUT_OF_FRAME", () -> RegionOfInterest.of(639, 0, 2, 1).requireWithin(640, 480));
        var roi = RegionOfInterest.of(20, 30, 100, 80);
        roi.requireWithin(640, 480);
        var translated = new SourceBox(2, 3, 10, 11).translated(roi.x(), roi.y()).clampedToFrame(640, 480);
        if (!new SourceBox(22, 33, 10, 11).equals(translated)) throw new AssertionError("ROI translation");
        if (new SourceBox(-2, 0, 10, 10).clampedToFrame(640, 480) != null) throw new AssertionError("invalid box");
        System.out.println("ROI_OK");
    }

    public static void main(String[] args) throws Exception {
        roiChecks();
        var tracker = new GreedyIouTracker(0.30, 2);
        try (var input = new BufferedReader(new InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line; (line = input.readLine()) != null;) {
                String[] fields = line.split("\\t", -1);
                if (fields.length != 3) throw new IllegalArgumentException("Expected frame, PTS and boxes");
                int frame = Integer.parseInt(fields[0]);
                long pts = Long.parseLong(fields[1]);
                List<GreedyIouTracker.Detection> detections = new ArrayList<>();
                if (!fields[2].isEmpty()) for (String entry : fields[2].split(";")) {
                    String[] b = entry.split(",");
                    if (b.length != 4) throw new IllegalArgumentException("Expected x,y,width,height");
                    var box = new SourceBox(Double.parseDouble(b[0]), Double.parseDouble(b[1]),
                            Double.parseDouble(b[2]), Double.parseDouble(b[3]));
                    if (!box.withinFrame(640, 480)) throw new IllegalArgumentException("Box outside source");
                    detections.add(new GreedyIouTracker.Detection("bicycle", box));
                }
                tracker.update(frame, pts, detections);
            }
        }
        for (var track : tracker.tracks()) for (var observation : track.observations()) {
            var b = observation.box();
            System.out.printf(java.util.Locale.ROOT, "%s\t%d\t%d\t%s\t%s\t%s\t%s%n",
                    track.trackId(), observation.frameIndex(), observation.pts(), b.x(), b.y(), b.width(), b.height());
        }
    }
}
