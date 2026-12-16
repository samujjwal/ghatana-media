/** Reader for the bounded skeletal GLB profile emitted by SpatialRigEngine. */
type Vec = readonly [number, number, number];
type Quat = readonly [number, number, number, number];
interface Joint { readonly name: string; readonly translation: Vec; readonly rotation: Quat; readonly children: readonly number[] }
interface Channel { readonly node: number; readonly path: "translation" | "rotation"; readonly times: readonly number[]; readonly values: readonly number[] }
export interface SpatialPreview { readonly joints: readonly Joint[]; readonly roots: readonly number[]; readonly channels: readonly Channel[]; readonly duration: number }
export interface WorldJoint { readonly name: string; readonly position: Vec; readonly rotation: Quat; readonly children: readonly number[] }

const fail = (): never => { throw new Error("Unsupported or invalid skeletal GLB"); };
const integer = (n: unknown, max: number): number => typeof n === "number" && Number.isSafeInteger(n) && n >= 0 && n <= max ? n : fail();
const finite = (n: unknown): number => typeof n === "number" && Number.isFinite(n) && Math.abs(n) <= 1e12 ? n : fail();
const array = (v: unknown, max: number): unknown[] => Array.isArray(v) && v.length <= max ? v : fail();
const obj = (v: unknown): Record<string, unknown> => v !== null && typeof v === "object" && !Array.isArray(v) ? v as Record<string, unknown> : fail();
const vector = (v: unknown, size: number): number[] => { const a = array(v, size); if (a.length !== size) return fail(); return a.map(finite); };
const quat = (v: readonly number[]): Quat => {
  const norm = Math.hypot(...v);
  if (v.length !== 4 || Math.abs(norm - 1) > 0.001) return fail();
  return v.map(n => n / norm) as unknown as Quat;
};
const vec = (v: unknown): Vec => vector(v, 3) as unknown as Vec;

export function readSpatialGlb(bytes: Uint8Array): SpatialPreview {
  if (bytes.byteLength < 24 || bytes.byteLength > 8 * 1024 * 1024) return fail();
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  if (view.getUint32(0, true) !== 0x46546c67 || view.getUint32(4, true) !== 2 ||
      view.getUint32(8, true) !== bytes.length || view.getUint32(16, true) !== 0x4e4f534a) return fail();
  const jsonSize = view.getUint32(12, true), end = 20 + jsonSize;
  if (jsonSize % 4 || end > bytes.length) return fail();
  const doc = obj(JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes.subarray(20, end))));
  if (obj(doc.asset).version !== "2.0" || obj(doc.asset).generator !== "Ghatana Media bounded spatial rig" ||
      doc.meshes !== undefined || doc.skins !== undefined || doc.extensionsRequired !== undefined ||
      obj(obj(doc.extras).mediaSpatial).timeEncoding !== "FLOAT32_SECONDS" || doc.scene !== 0) return fail();
  let binary: DataView = new DataView(new ArrayBuffer(0));
  if (end !== bytes.length) {
    if (end + 8 > bytes.length || view.getUint32(end + 4, true) !== 0x004e4942 ||
        view.getUint32(end, true) !== bytes.length - end - 8) return fail();
    binary = new DataView(bytes.buffer, bytes.byteOffset + end + 8, bytes.length - end - 8);
  }
  const buffers = array(doc.buffers ?? [], 1);
  if (binary.byteLength > 0) {
    if (buffers.length !== 1 || obj(buffers[0]).uri !== undefined ||
        integer(obj(buffers[0]).byteLength, binary.byteLength) !== binary.byteLength) return fail();
  } else if (buffers.length) return fail();
  const nodes = array(doc.nodes, 1024);
  if (!nodes.length) return fail();
  const joints = nodes.map(raw => {
    const n = obj(raw);
    if (n.matrix !== undefined || n.scale !== undefined || n.mesh !== undefined || n.skin !== undefined) return fail();
    if (typeof n.name !== "string" || !n.name.length || n.name.length > 256) return fail();
    return { name: n.name, translation: vec(n.translation), rotation: quat(vector(n.rotation, 4)),
      children: array(n.children ?? [], nodes.length).map(c => integer(c, nodes.length - 1)) };
  });
  const scenes = array(doc.scenes, 1);
  if (scenes.length !== 1) return fail();
  const roots = array(obj(scenes[0]).nodes, nodes.length).map(n => integer(n, nodes.length - 1));
  const visited = new Set<number>();
  const visit = (n: number): void => {
    if (visited.has(n)) return fail();
    visited.add(n);
    for (const child of joints[n]!.children) visit(child);
  };
  roots.forEach(visit);
  if (visited.size !== joints.length) return fail();
  const views = array(doc.bufferViews ?? [], 16384), accessors = array(doc.accessors ?? [], 16384);
  let remainingValues = 2_000_000;
  const read = (id: unknown, width: 1 | 3 | 4): number[] => {
    const a = obj(accessors[integer(id, accessors.length - 1)]);
    if (a.componentType !== 5126 || a.type !== ({ 1: "SCALAR", 3: "VEC3", 4: "VEC4" })[width] ||
        a.sparse !== undefined || a.byteOffset !== undefined || a.normalized === true) return fail();
    const count = integer(a.count, 65536);
    remainingValues -= count * width;
    if (!count || remainingValues < 0) return fail();
    const b = obj(views[integer(a.bufferView, views.length - 1)]);
    if (b.buffer !== 0 || b.byteStride !== undefined) return fail();
    const offset = integer(b.byteOffset ?? 0, binary.byteLength);
    const length = integer(b.byteLength, binary.byteLength);
    if (offset % 4 || length !== count * width * 4 || offset + length > binary.byteLength) return fail();
    return Array.from({ length: count * width }, (_, i) => finite(binary.getFloat32(offset + i * 4, true)));
  };
  const animations = array(doc.animations ?? [], 1);
  const channels: Channel[] = [];
  let duration = 0;
  const used = new Set<string>();
  if (animations.length) {
    const animation = obj(animations[0]);
    const samplers = array(animation.samplers, 2048);
    for (const raw of array(animation.channels, 2048)) {
      const c = obj(raw), target = obj(c.target);
      const node = integer(target.node, nodes.length - 1), path = target.path;
      if (path !== "translation" && path !== "rotation") return fail();
      const key = node + ":" + path;
      if (used.has(key)) return fail();
      used.add(key);
      const sampler = obj(samplers[integer(c.sampler, samplers.length - 1)]);
      if (sampler.interpolation !== "LINEAR") return fail();
      const times = read(sampler.input, 1), values = read(sampler.output, path === "rotation" ? 4 : 3);
      const width = path === "rotation" ? 4 : 3;
      if (values.length !== times.length * width || times.some((t, i) => t < 0 || (i > 0 && t <= times[i - 1]!))) return fail();
      if (path === "rotation") for (let i = 0; i < values.length; i += 4) quat(values.slice(i, i + 4));
      duration = Math.max(duration, times[times.length - 1]!);
      channels.push({ node, path, times, values });
    }
  }
  return { joints, roots, channels, duration };
}

function multiply(a: Quat, b: Quat): Quat {
  const [x,y,z,w] = a, [X,Y,Z,W] = b;
  return [w*X+x*W+y*Z-z*Y, w*Y-x*Z+y*W+z*X, w*Z+x*Y-y*X+z*W, w*W-x*X-y*Y-z*Z];
}
function rotate(q: Quat, v: Vec): Vec {
  const r = multiply(multiply(q, [v[0],v[1],v[2],0]), [-q[0],-q[1],-q[2],q[3]]);
  return [r[0],r[1],r[2]];
}
function interpolate(a: Quat, b: Quat, t: number): Quat {
  let dot = a.reduce((s, v, i) => s + v*b[i]!, 0);
  if (dot < 0) { b = b.map(v => -v) as unknown as Quat; dot = -dot; }
  if (dot > 0.9995) return quat(a.map((v,i) => v + t*(b[i]! - v)));
  const theta = Math.acos(Math.min(1, dot)), sin = Math.sin(theta);
  return quat(a.map((v,i) => (v*Math.sin((1-t)*theta) + b[i]!*Math.sin(t*theta))/sin));
}
export function sampleSpatialGlb(model: SpatialPreview, seconds: number): readonly WorldJoint[] {
  const poses = model.joints.map(j => ({ translation: j.translation, rotation: j.rotation }));
  for (const c of model.channels) {
    const t = Math.max(0, Math.min(model.duration, seconds));
    let lo = 0, hi = c.times.length - 1;
    while (lo < hi) {
      const mid = Math.floor((lo + hi) / 2);
      if (c.times[mid]! < t) lo = mid + 1;
      else hi = mid;
    }
    const right = lo;
    const left = Math.max(0, right - 1), span = c.times[right]! - c.times[left]!;
    const alpha = span > 0 ? Math.max(0, Math.min(1, (t - c.times[left]!) / span)) : 0;
    const width = c.path === "rotation" ? 4 : 3;
    const a = c.values.slice(left*width, (left+1)*width), b = c.values.slice(right*width, (right+1)*width);
    if (c.path === "rotation") poses[c.node]!.rotation = interpolate(quat(a), quat(b), alpha);
    else poses[c.node]!.translation = a.map((v,i) => v + alpha*(b[i]!-v)) as unknown as Vec;
  }
  const result: WorldJoint[] = [];
  const walk = (index: number, parent: Vec, rotation: Quat): void => {
    const local = poses[index]!, j = model.joints[index]!, offset = rotate(rotation, local.translation);
    const position: Vec = [parent[0]+offset[0],parent[1]+offset[1],parent[2]+offset[2]];
    const world = multiply(rotation, local.rotation);
    result[index] = { name: j.name, position, rotation: world, children: j.children };
    j.children.forEach(child => walk(child, position, world));
  };
  model.roots.forEach(root => walk(root, [0,0,0], [0,0,0,1]));
  return result;
}
