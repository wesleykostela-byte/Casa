// Os avisos das câmeras: o Fire Stick manda (Web Push), o navegador mostra mesmo com o site fechado.
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));

self.addEventListener('push', (e) => {
  let d = {};
  try {
    d = e.data ? e.data.json() : {};
  } catch (x) {
    d = { titulo: 'Câmeras da casa', texto: e.data ? e.data.text() : '' };
  }
  const opcoes = {
    body: d.texto || '',
    icon: 'icone-192.png',
    badge: 'selo-96.png',
    tag: 'camera-' + (d.id || Date.now()),
    data: { id: d.id || '' },
    lang: 'pt-BR',
  };
  if (d.img) opcoes.image = 'data:image/jpeg;base64,' + d.img;
  e.waitUntil(self.registration.showNotification(d.titulo || 'Movimento na garagem', opcoes));
});

self.addEventListener('notificationclick', (e) => {
  e.notification.close();
  const id = e.notification.data && e.notification.data.id;
  const url = new URL(id ? './#evento/' + id : './', self.registration.scope).href;
  e.waitUntil((async () => {
    const janelas = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    for (const c of janelas) {
      if (c.url.startsWith(self.registration.scope)) {
        await c.focus();
        if (id) c.postMessage({ abrir: id });
        return;
      }
    }
    await self.clients.openWindow(url);
  })());
});
