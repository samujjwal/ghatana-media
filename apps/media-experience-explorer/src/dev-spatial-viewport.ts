const VERTEX = `
  attribute vec2 position;
  varying vec2 plane;
  void main() {
    plane = position;
    gl_Position = vec4(position, 0., 1.);
  }
`;

// DEV MediaDevSphericalProjection defines yaw increasing right and pitch increasing up.
// This is a rectilinear view with a 90-degree horizontal field of view and zero roll.
const FRAGMENT = `
  precision highp float;
  varying vec2 plane;
  uniform sampler2D picture;
  uniform vec3 view;
  void main() {
    vec2 ray = vec2(plane.x, plane.y * view.z);
    float p = view.y;
    vec3 direction = vec3(ray.x, cos(p) * ray.y + sin(p), cos(p) - sin(p) * ray.y);
    float y = clamp(normalize(direction).y, -1., 1.);
    float u = fract((atan(direction.x, direction.z) + view.x) / 6.28318530718 + .5);
    float v = .5 - asin(y) / 3.14159265359;
    gl_FragColor = texture2D(picture, vec2(u, v));
  }
`;

export function createSpatialViewport(canvas: HTMLCanvasElement): { draw(video: HTMLVideoElement, yaw: number, pitch: number): void } {
  const gl = canvas.getContext("webgl", { antialias: false, alpha: false });
  if (!gl) throw new Error("WebGL unavailable");
  const program = gl.createProgram();
  const buffer = gl.createBuffer();
  const texture = gl.createTexture();
  if (!program || !buffer || !texture) throw new Error("WebGL unavailable");
  try {
    for (const [kind, source] of [[gl.VERTEX_SHADER, VERTEX], [gl.FRAGMENT_SHADER, FRAGMENT]] as const) {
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
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
    const position = gl.getAttribLocation(program, "position");
    gl.enableVertexAttribArray(position);
    gl.vertexAttribPointer(position, 2, gl.FLOAT, false, 0, 0);
    const view = gl.getUniformLocation(program, "view");
    gl.bindTexture(gl.TEXTURE_2D, texture);
    for (const edge of [gl.TEXTURE_WRAP_S, gl.TEXTURE_WRAP_T]) gl.texParameteri(gl.TEXTURE_2D, edge, gl.CLAMP_TO_EDGE);
    for (const filter of [gl.TEXTURE_MIN_FILTER, gl.TEXTURE_MAG_FILTER]) gl.texParameteri(gl.TEXTURE_2D, filter, gl.LINEAR);
    gl.viewport(0, 0, canvas.width, canvas.height);

    return { draw(video, yaw, pitch) {
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, video);
      if (gl.getError() !== gl.NO_ERROR) throw new Error("Video texture unavailable");
      gl.uniform3f(view, yaw * Math.PI / 180, pitch * Math.PI / 180, canvas.height / canvas.width);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
    } };
  } catch (error) {
    gl.deleteBuffer(buffer);
    gl.deleteTexture(texture);
    gl.deleteProgram(program);
    throw error;
  }
}
