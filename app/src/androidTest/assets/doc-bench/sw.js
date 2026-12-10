// A worker that takes the page at once and answers one address itself: the sign that it ran.
self.addEventListener("install", () => { self.skipWaiting(); });
self.addEventListener("activate", (event) => { event.waitUntil(self.clients.claim()); });
self.addEventListener("fetch", (event) => {
  if (event.request.url.endsWith("/sw-probe")) event.respondWith(new Response("from-worker"));
});
