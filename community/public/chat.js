'use strict';

// Only a signed-in user who opted in on this browser may receive chat alerts.
// The cursor is a server sequence number. Message text stays out of storage and notifications.
// Keep unsent text and any retry nonce in this page only. Clear both on account changes.
let roomWatch=null,roomView=null,roomDraft=null,roomResume=null;
const chatPreference=uid=>'cg-chat-alerts-v1:'+uid;
const chatMarker=uid=>'cg-chat-seen-v1:'+uid;
const chatAvailable=()=>window.isSecureContext&&'Notification' in window&&'serviceWorker' in navigator;
function alertsOn(uid){
  try{return !!uid&&chatAvailable()&&Notification.permission==='granted'&&localStorage.getItem(chatPreference(uid))==='on'}
  catch{return false}
}
async function chatWorker(){
  await navigator.serviceWorker.register('./sw.js',{scope:'./'});
  return navigator.serviceWorker.ready;
}
async function closeAlerts(){
  if(!('serviceWorker' in navigator))return;
  try{
    const sw=await navigator.serviceWorker.getRegistration('./');
    if(sw)for(const n of await sw.getNotifications({tag:'cg-global-chat'}))n.close();
  }catch{}
}
async function alertChat(watch,item){
  const {uid}=watch;
  if(!item||item.mine||!alertsOn(uid)||roomWatch!==watch)return;
  const notify=async()=>{
    const sw=await chatWorker();
    if(roomWatch!==watch||!alertsOn(uid)||uid!==state.user?.id)return;
    const marker=chatMarker(uid);
    if(Number(localStorage.getItem(marker))>=item.id)return;
    await sw.showNotification('codex go · '+labels.chat,{
      body:t('聊天室有新消息，点按查看。','New messages in global chat. Tap to open.'),
      icon:new URL('./icon.svg',location.href).href,
      tag:'cg-global-chat',renotify:true,data:{language:zh?'zh':'en'}
    });
    if(roomWatch===watch&&alertsOn(uid))localStorage.setItem(marker,String(item.id));
  };
  // Serialize the shared cursor across tabs. Older browsers still collapse matching tags.
  if(navigator.locks)await navigator.locks.request('cg-chat:'+uid,notify);
  else await notify();
}
async function requestRoom(query='',signal){
  const deadline=signal?null:new AbortController();
  const timer=deadline&&setTimeout(()=>deadline.abort(),15000);
  try{
    const response=await fetch('./api/chat'+query,{cache:'no-store',signal:signal||deadline.signal});
    const data=await response.json();
    if(!response.ok)throw Error(data.error);
    if((data.user?.id||null)!==(state.user?.id||null))throw Error('accountChanged');
    return data;
  }finally{clearTimeout(timer)}
}
function stopWatching(){
  const watch=roomWatch;
  roomWatch=null;
  if(!watch)return;
  clearTimeout(watch.retry);
  clearTimeout(watch.deadline);
  watch.controller?.abort();
}
function chatLeave(){
  roomView=null;
  if(!alertsOn(roomWatch?.uid))stopWatching();
}
function chatSession(view){
  if(roomDraft?.uid!==state.user?.id)roomDraft=null;
  if(view!=='chat'||roomResume?.uid!==(state.user?.id||null))roomResume=null;
  if(roomWatch?.uid!==state.user?.id)stopWatching();
  if(view!=='chat'&&alertsOn(state.user?.id))watchRoom();
}
function watchRoom(){
  const uid=state.user?.id||null;
  if(!roomView&&!alertsOn(uid))return stopWatching();
  if(roomWatch&&roomWatch.uid===uid)return;
  stopWatching();
  const resume=roomView&&roomResume?.uid===uid?roomResume:null;
  roomResume=null;
  const watch={uid,cursor:null,messages:[],more:false,retries:0,catchup:false};
  roomWatch=watch;
  const update=async()=>{
    if(roomWatch!==watch)return;
    const initial=watch.cursor===null;
    const controller=watch.controller=new AbortController();
    const deadline=watch.deadline=setTimeout(()=>controller.abort(),initial?15000:30000);
    const active=()=>roomWatch===watch&&watch.controller===controller;
    try{
      // Rebuild a restored tab up to its last read event. Drain the backlog
      // without waiting so the next live message can follow normally.
      const query=initial?(resume?'?before='+(resume.cursor+1):''):
        '?after='+watch.cursor+'&wait='+(watch.catchup?0:20);
      const data=await requestRoom(query,controller.signal);
      if(!active())return;
      if(!Number.isSafeInteger(data.cursor)||data.cursor<0)throw Error('server');
      const removed=new Set(data.removed||[]);
      const added=data.items.filter(m=>!removed.has(m.id)&&(initial||m.id>watch.cursor));
      watch.messages=watch.messages.filter(m=>!removed.has(m.id)).concat(added);
      if(initial)watch.more=data.more;
      if(watch.messages.length>100){
        watch.messages=watch.messages.slice(-100);
        watch.more=true;
      }
      watch.cursor=initial&&resume?Math.min(resume.cursor,data.cursor):data.cursor;
      watch.retries=0;
      roomView?.status(true);
      if(initial){
        watch.catchup=!!resume;
        roomView?.initial(watch);
      }
      else {
        roomView?.update(added,removed,watch.catchup);
        watch.catchup=watch.catchup&&data.more;
        const newest=added.filter(item=>!item.mine).at(-1);
        if(newest&&alertsOn(uid))alertChat(watch,newest).catch(()=>roomView?.notifyError());
      }
    }catch(e){
      if(!active())return;
      if(e.message==='accountChanged'||e.message==='signIn'){
        roomDraft=roomResume=null;
        stopWatching();closeAlerts();
        if(roomView){dirty=false;route()}
        return;
      }
      watch.retries++;
      watch.catchup=true;
      roomView?.status(false);
    }finally{
      clearTimeout(deadline);
      if(active()){
        watch.controller=null;
        if(!roomView&&!alertsOn(uid))stopWatching();
        else watch.retry=setTimeout(update,watch.retries?Math.min(30000,1000*2**Math.min(5,watch.retries-1))+Math.random()*500:60);
      }
    }
  };
  watch.resume=()=>{
    if(watch.cursor===null&&!watch.retries)return;
    clearTimeout(watch.retry);
    clearTimeout(watch.deadline);
    watch.controller?.abort();
    watch.catchup=true;
    update();
  };
  update();
}
window.addEventListener('storage',event=>{
  if(event.key==='community-session'){
    roomDraft=roomResume=null;stopWatching();closeAlerts();
  }else if(event.key===chatPreference(state.user?.id)){
    roomView?.preference();
    watchRoom();
    if(!alertsOn(state.user?.id))closeAlerts();
  }
});
window.addEventListener('pagehide',event=>{
  // Only retain an in-memory boundary for a page held in the back/forward cache.
  roomResume=event.persisted&&roomView&&roomWatch&&roomWatch.cursor!==null?
    {uid:roomWatch.uid,cursor:roomView.readCursor(roomWatch.cursor)}:null;
  stopWatching();
});
window.addEventListener('offline',()=>{
  roomWatch?.controller?.abort();
  roomView?.status(false);
});
function resumeRoom(){
  roomWatch?.resume();
}
window.addEventListener('online',resumeRoom);
document.addEventListener('visibilitychange',()=>{
  if(!document.hidden&&navigator.onLine&&(roomView||roomWatch?.retries))resumeRoom();
});
function chatRoom(ticket){
  const uid=state.user?.id;
  $('main').innerHTML=back()+`<section class="room box">
    <div class="room-head">
      <div><h1>${icon('globe')} ${labels.chat}</h1>
      <div role="status" id="chat-status" class="hint">${t('正在连接…','Connecting…')}</div></div>
      ${uid?`<button class="notify" id="notify" role="switch" aria-checked="false">
        ${icon('bell')} ${t('聊天室新消息通知','New chat notifications')} <span></span></button>`:''}
    </div>
    <p class="room-info hint">${t('对话公开可见，请勿发送个人信息和密钥。','This room is public. Keep personal details and credentials private.')}
    ${uid?t('开启后，社区页面运行期间可收到提醒。','Alerts work while the community page is running.'):''}</p>
    <div class="room-scroll" id="scroll-room">
      <button id="older" hidden>${t('更早的消息','Earlier messages')}</button>
      <div id="room-list" role="log" aria-label="${labels.chat}" aria-relevant="additions"></div>
      <div id="room-empty" class="empty" hidden>${icon('chat')}<h3>${t('发出第一条消息','Start the conversation')}</h3>
      <p>${t('提个问题，或分享今天写的代码。','Ask a question or share what you built today.')}</p></div>
    </div>
    <button id="jump" aria-live="polite" hidden>${t('跳至最新消息','Jump to latest')}</button>
    ${uid?`<form class="room-compose" id="send-chat">
      <div class="row"><textarea required maxlength="2000" rows="2" id="chat-text" aria-label="${t('发送消息','Message')}" placeholder="${t('发送公开消息…','Post a public message…')}"></textarea>
      <button id="chat-send" class="primary" type="submit"><span></span> ${icon('forward')}</button></div>
      <div class="between hint"><span>Ctrl / ⌘ + Enter</span><span id="chat-count">0 / 2000</span></div>
      <div class="error" role="alert"></div></form>`:
      `<div class="room-compose"><a class="button primary" href="${loginLink()}">${t('登录后参与聊天','Sign in to chat')}</a></div>`}
  </section>`;
  const list=$('room-list'),scroll=$('scroll-room'),older=$('older'),jump=$('jump');
  const current=()=>ticket===epoch&&roomView===view;
  const distance=()=>scroll.scrollHeight-scroll.scrollTop-scroll.clientHeight;
  const seen=new Set(),removedIds=new Set(),unread=new Set();
  const latest=()=>{scroll.scrollTop=scroll.scrollHeight;unread.clear();jump.hidden=true};
  const showUnread=()=>{
    const n=unread.size;
    jump.hidden=!n;
    if(n)jump.textContent=t(n+' 条新消息 ↓',n+(n===1?' new message ↓':' new messages ↓'));
  };
  const prune=()=>{
    if(list.childElementCount<=300||distance()>=70)return;
    while(list.childElementCount>200){
      const oldest=list.firstElementChild;
      seen.delete(Number(oldest.id.slice(4)));
      oldest.remove();
    }
    older.hidden=false;
  };
  function add(messages,prepend=false){
    const nodes=document.createDocumentFragment();
    for(const msg of messages){
      if(seen.has(msg.id)||removedIds.has(msg.id))continue;
      seen.add(msg.id);
      const el=document.createElement('article');
      el.id='msg-'+msg.id;
      el.className='message'+(msg.mine?' mine':'');
      el.innerHTML=`<span class="avatar hue-${msg.author.charCodeAt(0)%6}" aria-hidden="true">${esc(msg.author[0].toUpperCase())}</span>
        <div><div class="byline"><a href="${page('latest',{author:msg.author})}">${esc(msg.author)}</a>
        <time>${new Date(msg.created).toLocaleString(zh?'zh-CN':'en',{month:'short',day:'numeric',hour:'2-digit',minute:'2-digit'})}</time>
        ${msg.mine?`<span class="pill">${t('我','You')}</span>`:''}
        ${uid?`<button class="quiet" type="button">${msg.mine?t('撤回','Remove'):labels.report}</button>`:''}</div>
        <p class="prose" dir="auto">${esc(msg.body)}</p></div>`;
      const action=el.querySelector('button');
      if(action)action.onclick=async()=>{
        if(!current())return;
        action.disabled=true;
        try{
          if(msg.mine){
            if(!confirm(t('撤回这条消息？','Remove your message?')))return;
            await api('./api/chat/remove',{id:msg.id});
            if(current())view.update([],new Set([msg.id]));
          }else{
            const reason=prompt(t('请说明举报原因','Why are you reporting this message?'));
            if(!reason?.trim())return;
            await api('./api/chat/report',{id:msg.id,reason});
            toast(t('举报已提交','Report submitted'));
          }
        }catch(e){toast(message(e))}
        finally{action.disabled=false}
      };
      nodes.append(el);
    }
    if(prepend)list.prepend(nodes);
    else if(list.lastElementChild&&nodes.firstElementChild&&Number(nodes.firstElementChild.id.slice(4))<Number(list.lastElementChild.id.slice(4))){
      // The POST acknowledgement can arrive before a pending long poll with an earlier message.
      for(const node of [...nodes.children]){
        let after=list.lastElementChild;
        while(after&&Number(after.id.slice(4))>Number(node.id.slice(4)))after=after.previousElementSibling;
        if(after)after.after(node);else list.prepend(node);
      }
    }else list.append(nodes);
    $('room-empty').hidden=!!list.childElementCount;
  }
  const view={
    status(connected){
      $('chat-status').textContent=connected?t('已连接','Connected'):
        navigator.onLine?t('连接中断，正在恢复…','Reconnecting…'):t('已离线，联网后自动恢复','Offline. Will reconnect automatically.');
      $('chat-status').classList.toggle('connected',connected);
    },
    preference(){
      if(!uid)return;
      $('notify').setAttribute('aria-checked',String(alertsOn(uid)));
    },
    notifyError(){toast(t('通知不可用，请检查浏览器和系统权限。','Check your browser and system notification permissions.'))},
    readCursor(cursor){
      return unread.size?unread.values().next().value-1:cursor;
    },
    initial(watch){
      // A POST may have already displayed a new message while the first GET was in flight.
      add(watch.messages);
      older.hidden=!watch.more;
      view.status(!watch.retries&&navigator.onLine);
      latest();
    },
    update(messages,removed,catchup=false){
      const follow=!document.hidden&&!catchup&&!unread.size&&distance()<70;
      const top=!follow&&removed.size?scroll.getBoundingClientRect().top:null;
      const anchor=top!==null?[...list.children].find(el=>
        !removed.has(Number(el.id.slice(4)))&&el.getBoundingClientRect().bottom>top):null;
      const offset=anchor?.offsetTop;
      for(const id of removed){
        removedIds.add(id);
        if(removedIds.size>500)removedIds.delete(removedIds.values().next().value);
        seen.delete(id);
        unread.delete(id);
        $('msg-'+id)?.remove();
      }
      if(!follow)for(const m of messages){
        if(!m.mine&&!seen.has(m.id)&&!removedIds.has(m.id))unread.add(m.id);
      }
      add(messages);
      if(anchor)scroll.scrollTop+=anchor.offsetTop-offset;
      if(follow){if(messages.length)latest();prune()}
      else showUnread();
    }
  };
  roomView=view;
  view.preference();
  bind('jump',()=>{latest();prune()});
  scroll.addEventListener('scroll',()=>{
    if(!document.hidden&&distance()<=1){unread.clear();jump.hidden=true;prune()}
  },{passive:true});
  bind('older',async()=>{
    const first=list.firstElementChild;
    if(!first){older.hidden=true;return}
    const data=await requestRoom('?before='+first.id.slice(4));
    if(!current())return;
    const start=first.offsetTop;
    add(data.items,true);
    older.hidden=!data.more;
    scroll.scrollTop+=first.offsetTop-start;
  });
  bind('notify',async()=>{
    if(alertsOn(uid)){
      localStorage.removeItem(chatPreference(uid));
      view.preference();
      await closeAlerts();
      return;
    }
    if(!chatAvailable())return view.notifyError();
    try{
      const permission=Notification.permission==='default'?await Notification.requestPermission():Notification.permission;
      if(!current())return;
      if(permission!=='granted')return view.notifyError();
      await chatWorker();
      const baseline=await requestRoom();
      if(!current())return;
      localStorage.setItem(chatMarker(uid),String(baseline.cursor));
      localStorage.setItem(chatPreference(uid),'on');
      view.preference();
    }catch{view.notifyError()}
  });
  const input=$('chat-text');
  if(input){
    if(roomDraft?.uid!==uid)roomDraft={uid,text:'',pending:null,sending:false};
    const draft=roomDraft,send=$('chat-send');
    function composer(){
      if(!current())return;
      $('chat-count').textContent=input.value.length+' / 2000';
      send.disabled=draft.sending||!input.value.trim();
      send.firstElementChild.textContent=draft.sending?t('发送中','Sending'):t('发送','Send');
    }
    view.refreshDraft=()=>{
      if(input.value!==draft.text)input.value=draft.text;
      composer();
    };
    view.refreshDraft();
    input.oninput=()=>{
      draft.text=input.value;
      $('send-chat').querySelector('.error').textContent='';
      composer();
    };
    input.onkeydown=event=>{
      if(event.key==='Enter'&&!event.isComposing&&(event.ctrlKey||event.metaKey)){
        event.preventDefault();if(!send.disabled)$('send-chat').requestSubmit(send);
      }
    };
    $('send-chat').onsubmit=async event=>{
      event.preventDefault();
      const body=input.value.trim();
      if(!body||draft.sending||!current())return;
      const error=event.currentTarget.querySelector('.error');
      error.textContent='';
      draft.sending=true;
      composer();
      try{
        if(draft.pending?.body!==body){
          const nonce=Array.from(crypto.getRandomValues(new Uint8Array(16)),v=>v.toString(16).padStart(2,'0')).join('');
          draft.pending={body,nonce};
        }
        const msg=await api('./api/chat',draft.pending);
        if(draft.text.trim()===body)draft.text='';
        draft.pending=null;
        if(current()){
          view.update([msg],new Set());
          if(!document.hidden&&!unread.size)latest();
        }
      }catch(e){
        if(current()){
          if(e.message==='conflict'){
            draft.pending=null;
            error.textContent=t('原消息已撤回。再次发送会发布新消息。','The original was withdrawn. Sending again creates a new message.');
          }else if(['rate','forbidden','signIn','accountChanged','offline'].includes(e.message)){
            error.textContent=message(e);
          }else{
            error.textContent=draft.text.trim()===body
              ?t('发送尚未确认，可在此重试同一条消息。','Delivery unconfirmed. Retry this message here.')
              :t('上一条消息尚未确认，请先查看聊天记录。','Check the conversation before retrying your previous message.');
          }
        }
      }finally{
        draft.sending=false;
        if(roomDraft===draft)roomView?.refreshDraft?.();
      }
    };
  }
  if(roomWatch&&roomWatch.cursor!==null)view.initial(roomWatch);
  watchRoom();
}
