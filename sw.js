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
    // os avisos do portão têm um nome fixo: o novo toma o lugar do anterior (e o de "fechou" chega sem barulho)
    tag: d.tag || 'camera-' + (d.id || Date.now()),
    renotify: !!d.tag && !d.quieto,
    silent: !!d.quieto,
    data: { id: d.id || '', rota: d.rota || '' },
    lang: 'pt-BR',
  };
  if (d.img) opcoes.image = 'data:image/jpeg;base64,' + d.img;
  e.waitUntil(self.registration.showNotification(d.titulo || 'Movimento na garagem', opcoes));
});

self.addEventListener('notificationclick', (e) => {
  e.notification.close();
  const d = e.notification.data || {};
  const tela = d.id ? 'evento/' + d.id : d.rota === 'portao' ? 'portao' : '';
  const url = new URL(tela ? './#' + tela : './', self.registration.scope).href;
  e.waitUntil((async () => {
    const janelas = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    for (const c of janelas) {
      if (c.url.startsWith(self.registration.scope)) {
        await c.focus();
        if (tela) c.postMessage({ abrir: tela });
        return;
      }
    }
    await self.clients.openWindow(url);
  })());
});
