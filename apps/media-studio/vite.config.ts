import { defineConfig, loadEnv } from "vite";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";
const root = fileURLToPath(new URL(".", import.meta.url));
const apiPort = Number(loadEnv("development", root, "").MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT || "8093");
if (!Number.isInteger(apiPort) || apiPort < 1 || apiPort > 65535) throw new Error("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT must be a valid TCP port.");
function routeGuard() { return { name: "media-studio-route-guard", configureServer(server: any) { server.middlewares.use((request: any, response: any, next: () => void) => {
  const method = request.method ?? ""; const raw = request.url ?? "/"; const path = raw.split("?", 1)[0]; let allowed = false;
  if (path === "/api/v1/workspace-context") allowed = method === "PUT" && raw === path;
  else if (path === "/api/v1/projects") { const query = new URL(raw, "http://localhost").searchParams; allowed = method === "GET" && [...query.keys()].every((key) => key === "workspaceId" || key === "pageToken") && query.getAll("workspaceId").length === 1 && query.getAll("pageToken").length <= 1; }
  else if (path === "/api/v1/artifacts/uploads") allowed = method === "POST" && raw === path;
  else if (/^\/api\/v1\/artifacts\/uploads\/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(path)) allowed = method === "GET" && raw === path;
  else if (/^\/api\/v1\/artifacts\/uploads\/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}\/chunks\/\d+$/u.test(path)) allowed = method === "PUT" && raw === path;
  else if (/^\/api\/v1\/artifacts\/uploads\/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}\/complete$/u.test(path)) allowed = method === "POST" && raw === path;
  else if (path === "/dev/v1/context" || path === "/dev/v1/artifact-upload-policy") allowed = method === "GET" && raw === path;
  else if (path === "/dev/v1/projects") allowed = method === "POST" && raw === path;
  else if (/^\/dev\/v1\/projects\/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(path)) allowed = method === "GET" && raw === path;
  else if (/^\/dev\/v1\/projects\/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}\/revisions\/[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(path)) allowed = method === "GET" && raw === path;
  if (!allowed && (path.startsWith("/api/v1/") || path.startsWith("/dev/v1/"))) { response.statusCode = 404; response.setHeader("Cache-Control", "no-store"); response.end("Not found"); return; } next();
}); } }; }
export default defineConfig({ root, plugins: [routeGuard()], resolve: { alias: {
  "@audio-video/client/dev-project-timeline": resolve(root, "../../libs/audio-video-client/src/dev-project-timeline.ts"),
  "@audio-video/client/operations": resolve(root, "../../libs/audio-video-client/src/operations.ts"),
  "@audio-video/client/canonical-operations": resolve(root, "../../libs/audio-video-client/src/canonical-operations.ts"),
  "@audio-video/client/workspace-context": resolve(root, "../../libs/audio-video-client/src/workspace-context.ts"),
  "@audio-video/client/oidc-login": resolve(root, "../../libs/audio-video-client/src/oidc-login.ts"),
  "@audio-video/ui/screens": resolve(root, "../../libs/audio-video-ui/src/screens/index.ts"),
  "@audio-video/ui/styles.css": resolve(root, "../../libs/audio-video-ui/src/styles.css"),
  "@audio-video/ui": resolve(root, "../../libs/audio-video-ui/src/index.ts"),
  "@ghatana/design-system/strict-csp-controls.css": resolve(root, "../../../ghatana-shared/platform/typescript/design-system/dist/strict-csp-controls.css"),
  "@ghatana/design-system": resolve(root, "../../../ghatana-shared/platform/typescript/design-system/dist/index.js"),
  "@audio-video/ui/ports": resolve(root, "../../libs/audio-video-ui/src/ports/index.ts"),
} }, server: { host: "127.0.0.1", port: 4178, strictPort: true, proxy: { "/api/v1": { target: `http://127.0.0.1:${apiPort}`, changeOrigin: false }, "/dev/v1": { target: `http://127.0.0.1:${apiPort}`, changeOrigin: false } } } });
