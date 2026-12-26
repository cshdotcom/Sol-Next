/* SOLRED_TRANSPORT_WATCHDOG_V1: recover only a handshake that never opened.
   Native IPC owns reconnect and delivery; no message is resent here. */
(()=>{
 if(window.__solredTransport)return;
 const Original=window.WebSocket;let current=null,started=0,state='connecting',changed=performance.now(),notice=null,showTimer=0;
 const tr=(zh,en)=>{
  const fn=window.__codexMobileI18n?.t;
  if(typeof fn==='function')return fn(zh,document.documentElement.lang);
  return /^zh(?:[-_]|$)/i.test(document.documentElement.lang||navigator.language||'en')?zh:en;
 };
 const publish=next=>{if(state!==next){state=next;changed=performance.now();}render();};
 function render(){
  clearTimeout(showTimer);
  if(location.pathname==='/avatar-overlay')return;
  if(state==='open'){notice?.remove();notice=null;return;}
  if(!document.body||document.hidden)return;
  if(state!=='offline'&&performance.now()-changed<3500){showTimer=setTimeout(render,3500);return;}
  if(!notice){
   notice=document.createElement('div');notice.dataset.solredConnectionStatus='';notice.setAttribute('role','status');notice.setAttribute('aria-live','polite');
   Object.assign(notice.style,{position:'fixed',top:'max(52px,env(safe-area-inset-top))',left:'12px',right:'12px',margin:'auto',maxWidth:'440px',zIndex:'120',padding:'10px 14px',borderRadius:'12px',border:'1px solid #9a9aa333',background:'var(--color-surface,#fff)',color:'inherit',boxShadow:'0 4px 20px #0002',font:'13px/1.5 system-ui',display:'flex',gap:'12px',alignItems:'center'});
   const text=document.createElement('span');text.style.flex='1';notice.append(text);
   const button=document.createElement('button');button.type='button';Object.assign(button.style,{minHeight:'40px',padding:'0 10px',border:'1px solid #8884',borderRadius:'8px',background:'transparent',color:'inherit',font:'inherit'});button.onclick=()=>{if(current?.readyState===Original.CONNECTING&&performance.now()-started>12000)try{current.close();}catch{}window.dispatchEvent(new Event('online'));};notice.append(button);document.body.append(notice);
  }
  notice.firstElementChild.textContent=state==='offline'
   ?tr('网络已断开，恢复联网后会重新连接。','Network disconnected. Reconnecting automatically once back online.')
   :tr('正在恢复工作台连接，请勿重复发送消息。','Reconnecting workspace. Please wait before sending again.');
  if(notice.lastElementChild)notice.lastElementChild.textContent=tr('重连','Reconnect');
 }
 new MutationObserver(()=>{if(notice)render();}).observe(document.documentElement,{attributes:true,attributeFilter:['lang']});
 class Socket extends Original {
  constructor(...args){
   super(...args);
   let url;try{url=new URL(String(args[0]),location.href);}catch{return;}
   if(url.host!==location.host||url.pathname!=='/__backend/ipc')return;
   current=this;started=performance.now();publish(navigator.onLine?'connecting':'offline');
   const handshake=setTimeout(()=>{if(this.readyState===Original.CONNECTING){publish('reconnecting');try{this.close();}catch{}}},20000);
   this.addEventListener('open',()=>{clearTimeout(handshake);if(current===this)publish('open');},{once:true});
   this.addEventListener('close',()=>{clearTimeout(handshake);if(current===this)publish(navigator.onLine?'reconnecting':'offline');},{once:true});
  }
 }
 window.WebSocket=Socket;
 window.__solredTransport={get state(){return state;},get socket(){return current;},version:1};
 window.addEventListener('offline',()=>publish('offline'));
 window.addEventListener('online',()=>{if(current?.readyState===Original.OPEN)publish('open');else publish('reconnecting');});
 document.addEventListener('visibilitychange',()=>{if(!document.hidden){if(current?.readyState===Original.CONNECTING&&performance.now()-started>20000)try{current.close();}catch{}render();}});
 document.addEventListener('DOMContentLoaded',render,{once:true});
})();
(() => {
  // Begin the authenticated transport while native modules download. The native
  // bridge claims this connection; no model/session requests are replayed.
  if (window.__OPENBLUE_EARLY_IPC__) return;
  let socket;
  try {
    const key=sessionStorage.getItem("codex.mobile");
    if(!key)return;
    const roleQuery = location.pathname === '/avatar-overlay' ? '?role=avatar-overlay' : '';
    socket = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/__backend/ipc${roleQuery}`,["sol-ipc",key]);
  } catch { return; }
  performance.mark('openblue-ipc-start');
  const messages = [];
  let claimed = false;
  let bytes = 0;
  const collect = event => {
    const data = String(event.data);
    bytes += data.length;
    if (messages.length >= 64 || bytes > 2 * 1024 * 1024) {
      socket.close();
      messages.length = 0;
      return;
    }
    messages.push(data);
  };
  socket.addEventListener('message', collect);
  socket.addEventListener('open', () => performance.mark('openblue-ipc-open'), { once: true });
  const expiry = setTimeout(() => {
    if (!claimed) { socket.close(); messages.length = 0; }
  }, 30000);
  window.__OPENBLUE_EARLY_IPC__ = {
    socket,
    claim() {
      if (claimed) return [];
      claimed = true;
      clearTimeout(expiry);
      socket.removeEventListener('message', collect);
      return messages.splice(0);
    },
  };
  window.addEventListener('pagehide', () => {
    if (!claimed) { clearTimeout(expiry); socket.close(); }
  }, { once: true });
})();
