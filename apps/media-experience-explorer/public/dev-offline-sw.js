// DEV_ONLY app-shell cache for the project timeline page, so a reload while offline still opens the page and its
// encrypted offline drafts. It caches ONLY same-origin GET responses for the page and its modules, never /dev/v1 or
// /api/v1 (host responses, tokens and drafts are never cached here). Network first: online always wins.
const CACHE = "media-dev-offline-shell-v2";
self.addEventListener("install", () => self.skipWaiting());
self.addEventListener("activate", (event) => event.waitUntil(caches.delete("media-dev-offline-shell-v1").then(() => self.clients.claim())));
self.addEventListener("fetch", (event) => {
  const request = event.request;
  const url = new URL(request.url);
  if (request.method !== "GET" || url.origin !== self.location.origin
    || url.pathname.startsWith("/dev/v1") || url.pathname.startsWith("/api/") || url.pathname.startsWith("/specification")) return;
  // Discovery, authorization redirects and PKCE callbacks must bypass the worker entirely.
  // Only the clean timeline navigation and its static dependencies are offline resources.
  const shell = request.mode === "navigate" && url.pathname === "/dev-project-timeline.html" && !url.search;
  if ((!shell && !["script", "style", "font", "worker"].includes(request.destination))
    || request.headers.has("Authorization") || url.searchParams.has("code") || url.searchParams.has("state")) return;
  event.respondWith((async () => {
    const cache = await caches.open(CACHE);
    try {
      const response = await fetch(request);
      if (response.ok && !response.redirected && !/no-store|private/i.test(response.headers.get("Cache-Control") ?? "")) {
        await cache.put(request, response.clone()).catch(() => undefined);
      }
      return response;
    } catch (error) {
      const hit = await cache.match(request);
      if (hit) return hit;
      throw error;
    }
  })());
});
