/* PureAlarm service worker: the app works offline with the last loaded prices. */
const VERSION = "purealarm-1.0.0";
const SHELL = ["./", "index.html", "app.js", "manifest.webmanifest", "icons/icon-192.png", "icons/icon-512.png", "icons/apple-touch-icon.png"];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(VERSION).then((c) => c.addAll(SHELL.map((u) => new Request(u, { cache: "reload" })))).then(() => self.skipWaiting()));
});

self.addEventListener("activate", (event) => {
  event.waitUntil(caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== VERSION).map((k) => caches.delete(k))))
    .then(() => self.clients.claim()));
});

self.addEventListener("fetch", (event) => {
  if (event.request.method !== "GET") return;
  const url = new URL(event.request.url);
  if (url.origin !== self.location.origin) return;  // product pictures and shop links go straight to the network
  if (url.pathname.includes("/data/")) {
    // prices: network first, the cached copy only when offline
    event.respondWith(fetch(event.request).then((resp) => {
      if (resp.ok) { const copy = resp.clone(); caches.open(VERSION).then((c) => c.put(url.pathname, copy)); }
      return resp;
    }).catch(() => caches.match(url.pathname)));
    return;
  }
  // app files: cache first, refreshed in the background
  event.respondWith(caches.match(event.request).then((hit) => {
    const net = fetch(event.request.url, { cache: "no-cache" }).then((resp) => {
      if (resp.ok) { const copy = resp.clone(); caches.open(VERSION).then((c) => c.put(event.request, copy)); }
      return resp;
    }).catch(() => hit);
    return hit || net;
  }));
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  event.waitUntil(self.clients.matchAll({ type: "window" }).then((list) => (list[0] ? list[0].focus() : self.clients.openWindow("./"))));
});
