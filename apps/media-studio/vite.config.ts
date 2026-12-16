import { defineConfig, loadEnv } from "vite";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";
import { isAllowedMediaStudioRequest } from "./src/route-policy";
const root = fileURLToPath(new URL(".", import.meta.url));
const apiPort = Number(loadEnv("development", root, "").MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT || "8093");
if (!Number.isInteger(apiPort) || apiPort < 1 || apiPort > 65535) throw new Error("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT must be a valid TCP port.");
function routeGuard() { return { name: "media-studio-route-guard", configureServer(server: any) { server.middlewares.use((request: any, response: any, next: () => void) => {
  const raw = request.url ?? "/"; const path = raw.split("?", 1)[0];
  if (!isAllowedMediaStudioRequest(request.method ?? "", raw) && (path.startsWith("/api/v1/") || path.startsWith("/api/v2/") || path.startsWith("/dev/v1/"))) { response.statusCode = 404; response.setHeader("Cache-Control", "no-store"); response.end("Not found"); return; } next();
}); } }; }
export default defineConfig({ root, plugins: [routeGuard()], resolve: { alias: {
  "@audio-video/client/dev-project-timeline": resolve(root, "../../libs/audio-video-client/src/dev-project-timeline.ts"),
  "@audio-video/client/dev-project-render": resolve(root, "../../libs/audio-video-client/src/dev-project-render.ts"),
  "@audio-video/client/dev-render-export": resolve(root, "../../libs/audio-video-client/src/dev-render-export.ts"),
  "@audio-video/client/dev-artifact-metadata": resolve(root, "../../libs/audio-video-client/src/dev-artifact-metadata.ts"),
  "@audio-video/client/operations": resolve(root, "../../libs/audio-video-client/src/operations.ts"),
  "@audio-video/client/canonical-operations": resolve(root, "../../libs/audio-video-client/src/canonical-operations.ts"),
  "@audio-video/client/recorder-orchestrator": resolve(root, "../../libs/audio-video-client/src/recorder-orchestrator.ts"),
  "@audio-video/client/http-core": resolve(root, "../../libs/audio-video-client/src/http-core.ts"),
  "@audio-video/client/workspace-context": resolve(root, "../../libs/audio-video-client/src/workspace-context.ts"),
  "@audio-video/client/oidc-login": resolve(root, "../../libs/audio-video-client/src/oidc-login.ts"),
  "@audio-video/ui/screens": resolve(root, "../../libs/audio-video-ui/src/screens/index.ts"),
  "@audio-video/ui/styles.css": resolve(root, "../../libs/audio-video-ui/src/styles.css"),
  "@audio-video/ui": resolve(root, "../../libs/audio-video-ui/src/index.ts"),
  "@ghatana/design-system/strict-csp-controls.css": resolve(root, "../../../ghatana-shared/platform/typescript/design-system/dist/strict-csp-controls.css"),
  "@ghatana/design-system": resolve(root, "../../../ghatana-shared/platform/typescript/design-system/dist/index.js"),
  "@audio-video/ui/ports": resolve(root, "../../libs/audio-video-ui/src/ports/index.ts"),
} }, server: { host: "127.0.0.1", port: 4178, strictPort: true, proxy: { "/api/v1": { target: `http://127.0.0.1:${apiPort}`, changeOrigin: false }, "/api/v2": { target: `http://127.0.0.1:${apiPort}`, changeOrigin: false }, "/dev/v1": { target: `http://127.0.0.1:${apiPort}`, changeOrigin: false } } } });
