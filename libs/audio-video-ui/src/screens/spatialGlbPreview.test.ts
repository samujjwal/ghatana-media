// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { readSpatialGlb, sampleSpatialGlb } from "./spatialGlbPreview";
import { DevVerifiedContent } from "./DevVerifiedContent";
import { sha256Hex } from "./devArtifactContent";

afterEach(() => { cleanup(); vi.restoreAllMocks(); });

function fixture(change?: (doc: Record<string, unknown>) => void): Uint8Array {
  const doc: Record<string, unknown> = {
    asset: { version: "2.0", generator: "Ghatana Media bounded spatial rig" },
    scene: 0, scenes: [{ nodes: [0] }],
    nodes: [
      { name: "root", translation: [0, 0, 0], rotation: [0, 0, 0, 1], children: [1] },
      { name: "child", translation: [0, 1, 0], rotation: [0, 0, 0, 1] },
    ],
    extras: { mediaSpatial: { timeEncoding: "FLOAT32_SECONDS" } },
    buffers: [{ byteLength: 32 }],
    bufferViews: [{ buffer: 0, byteOffset: 0, byteLength: 8 }, { buffer: 0, byteOffset: 8, byteLength: 24 }],
    accessors: [{ bufferView: 0, componentType: 5126, count: 2, type: "SCALAR" },
      { bufferView: 1, componentType: 5126, count: 2, type: "VEC3" }],
    animations: [{ samplers: [{ input: 0, output: 1, interpolation: "LINEAR" }],
      channels: [{ sampler: 0, target: { node: 0, path: "translation" } }] }],
  };
  change?.(doc);
  const json = new TextEncoder().encode(JSON.stringify(doc));
  const padded = Math.ceil(json.length / 4) * 4;
  const bytes = new Uint8Array(20 + padded + 8 + 32), view = new DataView(bytes.buffer);
  view.setUint32(0, 0x46546c67, true); view.setUint32(4, 2, true); view.setUint32(8, bytes.length, true);
  view.setUint32(12, padded, true); view.setUint32(16, 0x4e4f534a, true);
  bytes.fill(32, 20, 20 + padded); bytes.set(json, 20);
  view.setUint32(20 + padded, 32, true); view.setUint32(24 + padded, 0x004e4942, true);
  [0, 2, 0, 0, 0, 4, 0, 0].forEach((v, i) => view.setFloat32(28 + padded + i*4, v, true));
  return bytes;
}

describe("bounded spatial GLB preview", () => {
  it("samples actual binary animation and composes child world positions", () => {
    const model = readSpatialGlb(fixture());
    expect(model.duration).toBe(2);
    expect(sampleSpatialGlb(model, 1).map(j => j.position)).toEqual([[2, 0, 0], [2, 1, 0]]);
    expect(sampleSpatialGlb(model, 99).map(j => j.position)).toEqual([[4, 0, 0], [4, 1, 0]]);
  });
  it("refuses corrupt containers, external buffers, meshes and cyclic hierarchies", () => {
    const corrupt = fixture(); corrupt[0] = 0;
    expect(() => readSpatialGlb(corrupt)).toThrow();
    expect(() => readSpatialGlb(fixture(d => { d.buffers = [{ byteLength: 32, uri: "https://example.test" }]; }))).toThrow();
    expect(() => readSpatialGlb(fixture(d => { d.meshes = [{}]; }))).toThrow();
    expect(() => readSpatialGlb(fixture(d => { d.scenes = [{ nodes: [0, 0] }]; }))).toThrow();
    expect(() => readSpatialGlb(fixture(d => { d.nodes = [
      { name: "root", translation: [0, 0, 0], rotation: [0, 0, 0, 1], children: [1] },
      { name: "child", translation: [0, 1, 0], rotation: [0, 0, 0, 1], children: [0] },
    ]; }))).toThrow();
  });
  it("rejects invalid binary accessor bounds and duplicate animation channels", () => {
    expect(() => readSpatialGlb(fixture(d => { d.accessors = [
      { bufferView: 0, componentType: 5126, count: 2, type: "SCALAR" },
      { bufferView: 1, componentType: 5126, count: 3, type: "VEC3" },
    ]; }))).toThrow();
    expect(() => readSpatialGlb(fixture(d => { d.animations = [{
      samplers: [{ input: 0, output: 1, interpolation: "LINEAR" }],
      channels: [0, 1].map(() => ({ sampler: 0, target: { node: 0, path: "translation" } })),
    }]; }))).toThrow();
  });
  it("opens the exact verified version and samples its interactive controls", async () => {
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockReturnValue(null);
    const bytes = fixture(), sha256 = await sha256Hex(bytes);
    const readArtifactContent = vi.fn(async () => ({ status: 200, contentType: "model/gltf-binary", bytes }));
    render(React.createElement(DevVerifiedContent, {
      reader: { readArtifactContent }, kind: "glb",
      artifact: { artifactId: "spatial-1", artifactVersionId: "version-2", contentType: "model/gltf-binary", sizeBytes: bytes.length, sha256 },
    }));
    fireEvent.click(screen.getByRole("button", { name: /Preview GLB/u }));
    await waitFor(() => expect(screen.getByLabelText("Skeletal GLB inspection")).toBeTruthy());
    expect(readArtifactContent).toHaveBeenCalledWith(expect.objectContaining({ artifactVersionId: "version-2", sha256 }));
    fireEvent.change(screen.getByLabelText("Time (seconds)"), { target: { value: "1" } });
    expect(screen.getByText(/child: 2.000, 1.000, 0.000/u)).toBeTruthy();
    fireEvent.change(screen.getByLabelText("Yaw (degrees)"), { target: { value: "90" } });
    expect((screen.getByLabelText("Yaw (degrees)") as HTMLInputElement).value).toBe("90");
  });
});
