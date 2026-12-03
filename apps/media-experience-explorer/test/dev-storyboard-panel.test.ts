import { describe, expect, it } from "vitest";
import { readStoryboardRender } from "../src/dev-storyboard-panel";

const artifact = {
  artifactId: "master-1", artifactVersionId: "av1-master-1", contentType: "video/mp4",
  sha256: "a".repeat(64), sizeBytes: 200,
};
const render = { scope: "DEV_ONLY", storyboardId: "board-1", storyboardVersion: 3, renderId: artifact.artifactId, artifact };

describe("storyboard render receipt", () => {
  it("accepts registered readback for the exact storyboard and immutable output", () => {
    const receipt = readStoryboardRender(render, "board-1", 3);
    const readback = { ...render, replayed: true };
    expect(readStoryboardRender(readback, "board-1", 3, receipt)).toBe(readback);
  });

  it.each([
    { storyboardId: "board-2" },
    { storyboardVersion: 4 },
    { artifact: { ...artifact, artifactId: "master-2" } },
  ])("rejects a render from a different storyboard, version or artifact %j", (mismatch) => {
    expect(() => readStoryboardRender({ ...render, ...mismatch }, "board-1", 3)).toThrow(
      expect.objectContaining({ code: "INVALID_RESPONSE" }),
    );
  });

  it.each([
    null,
    { ...render, artifact: { ...artifact, artifactVersionId: "av1-other" } },
    { ...render, artifact: { ...artifact, sha256: "b".repeat(64) } },
    { ...render, artifact: { ...artifact, sizeBytes: 201 } },
  ])("rejects missing or different registered output metadata %j", (readback) => {
    const receipt = readStoryboardRender(render, "board-1", 3);
    expect(() => readStoryboardRender(readback, "board-1", 3, receipt)).toThrow(
      expect.objectContaining({ code: "INVALID_RESPONSE" }),
    );
  });
});
