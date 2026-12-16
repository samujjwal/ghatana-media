import React from "react";
import { sampleSpatialGlb, type SpatialPreview } from "./spatialGlbPreview";

/** Interactive inspection of the bounded skeletal GLB, without external resources. */
export function SpatialSkeletonPreview({ model }: { readonly model: SpatialPreview }): React.ReactElement {
  const [time, setTime] = React.useState(0);
  const [yaw, setYaw] = React.useState(25);
  const [pitch, setPitch] = React.useState(15);
  const canvas = React.useRef<HTMLCanvasElement>(null);
  const joints = sampleSpatialGlb(model, time);
  // Fit once across the motion so scrubbing does not recenter the animation.
  const bounds = React.useMemo(() => {
    const positions = Array.from({ length: 17 }, (_, i) =>
      sampleSpatialGlb(model, model.duration * i / 16).map(j => j.position)).flat();
    const center = [0, 1, 2].map(axis => {
      const values = positions.map(p => p[axis]!);
      return (Math.min(...values) + Math.max(...values)) / 2;
    });
    const radius = Math.max(1e-6, ...positions.map(p => Math.hypot(...p.map((v, i) => v - center[i]!))));
    return { center, scale: Math.min(115 / radius, 180) };
  }, [model]);
  React.useEffect(() => {
    const ctx = canvas.current?.getContext("2d");
    if (!ctx) return;
    const y = yaw * Math.PI / 180, p = pitch * Math.PI / 180;
    const points = joints.map(({ position }) => {
      const [x, v, z] = position.map((n, i) => n - bounds.center[i]!) as [number, number, number];
      const rx = Math.cos(y)*x + Math.sin(y)*z, rz = -Math.sin(y)*x + Math.cos(y)*z;
      return [rx, Math.cos(p)*v - Math.sin(p)*rz] as const;
    });
    const screen = points.map(([x,v]) => [200 + x*bounds.scale, 140 - v*bounds.scale] as const);
    ctx.clearRect(0, 0, 400, 280);
    ctx.strokeStyle = "#4775bd"; ctx.lineWidth = 2;
    joints.forEach((joint, index) => {
      const from = screen[index]!;
      for (const child of joint.children) {
        const to = screen[child]!;
        ctx.beginPath(); ctx.moveTo(...from); ctx.lineTo(...to); ctx.stroke();
      }
      ctx.fillStyle = "#245ca8"; ctx.beginPath(); ctx.arc(...from, 4, 0, 2*Math.PI); ctx.fill();
    });
  }, [joints, yaw, pitch, bounds]);
  return <section aria-label="Skeletal GLB inspection" data-verified-preview="glb">
    <p>Bounded skeletal preview. Coordinate and viewer qualification remain separate.</p>
    <canvas ref={canvas} width={400} height={280} role="img" aria-label="Projected skeletal joints" />
    <label>Time (seconds) <input type="range" min={0} max={model.duration || 1} step="any"
      value={time} disabled={!model.duration} onChange={e => setTime(Number(e.target.value))} /></label>
    <label>Yaw (degrees) <input type="range" min={-180} max={180} value={yaw}
      onChange={e => setYaw(Number(e.target.value))} /></label>
    <label>Pitch (degrees) <input type="range" min={-90} max={90} value={pitch}
      onChange={e => setPitch(Number(e.target.value))} /></label>
    <output aria-live="polite">{joints.map(j => `${j.name}: ${j.position.map(v => v.toFixed(3)).join(", ")}`).join("; ")}</output>
  </section>;
}
