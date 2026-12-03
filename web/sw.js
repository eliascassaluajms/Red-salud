importScripts("./store.js", "./schedule.js");

const CACHE_NAME = "agenda-visitas-shell-v5";
const APP_FILES = [
  "./",
  "./index.html",
  "./open-map.html",
  "./store.js",
  "./schedule.js",
  "./manifest.webmanifest",
  "./icon.svg",
  "./vendor/leaflet/leaflet.js",
  "./vendor/leaflet/leaflet.css",
  "./vendor/leaflet/images/marker-icon.png",
  "./vendor/leaflet/images/marker-icon-2x.png",
  "./vendor/leaflet/images/marker-shadow.png"
];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(CACHE_NAME).then((cache) => cache.addAll(APP_FILES)));
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((key) => key !== CACHE_NAME).map((key) => caches.delete(key))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  const request = event.request;
  if (request.method !== "GET" || new URL(request.url).origin !== self.location.origin) return;
  event.respondWith(
    fetch(request).then((response) => {
      if (response.ok) {
        const copy = response.clone();
        caches.open(CACHE_NAME).then((cache) => cache.put(request, copy));
      }
      return response;
    }).catch(async () => {
      const cached = await caches.match(request);
      if (cached) return cached;
      if (request.mode === "navigate") return caches.match("./index.html");
      throw new Error("Recurso no disponible sin conexión.");
    })
  );
});

async function checkAndNotifyVisits() {
  const now = new Date();
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const visits = await self.VisitsStore.listVisits();
  const states = await self.VisitsStore.listOccurrenceStates();
  const stateById = new Map(states.map((state) => [state.occurrenceId, state]));
  for (const visit of visits) {
    const occurrences = self.VisitsSchedule.generate(visit, today, 0)
      .filter((item) => self.VisitsSchedule.isSameDay(item.date, now))
      .map((item) => {
        const state = stateById.get(item.occurrenceId);
        if (!state) return { ...item, visit };
        if (state.deleted || state.status === "completed") return null;
        return { ...item, date: state.startAt ? new Date(state.startAt) : item.date, state, visit };
      })
      .filter(Boolean);
    for (const state of states) {
      if (!state.occurrenceId.startsWith(`${visit.id}:`) ||
          occurrences.some((item) => item.occurrenceId === state.occurrenceId) ||
          state.deleted || state.status === "completed" || !state.startAt) continue;
      const date = new Date(state.startAt);
      if (self.VisitsSchedule.isSameDay(date, now)) {
        occurrences.push({ occurrenceId: state.occurrenceId, date, state, visit });
      }
    }
    for (const occurrence of occurrences) {
      if (occurrence.date > now) continue;
      if (!await self.VisitsStore.claimAlert(occurrence.occurrenceId)) continue;
      const mapUrl = new URL("./open-map.html", self.location.href);
      mapUrl.searchParams.set("lat", String(visit.latitude));
      mapUrl.searchParams.set("lng", String(visit.longitude));
      await self.registration.showNotification(`Visita de hoy: ${visit.clientName}`, {
        body: `${new Intl.DateTimeFormat("es", { hour: "2-digit", minute: "2-digit" }).format(occurrence.date)} · ${occurrence.state?.notes ?? visit.notes ?? "Toca para abrir la ruta en Google Maps."}`,
        icon: "./icon.svg",
        badge: "./icon.svg",
        tag: occurrence.occurrenceId,
        renotify: false,
        data: {
          mapsUrl: mapUrl.href,
          appUrl: new URL("./index.html", self.location.href).href
        }
      });
    }
  }
}

self.addEventListener("periodicsync", (event) => {
  if (event.tag === "visitas-hoy") event.waitUntil(checkAndNotifyVisits());
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  const data = event.notification.data || {};
  const target = data.mapsUrl || data.appUrl || new URL("./index.html", self.location.href).href;
  event.waitUntil(
    self.clients.openWindow(target).catch(() => self.clients.openWindow(data.appUrl || "./"))
  );
});
