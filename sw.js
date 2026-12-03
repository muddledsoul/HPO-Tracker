const C='hpo-v58';const FILES=['./','./index.html','./manifest.json','./icon.png','./horsemen.js','./leopard.js','./noexcuses.js','./knees.js','./run.js','./gps.js','./native.js','./lib/fonts.css','./lib/fonts/barlow-semi-condensed-400.woff2','./lib/fonts/barlow-semi-condensed-500.woff2','./lib/fonts/barlow-semi-condensed-600.woff2','./lib/fonts/barlow-semi-condensed-700.woff2','./lib/fonts/barlow-semi-condensed-800.woff2','./lib/leaflet.js','./lib/leaflet.css','./lib/jspdf.umd.min.js','./lib/jspdf.plugin.autotable.min.js'];
self.addEventListener('install',e=>{e.waitUntil(caches.open(C).then(c=>c.addAll(FILES)));self.skipWaiting();});
self.addEventListener('activate',e=>{e.waitUntil(caches.keys().then(ks=>Promise.all(ks.filter(k=>k!==C).map(k=>caches.delete(k)))));self.clients.claim();});
// Network-first so updates show on the next open; cache only used when offline.
self.addEventListener('fetch',e=>{if(e.request.method!=='GET')return;
  e.respondWith(fetch(e.request).then(res=>{if(res.ok){const cl=res.clone();caches.open(C).then(c=>c.put(e.request,cl));}return res;})
  .catch(()=>caches.match(e.request).then(r=>r||caches.match('./index.html'))));});
