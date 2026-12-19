const version='relay-shell-1';
const files=['/','/index.html','/style.css','/app.js'];
self.addEventListener('install',e=>e.waitUntil(caches.open(version).then(c=>c.addAll(files))));
self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));
self.addEventListener('fetch',e=>{
  const u=new URL(e.request.url);
  if(u.origin===location.origin && files.includes(u.pathname) && e.request.method==='GET')
    e.respondWith(fetch(e.request).catch(()=>caches.match(u.pathname)));
});
