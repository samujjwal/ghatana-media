import type { RigGlbDocument } from "./dev-rig-glb";

type Vec3 = [number, number, number];
type Quaternion = [number, number, number, number];
type Bytes = Float32Array<ArrayBuffer>;
interface Node {
  parent: number;
  position: Vec3;
  rotation: Quaternion;
  tracks: Partial<Record<"translation" | "rotation", Track>>;
}
interface Track { readonly times: Bytes; readonly values: Bytes; readonly width: number }
export interface RigPreview { readonly nodes: readonly Node[]; readonly seconds: number; readonly radius: number }

const unsupported = (): never => { throw new TypeError("Unsupported rig GLB preview"); };
const index = (value: unknown, length: number): number =>
  typeof value === "number" && Number.isInteger(value) && value >= 0 && value < length ? value : unsupported();
const vector = <T extends Vec3 | Quaternion>(value: unknown, width: number): T =>
  Array.isArray(value) && value.length === width && value.every(Number.isFinite) ? value as T : unsupported();

function quaternion(value: Quaternion): Quaternion {
  const size = Math.hypot(...value);
  if (Math.abs(size - 1) > 0.001) return unsupported();
  return value.map((element) => element / size) as Quaternion;
}

/** Decodes only the local exporter's bounded skeleton and tightly packed FLOAT32 animation channels. */
export function readRigPreview(bytes: Uint8Array, document: RigGlbDocument): RigPreview {
  // The container has already passed the header, chunk and render-manifest checks.
  const root = document as RigGlbDocument & Record<string, any>;
  if (root.asset?.generator !== "Ghatana Media bounded spatial rig" || root.scene !== 0 || root.scenes?.length !== 1
    || root.extensions !== undefined || root.extensionsRequired !== undefined || root.meshes !== undefined || root.skins !== undefined
    || root.cameras !== undefined || root.nodes.length < 1 || root.nodes.length > 16) return unsupported();
  const nodes: Node[] = root.nodes.map((entry) => {
    const node = entry as typeof entry & Record<string, unknown>;
    if (!node || ["mesh", "skin", "camera", "matrix", "scale", "extensions"].some((key) => Object.hasOwn(node, key))) {
      return unsupported();
    }
    return { parent: -1, position: vector<Vec3>(node.translation, 3), rotation: quaternion(vector<Quaternion>(node.rotation, 4)), tracks: {} };
  });
  root.nodes.forEach((entry, parent) => {
    const { children = [] } = entry as typeof entry & { children?: unknown };
    if (!Array.isArray(children) || children.length >= nodes.length) return unsupported();
    for (const child of children) {
      const node = nodes[index(child, nodes.length)]!;
      if (node.parent !== -1) return unsupported();
      node.parent = parent;
    }
  });
  const roots = root.scenes[0]?.nodes;
  if (!Array.isArray(roots) || roots.length !== nodes.filter((node) => node.parent === -1).length
    || new Set(roots).size !== roots.length || !roots.every((entry) => nodes[index(entry, nodes.length)]!.parent === -1)) {
    return unsupported();
  }
  for (const node of nodes) {
    let remaining = nodes.length;
    for (let parent = node.parent; parent !== -1; parent = nodes[parent]!.parent) if (--remaining <= 0) return unsupported();
  }

  let seconds = 0;
  if (root.animations !== undefined) {
    if (root.animations.length !== 1 || !Array.isArray(root.accessors) || !Array.isArray(root.bufferViews)) return unsupported();
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const binaryStart = 28 + view.getUint32(12, true);
    const binaryLength = root.buffers?.[0]?.byteLength;
    const animation = root.animations[0] as unknown as { channels: unknown[]; samplers: unknown[] };
    if (!Array.isArray(animation?.channels) || !Array.isArray(animation.samplers)
      || !animation.channels.length || animation.channels.length > nodes.length * 2) return unsupported();

    const readAccessor = (accessorId: unknown, width: number): Bytes => {
      const access = root.accessors[index(accessorId, root.accessors.length)];
      const buffer = root.bufferViews[index(access?.bufferView, root.bufferViews.length)];
      const count = access?.count;
      const offset = buffer?.byteOffset;
      if (access?.type !== ({ 1: "SCALAR", 3: "VEC3", 4: "VEC4" } as Record<number, string>)[width]
        || access.componentType !== 5126 || access.sparse || access.normalized || (access.byteOffset ?? 0) !== 0
        || !Number.isInteger(count) || count < 1 || count > 64 || buffer?.buffer !== 0 || buffer.byteStride !== undefined
        || !Number.isSafeInteger(offset) || offset < 0 || offset % 4 !== 0
        || buffer.byteLength !== count * width * 4 || offset + buffer.byteLength > binaryLength
        || binaryStart + offset + buffer.byteLength > bytes.byteLength) return unsupported();
      const values = new Float32Array(count * width);
      for (let i = 0; i < values.length; i++) values[i] = view.getFloat32(binaryStart + offset + i * 4, true);
      if (!values.every(Number.isFinite)) return unsupported();
      return values;
    };

    for (const channel of animation.channels as Record<string, any>[]) {
      const { node: target, path } = channel?.target ?? {};
      const node = nodes[index(target, nodes.length)]!;
      if (path !== "translation" && path !== "rotation") return unsupported();
      const key: "translation" | "rotation" = path;
      const sampler = animation.samplers[index(channel.sampler, animation.samplers.length)] as Record<string, unknown> | null;
      if (node.tracks[key] || sampler?.interpolation !== "LINEAR") return unsupported();
      const width = key === "translation" ? 3 : 4;
      const times = readAccessor(sampler.input, 1);
      const values = readAccessor(sampler.output, width);
      if (times[0]! < 0 || times.some((time, i) => i > 0 && time <= times[i - 1]!) || values.length !== times.length * width) return unsupported();
      if (key === "rotation") for (let i = 0; i < values.length; i += 4) {
        values.set(quaternion(Array.from(values.subarray(i, i + 4)) as Quaternion), i);
      }
      seconds = Math.max(seconds, times[times.length - 1]!);
      node.tracks[key] = { times, values, width };
    }
  }

  // A stable framing radius bounds every interpolated world position, since rotations preserve length.
  let radius = 0;
  for (const node of nodes) {
    let local = Math.hypot(...node.position);
    const positions = node.tracks.translation?.values;
    if (positions) for (let i = 0; i < positions.length; i += 3) {
      local = Math.max(local, Math.hypot(positions[i]!, positions[i + 1]!, positions[i + 2]!));
    }
    radius += local;
  }
  return { nodes, seconds, radius: radius || 1 };
}

function sample(track: Track | undefined, time: number, rest: Vec3, rotation: false): Vec3;
function sample(track: Track | undefined, time: number, rest: Quaternion, rotation: true): Quaternion;
function sample(track: Track | undefined, time: number, rest: Vec3 | Quaternion, rotation: boolean): Vec3 | Quaternion {
  if (!track) return rest;
  const { times, values, width } = track;
  const get = (index: number) => Array.from(values.subarray(index * width, (index + 1) * width));
  const right = times.findIndex((point) => point >= time);
  if (right <= 0) return get(right === -1 ? times.length - 1 : 0) as Vec3 | Quaternion;
  const left = right - 1;
  const weight = (time - times[left]!) / (times[right]! - times[left]!);
  const a = get(left);
  let b = get(right);
  if (!rotation) return a.map((value, i) => value + (b[i]! - value) * weight) as Vec3;
  let dot = a.reduce((sum, value, i) => sum + value * b[i]!, 0);
  if (dot < 0) { dot = -dot; b = b.map((value) => -value); }
  const angle = Math.acos(Math.min(1, dot));
  const x = angle < 1e-6 ? 1 - weight : Math.sin((1 - weight) * angle) / Math.sin(angle);
  const y = angle < 1e-6 ? weight : Math.sin(weight * angle) / Math.sin(angle);
  return quaternion(a.map((value, i) => x * value + y * b[i]!) as Quaternion);
}

function multiply([x, y, z, w]: Quaternion, [a, b, c, d]: Quaternion): Quaternion {
  return [w * a + x * d + y * c - z * b, w * b - x * c + y * d + z * a,
    w * c + x * b - y * a + z * d, w * d - x * a - y * b - z * c];
}

export function rigPreviewGeometry(rig: RigPreview, time: number, azimuth: number): { points: number[]; lines: number[] } {
  const solutions: Array<{ position: Vec3; rotation: Quaternion }> = [];
  const solve = (id: number): { position: Vec3; rotation: Quaternion } => {
    if (solutions[id]) return solutions[id]!;
    const node = rig.nodes[id]!;
    const position = sample(node.tracks.translation, time, node.position, false);
    const rotation = sample(node.tracks.rotation, time, node.rotation, true);
    if (node.parent < 0) return solutions[id] = { position, rotation };
    const parent = solve(node.parent);
    const [x, y, z, w] = parent.rotation;
    const moved = multiply(multiply(parent.rotation, [...position, 0]), [-x, -y, -z, w]);
    return solutions[id] = { position: parent.position.map((value, i) => value + moved[i]!) as Vec3,
      rotation: multiply(parent.rotation, rotation) };
  };
  const cosine = Math.cos(azimuth);
  const sine = Math.sin(azimuth);
  const scale = 0.9 / rig.radius;
  const projected = rig.nodes.map((_, id) => {
    const [x, y, z] = solve(id).position;
    return [(cosine * x + sine * z) * scale, (0.92 * y + 0.39 * (sine * x - cosine * z)) * scale];
  });
  return {
    points: projected.flat(),
    lines: rig.nodes.flatMap(({ parent }, id) => parent < 0 ? [] : [...projected[parent]!, ...projected[id]!]),
  };
}
