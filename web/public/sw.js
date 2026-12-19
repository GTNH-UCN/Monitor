const SCOPE = new URL(self.registration.scope).pathname;
const CACHE_NAME = 'gtnh-monitor-static-v1';

const OFFLINE_HTML = `<!doctype html>
<html lang="zh-CN">
  <head>
    <meta charset="UTF-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
    <meta name="theme-color" content="#0d0f12" />
    <title>GTNH 机器监测 - 离线</title>
    <style>
      :root { color-scheme: dark; }
      body {
        margin: 0;
        min-height: 100dvh;
        display: grid;
        place-items: center;
        padding: 24px;
        background: #0d0f12;
        color: #eef1f5;
        font-family: system-ui, -apple-system, "PingFang SC", "Microsoft YaHei UI", sans-serif;
      }
      main {
        max-width: 360px;
        width: 100%;
        padding: 24px;
        border-radius: 14px;
        background: #13161b;
        border: 1px solid rgba(255, 255, 255, 0.1);
        text-align: center;
      }
      h1 { margin: 0 0 8px; font-size: 17px; }
      p { margin: 0 0 18px; color: #9aa4b4; font-size: 13.5px; line-height: 1.5; }
      button {
        padding: 9px 18px;
        border-radius: 8px;
        border: 1px solid rgba(229, 169, 60, 0.5);
        background: rgba(229, 169, 60, 0.14);
        color: #e5a93c;
        font: inherit;
        font-weight: 600;
        cursor: pointer;
      }
    </style>
  </head>
  <body>
    <main>
      <h1>当前处于离线状态</h1>
      <p>无法连接到 GTNH 机器监测服务，请检查网络或隧道状态后重试。</p>
      <button type="button" onclick="location.reload()">重新加载</button>
    </main>
  </body>
</html>`;

self.addEventListener('install', (event) => {
  event.waitUntil(self.skipWaiting());
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(
        keys
          .filter((key) => key.startsWith('gtnh-monitor-') && key !== CACHE_NAME)
          .map((key) => caches.delete(key)),
      ))
      .then(() => self.clients.claim()),
  );
});

function isImmutableAssetPath(pathname) {
  return pathname.startsWith('/assets/');
}

function isRevalidatedIconPath(pathname) {
  return pathname.startsWith('/icons/')
    || pathname === '/favicon.svg'
    || pathname === '/apple-touch-icon.png';
}

function isBypassPath(pathname) {
  return pathname.startsWith('/api/')
    || pathname === '/healthz'
    || pathname.startsWith('/@vite')
    || pathname.startsWith('/@fs')
    || pathname.startsWith('/@id')
    || pathname.startsWith('/src/')
    || pathname.startsWith('/node_modules/');
}

function isSafeCacheResponse(response) {
  if (!response || !response.ok || response.type !== 'basic') return false;
  const contentType = (response.headers.get('content-type') || '').toLowerCase();
  return !contentType.includes('text/html');
}

function fetchAndCache(cache, request) {
  return fetch(request).then((response) => {
    if (isSafeCacheResponse(response)) {
      cache.put(request, response.clone()).catch(() => {});
    }
    return response;
  });
}

self.addEventListener('fetch', (event) => {
  const { request } = event;
  if (request.method !== 'GET') return;

  const url = new URL(request.url);
  if (url.origin !== self.location.origin || !url.pathname.startsWith(SCOPE)) return;
  const path = url.pathname.slice(SCOPE.length - 1);
  if (isBypassPath(path)) return;

  if (request.mode === 'navigate') {
    event.respondWith(
      fetch(request).catch(() => new Response(OFFLINE_HTML, {
        status: 503,
        headers: { 'Content-Type': 'text/html; charset=utf-8' },
      })),
    );
    return;
  }

  if (isImmutableAssetPath(path)) {
    event.respondWith(
      caches.open(CACHE_NAME)
        .then((cache) => cache.match(request).then((cached) => cached || fetchAndCache(cache, request)))
        .catch(() => fetch(request)),
    );
    return;
  }

  if (isRevalidatedIconPath(path)) {
    event.respondWith(
      caches.open(CACHE_NAME)
        .then((cache) =>
          cache.match(request).then((cached) => {
            const networkUpdate = fetchAndCache(cache, request);
            if (cached) {
              event.waitUntil(networkUpdate.catch(() => {}));
              return cached;
            }
            return networkUpdate;
          }),
        )
        .catch(() => fetch(request)),
    );
  }
});
