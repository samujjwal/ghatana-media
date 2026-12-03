import React, { useEffect, useId, useRef, useState } from "react";
import { rigPreviewGeometry, type RigPreview } from "./dev-rig-preview";

function renderer(canvas: HTMLCanvasElement): { draw(points: number[], lines: number[]): void; close(): void } {
  const gl = canvas.getContext("webgl", { antialias: false });
  if (!gl) throw new Error("WebGL unavailable");
  const program = gl.createProgram();
  const buffer = gl.createBuffer();
  if (!program || !buffer) {
    if (program) gl.deleteProgram(program);
    if (buffer) gl.deleteBuffer(buffer);
    throw new Error("WebGL unavailable");
  }
  const close = () => { gl.deleteBuffer(buffer); gl.deleteProgram(program); };
  try {
    for (const [kind, source] of [
      [gl.VERTEX_SHADER, "attribute vec2 position; void main() { gl_Position = vec4(position, 0., 1.); gl_PointSize = 8.; }"],
      [gl.FRAGMENT_SHADER, "precision mediump float; void main() { gl_FragColor = vec4(.32, .9, .85, 1.); }"],
    ] as const) {
      const shader = gl.createShader(kind);
      if (!shader) throw new Error("WebGL unavailable");
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      const compiled = gl.getShaderParameter(shader, gl.COMPILE_STATUS);
      if (compiled) gl.attachShader(program, shader);
      gl.deleteShader(shader);
      if (!compiled) throw new Error("WebGL unavailable");
    }
    gl.linkProgram(program);
    if (!gl.getProgramParameter(program, gl.LINK_STATUS)) throw new Error("WebGL unavailable");
    gl.useProgram(program);
    gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
    const position = gl.getAttribLocation(program, "position");
    gl.enableVertexAttribArray(position);
    gl.vertexAttribPointer(position, 2, gl.FLOAT, false, 0, 0);
    gl.viewport(0, 0, canvas.width, canvas.height);
    gl.clearColor(0.06, 0.09, 0.13, 1);
    return {
      draw(points, lines) {
        gl.clear(gl.COLOR_BUFFER_BIT);
        for (const [vertices, mode] of [[lines, gl.LINES], [points, gl.POINTS]] as const) {
          gl.bufferData(gl.ARRAY_BUFFER, Float32Array.from(vertices), gl.DYNAMIC_DRAW);
          gl.drawArrays(mode, 0, vertices.length / 2);
        }
        gl.flush();
      },
      close,
    };
  } catch (error) {
    close();
    throw error;
  }
}

export function RigPreviewView({ rig }: { readonly rig: RigPreview }): React.ReactElement {
  const id = useId();
  const canvas = useRef<HTMLCanvasElement>(null);
  const render = useRef<ReturnType<typeof renderer> | null>(null);
  const [time, setTime] = useState(0);
  const [orbit, setOrbit] = useState(25);
  const [failed, setFailed] = useState(false);
  const [ready, setReady] = useState(false);
  useEffect(() => {
    const target = canvas.current;
    if (!target) return;
    const lost = (event: Event) => { event.preventDefault(); setFailed(true); setReady(false); };
    target.addEventListener("webglcontextlost", lost);
    try { render.current = renderer(target); }
    catch { setFailed(true); }
    return () => {
      target.removeEventListener("webglcontextlost", lost);
      render.current?.close();
      render.current = null;
    };
  }, []);
  useEffect(() => {
    if (!render.current || failed) return;
    const { points, lines } = rigPreviewGeometry(rig, time, orbit * Math.PI / 180);
    render.current.draw(points, lines);
    setReady(true);
  }, [rig, time, orbit, failed]);
  return <section className="rig-glb-preview" aria-labelledby={`${id}-title`}>
    <h4 id={`${id}-title`}>GLB skeleton preview</h4>
    <canvas ref={canvas} width={320} height={320} role="img" aria-label="Joint positions and connections from the verified GLB"
      data-rig-glb-preview={ready && !failed ? "ready" : "unavailable"} hidden={failed} />
    {failed ? <p role="status">WebGL is unavailable in this browser. The verified GLB can still be downloaded.</p> : <>
      {rig.seconds > 0 && <div className="animation-field">
        <label htmlFor={`${id}-time`}>GLB animation time</label>
        <input id={`${id}-time`} type="range" min={0} max={rig.seconds} step="any" value={time}
          onChange={(event) => setTime(Number(event.currentTarget.value))} />
        <output htmlFor={`${id}-time`}>{time.toFixed(3)} s</output>
      </div>}
      <div className="animation-field">
        <label htmlFor={`${id}-orbit`}>GLB orbit angle</label>
        <input id={`${id}-orbit`} type="range" min={-180} max={180} value={orbit}
          onChange={(event) => setOrbit(Number(event.currentTarget.value))} />
        <output htmlFor={`${id}-orbit`}>{orbit}°</output>
      </div>
    </>}
  </section>;
}
