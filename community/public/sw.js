'use strict';

// No interception or caching. Activate for notifications only after an explicit opt-in.
self.addEventListener('notificationclick',event=>{
  event.notification.close();
  const url=new URL('./',self.registration.scope);
  url.searchParams.set('lang',event.notification.data?.language==='zh'?'zh':'en');
  url.hash='chat';
  event.waitUntil((async()=>{
    const windows=await self.clients.matchAll({type:'window',includeUncontrolled:true});
    const active=windows.find(client=>{
      const candidate=new URL(client.url);
      return candidate.pathname===url.pathname&&candidate.hash==='#chat';
    });
    if(active)return active.focus();
    return self.clients.openWindow(url.href);
  })());
});
