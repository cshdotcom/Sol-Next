/* Codex mobile binds to the existing 4096 composer. The local Android document
 * owns one private WebMessagePort. Neither the page URL nor a global JS bridge
 * accepts commands, and the port is never exposed to the renderer or frames. */
(() => {
  "use strict";
  if (window.top !== window || window.codexPhoneBack) return;
  const root=document.documentElement;
  const composerSelector="[data-codex-composer-root]";
  const editorSelector='[contenteditable="true"][role="textbox"][data-codex-composer]';
  const layers='[role="dialog"],[role="menu"],[role="listbox"],[data-radix-menu-content],[data-radix-popper-content-wrapper],[data-mention-list-scroll-area]';
  const titlebar="header[data-app-shell-titlebar]";
  const reasoning='[data-composer-navigation-target="reasoning"]';
  const blockers=[layers,"dialog[open]",'[role="alertdialog"]',reasoning+'[aria-expanded="true"]',reasoning+'[data-state="open"]'].join(",");
  const paths={
    phone:'<rect x="6" y="2" width="12" height="20" rx="3"/><path d="M11 18.5h2"/>',
    floating:'<path d="M4 4.4Q3.5 3 5 3.5l14 5q2 1 .4 2l-6 2.3-2.3 6q-1.1 2-2-.2z" fill="currentColor"/>',
    calls:'<path d="M4 3h4l2 5-3 2a16 16 0 0 0 7 7l2-3 5 2v4c0 3-8 1-13-4S1 3 4 3Z"/><path d="M14 3a8 8 0 0 1 7 7m-7-3a4 4 0 0 1 3 3"/>',
    browser:'<circle cx="12" cy="12" r="10"/><path d="M2 12h20M12 2a16 16 0 0 1 0 20 16 16 0 0 1 0-20Z"/>',
    voice:'<path d="M3 10v4m4.5-9v14M12 2v20m4.5-16v12M21 9v6"/>',
    termux:'<rect x="2" y="4" width="20" height="16" rx="3"/><path d="m6 9 3 3-3 3m6 0h5"/>',
    models:'<path d="M3 6h3m5 0h10M3 12h10m5 0h3M3 18h5m5 0h8"/><circle cx="8.5" cy="6" r="2.4"/><circle cx="15.5" cy="12" r="2.4"/><circle cx="10.5" cy="18" r="2.4"/>',
    github:'<path d="M6 6v12M18 6v2a5 5 0 0 1-5 5h-2a5 5 0 0 0-5 5"/><circle cx="6" cy="4" r="2"/><circle cx="18" cy="4" r="2"/><circle cx="6" cy="20" r="2"/>',
    plugins:'<path d="M9 15l6-6m-7 3-2 2a4 4 0 0 0 6 6l3-3m-6-10 3-3a4 4 0 0 1 6 6l-2 2"/>',
    history:'<path d="M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v5l3 2"/>',
    permissions:'<path d="M12 2 4 5v6c0 5 3 8 8 11 5-3 8-6 8-11V5Zm-4 9 3 3 5-5"/>',
    mydot:'<circle cx="12" cy="12" r="4" fill="currentColor" stroke="none"/><path d="M4.5 16a8.5 8.5 0 1 1 4.3 4M5 15.5 3 21l5.8-1.6"/>',
    computer:'<rect x="2" y="4" width="20" height="13" rx="2"/><path d="M12 17v4m-5 0h10"/>',
    community:'<circle cx="9" cy="8" r="3.5"/><path d="M2.5 20v-1a6.5 5 0 0 1 13 0v1M16 5a3.5 3.5 0 0 1 0 6.7M18 14a5 5 0 0 1 3.5 5v1"/>',
    star:'<polygon points="12 2.5 14.9 8.4 21.4 9.3 16.7 13.9 17.8 20.4 12 17.3 6.2 20.4 7.3 13.9 2.6 9.3 9.1 8.4 12 2.5"/>',
    reconnect:'<path d="M20 9a8.5 8.5 0 1 0 0 7M20 4v5h-5"/>',
    offer:'<path d="M10 3c.9 5.5 2.5 7.1 8 8-5.5.9-7.1 2.5-8 8-.9-5.5-2.5-7.1-8-8 5.5-.9 7.1-2.5 8-8Z"/><path d="M19 2v5m-2.5-2.5h5M19 16v5m-2.5-2.5h5"/>',
    dismiss:'<path d="m6 6 12 12M6 18 18 6"/>',
    arrow:'<path d="M12 20V4M5 11l7-7 7 7"/>',
    codexVoice:'<rect class="vb1" x="3.1" y="7.0" width="1.8" height="6.0" rx="0.9" fill="currentColor" stroke="none"/><rect class="vb2" x="7.3" y="3.3" width="1.8" height="13.4" rx="0.9" fill="currentColor" stroke="none"/><rect class="vb3" x="11.5" y="5.5" width="1.8" height="9.0" rx="0.9" fill="currentColor" stroke="none"/><rect class="vb4" x="15.7" y="8.2" width="1.8" height="3.6" rx="0.9" fill="currentColor" stroke="none"/>',
  };
  const svg=(name,vb="0 0 24 24",sz=19)=>'<svg viewBox="'+vb+'" width="'+sz+'" height="'+sz+'" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">'+paths[name]+'</svg>';
  function button(icon,label,handler) {
    const el=document.createElement("button");
    el.type="button";
    el.setAttribute("aria-label",label);
    el.innerHTML=svg(icon);
    el.addEventListener("pointerdown",e=>e.preventDefault());
    el.addEventListener("click",e=>{
      e.preventDefault();e.stopPropagation();
      if(e.isTrusted)handler();
    });
    return el;
  }
  let port=null, active=false, preview=false, busy=false, taskRunning=false, voiceActive=false, target="", action="运行";
  let pending=null, current=null, lastLayout=null, queued=false, alertTimer=0, draftResult=null;
  let currentPath=location.pathname;
  let controlsDirty=true, layoutLayers=null, mountedWidth=0;
  const visible=el=>!!el?.isConnected && !!el.getClientRects().length && !el.closest('[inert],[aria-hidden=true],[hidden]');
  // Cache candidates between structural changes, never their visibility. User
  // actions always consult the live DOM, including before a pending frame.
  const overlay=(selector=layers)=>root.matches("[data-codex-drawer-open],[data-codex-right-open]") ||
    (selector===blockers ? layoutLayers??=[...document.querySelectorAll(blockers)] : [...document.querySelectorAll(selector)]).some(el=>{
      // Radix can retain the outer positioning wrapper after closing its menu.
      const layer=selector===blockers && el.hasAttribute("data-radix-popper-content-wrapper")?el.firstElementChild:el;
      return visible(layer)&&layer.dataset.state!=="closed"&&getComputedStyle(layer).visibility!=="hidden";
    });
  const post=data=>{ if(port)port.postMessage(JSON.stringify(data)) };
  // These are Android destinations, separate from the renderer's own controls.
  const mobileStrings = new Map([
    ["我的 Dot","My Dot"],["连接电脑","Connect computer"],
    ["模型设置","Models"],["权限与设备","Permissions & devices"],["含悬浮窗","Includes overlay"],
    ["语音模型","Voice models"],["AI 接打电话","AI phone calls"],["手机权限","Device permissions"],
    ["模型配置","Model profiles"],["悬浮窗与共享","Overlay & sharing"],["内置浏览器","Browser"],
    ["权限与连接","Permissions & connections"],["重新连接","Reconnect"],["手机工具","Phone tools"],["用户群与支持","Community & support"],
    ["加入交流群","Join community"],["给作者点个 Star","Star on GitHub"],["社区与开源支持","Community & GitHub"],
    ["Android 手机设置","Device settings"],["虚拟屏任务","Virtual screen task"],["虚拟屏","Virtual screen"],
    ["运行虚拟屏任务","Run on virtual screen"],["请等待任务提交完成","Wait for the task to start"],
    ["实时语音","Realtime voice"],["停止实时语音","Stop realtime voice"],
    ["浏览器尚未就绪，请稍后重试","Browser isn't ready yet. Try again shortly."],
    ["逐字显示回复","Animate reply text"],
    ["已开启","On"],["已关闭","Off"],
  ]);
  const localLabel=label=>/^zh(?:[-_]|$)/i.test(root.lang||"zh")?label:(mobileStrings.get(label)||label);
  const settingsActions=new Map([
    ["general-settings",[["models","模型设置"],["permissions","权限与设备","含悬浮窗"]]],
    ["appearance",[["replyAnimation","逐字显示回复"]]],
    ["voice",[["models","语音模型"],["calls","AI 接打电话"]]],
    ["computer-use",[["permissions","手机权限"]]],
    ["agent",[["models","模型配置"]]],
  ]);
  const selectedPanel='[data-settings-panel-slug][aria-current="page"]';
  let settingsHost=null,settingsRow=null,settingsQueued=false;
  let replyToggle=null, replyHint=null;
  function reflectReplyAnimation(enabled) {
    window.__mobileReplyAnimation=enabled;
    if(!replyToggle)return;
    const checked=String(enabled);
    if(replyToggle.getAttribute("aria-checked")===checked)return;
    replyToggle.setAttribute("aria-checked",checked);
    replyHint.textContent=localLabel(enabled?"已开启":"已关闭");
  }
  const settingsChanges=new MutationObserver(queueSettings);
  function queueSettings(){
    if(!port || settingsQueued)return;
    settingsQueued=true;
    requestAnimationFrame(syncSettings);
  }
  function syncSettings(){
    settingsQueued=false;
    const searchEl=document.getElementById?.("settings-search");
    const host=searchEl?.closest("[data-app-shell-workspace]")||searchEl?.closest(".settings-dialog")||null;
    if(settingsHost!==host){
      settingsChanges.disconnect();
      settingsHost=host;
      if(host)settingsChanges.observe(host,{subtree:true,childList:true,attributes:true,
        attributeFilter:["aria-current","data-settings-panel-slug"]});
    }
    const slug=host?.querySelector(selectedPanel)?.dataset.settingsPanelSlug;
    const actions=settingsActions.get(slug);
    const heading=actions && (host.querySelector('[class~="group/settings"] header h1')?.closest("header") ||
      host.querySelector('.settings-dialog-panel-header'));
    if(heading && settingsRow?.dataset.phoneSettings===slug && settingsRow.previousElementSibling===heading)return;
    settingsRow?.remove();
    settingsRow=null;
    replyToggle=replyHint=null;
    if(!heading)return;
    const row=document.createElement("div");
    row.dataset.phoneSettings=slug;
    row.setAttribute("role","group");
    row.setAttribute("aria-label",localLabel("Android 手机设置"));
    for(const [page,textLabel,help] of actions){
      const label=localLabel(textLabel),hint=help && localLabel(help);
      const icon=page==="replyAnimation"?"models":page;
      const entry=button(icon,hint?label+"（"+hint+"）":label,()=>{
        if(!row.isConnected || row!==settingsRow ||
           host.querySelector(selectedPanel)?.dataset.settingsPanelSlug!==slug)return;
        if(page==="replyAnimation") {
          post({type:"replyAnimation",enabled:window.__mobileReplyAnimation!==true});
          return;
        }
        post({type:"open",page:slug==="voice"&&page==="models"?"voice":page});
      });
      const text=document.createElement("span");
      text.textContent=label;
      if(page==="replyAnimation"){
        replyToggle=entry;
        entry.setAttribute("role","switch");
        replyHint=document.createElement("small");
        text.append(replyHint);
        reflectReplyAnimation(window.__mobileReplyAnimation===true);
      }
      if(hint){
        const tip=document.createElement("small");
        tip.textContent=hint;
        text.append(tip);
      }
      entry.append(text);
      row.append(entry);
    }
    settingsRow=row;
    heading.after(row);
  }
  // Android paints the browser in a separate WebView, including in split view
  // where the phone's right-drawer attribute isn't set. Track actual surfaces.
  const browserSurfaces=new Set();
  function forwardBrowser(message){
    post(message);
    const {id,action,visible}=message;
    if(action!=="layout" && action!=="close")return;
    const before=browserSurfaces.size;
    if(action==="layout" && visible)browserSurfaces.add(id);
    else browserSurfaces.delete(id);
    if(!!before!==!!browserSurfaces.size)modelOffer?schedule():measureSoon();
  }
  function toast(label) {
    let el=document.getElementById("codex-phone-notice");
    if(!el){
      el=document.createElement("div");el.id="codex-phone-notice";el.setAttribute("role","status");
      document.body.append(el);
    }
    el.textContent=label;
    clearTimeout(alertTimer);
    alertTimer=setTimeout(()=>el.remove(),3200);
  }
  window.addEventListener("solnext-file-transfer-error",event=>{
    if(typeof event.detail==="string")toast(event.detail);
  });
  function findComposer(){
    const candidates=[...document.querySelectorAll(composerSelector)].filter(el=>visible(el)&&visible(el.querySelector(editorSelector)));
    return candidates.find(el=>el.contains(document.activeElement))||candidates[0]||null;
  }
  const editor=()=>current?.querySelector(editorSelector);
  function choose(value) {
    if(busy)return;
    if(!port){toast("正在连接手机服务");return}
    active=value;
    reflect();
    post({type:"mode",task:active});
    sync();
  }
  const toggle=button("phone","虚拟屏任务",()=>choose(!active));
  toggle.id="codex-phone-toggle";
  toggle.insertAdjacentHTML("beforeend","<span>虚拟屏</span><i></i>");
  const send=button("arrow","运行虚拟屏任务",()=>submit());
  send.id="codex-phone-send";
  const voiceBtn=document.createElement("button");
  voiceBtn.type="button";
  voiceBtn.id="codex-phone-voice";
  voiceBtn.setAttribute("aria-label",localLabel("实时语音"));
  voiceBtn.innerHTML=svg("codexVoice","0 0 20 20",18);
  voiceBtn.addEventListener("pointerdown",e=>e.preventDefault());
  voiceBtn.addEventListener("click",e=>{
    e.preventDefault();e.stopPropagation();
    if(!e.isTrusted)return;
    if(!port){toast("正在连接手机服务");return}
    post({type:"voice-toggle"});
  });
  // Work and regular chat mount different groups in the same native “+” picker.
  const contextSection=':is([data-mention-section-id="context-actions"],[data-mention-section-id="chatgpt-context"],[data-mention-section-id="chatgpt-primary"]) [data-mention-section-items]';
  function closeContextActions(){
    if(!document.querySelector(contextSection))return false;
    const trigger=current?.querySelector('[data-composer-navigation-target="add-context"]');
    if(!trigger)return false;
    trigger.click();
    return true;
  }
  function contextAction(icon,id,label,callback) {
    const row=button(icon,label,()=>{
      if(!closeContextActions()||busy)return;
      requestAnimationFrame(callback);
    });
    row.id=id;
    const content=document.createElement("div");
    content.dataset.menuRowContent="true";
    const leading=document.createElement("span");
    leading.dataset.leadingIconSlot="menu";
    leading.append(row.firstChild);
    const name=document.createElement("span");
    name.textContent=label;
    content.append(leading,name);row.append(content);
    return row;
  }
  const taskItem=contextAction("phone","codex-phone-mode","虚拟屏任务",()=>choose(!active));
  function mountContextActions(){
    const list=document.querySelector(contextSection);
    if(!list || !current || list.contains(taskItem))return;
    const source=list.querySelector('button[data-list-navigation-item]');
    if(!source)return;
    const label=active?"返回对话":"虚拟屏任务";
    taskItem.setAttribute("aria-label",label);
    taskItem.firstChild.lastChild.textContent=label;
    {
      const row=taskItem;
      row.className=source.className.split(" ").filter(c=>c!=="bg-primary-ghost-hover").join(" ");
      row.firstChild.className=source.querySelector("[data-menu-row-content]")?.className||"";
      row.firstChild.firstChild.className=source.querySelector("[data-leading-icon-slot]")?.className||"";
    }
    list.append(taskItem);
  }
  function reflect() {
    root.toggleAttribute("data-codex-task", active);
    if(root.dataset.codexAction!==action)root.dataset.codexAction=action;
    toggle.setAttribute("aria-pressed",String(active));
    toggle.toggleAttribute("data-running",taskRunning);
    root.toggleAttribute("data-phone-running",taskRunning);
    toggle.disabled=busy;
    send.disabled=busy||action==="启动中";
    send.setAttribute("aria-label",action+"虚拟屏任务");
    send.title=action;
    send.toggleAttribute("data-pending",busy||action==="启动中");
    voiceBtn.setAttribute("aria-pressed",String(voiceActive));
    voiceBtn.toggleAttribute("data-voice-active",voiceActive);
    const vLabel=localLabel(voiceActive?"停止实时语音":"实时语音");
    voiceBtn.setAttribute("aria-label",vLabel);
    voiceBtn.title=vLabel;
  }
  const destinations=[
    ["floating","悬浮窗与共享"],["browser","内置浏览器"],["calls","AI 接打电话"],
    ["mydot","我的 Dot"],["computer","连接电脑"],
    ["models","模型设置"],["permissions","权限与连接"],["community","用户群与支持"],["reconnect","重新连接"]
  ];
  // Desktop 26.1103 profileFooter.showPet and showMini both dispatch
  // avatar-overlay-open. Its Electron BrowserWindow has no Android surface.
  // Keep the renderer's localized label, Radix selection and focus restoration.
  const profileMenu='[role="menu"][aria-labelledby]';
  const menuKey='[data-menu-row-content] > span.ms-2.text-xs.text-codex-description';
  const petIcon='[data-leading-icon-slot="menu"] svg :is(path[d^="M8.72925 8.8789V7.93135"],use[href*="pet-egg-"],g[id="window-mini"])';
  function profileOwner(menu){
    const trigger=menu&&document.getElementById(menu.getAttribute("aria-labelledby"));
    return trigger?.closest('#app-shell-sidebar,aside.app-shell-left-panel,[data-app-navigation-rail]') &&
      !trigger.closest('[data-plugin-id],[data-skill-id],[data-sidebar-destination],[data-app-action-sidebar-scroll]');
  }
  function petRow(item){
    if(!item || item.closest('[data-plugin-id],[data-skill-id]'))return false;
    const hint=item.querySelector(menuKey);
    // The shortcut can be localized, changed or unset. The leading asset is
    // stable across those variants in the pinned renderer.
    return !!item.querySelector(petIcon) || /^Alt\+(?:Super|Meta)\+P$/i.test(hint?.textContent.trim());
  }
  function mountProfileMenu(){
    for(const menu of document.querySelectorAll(profileMenu)){
      if(!profileOwner(menu))continue;
      for(const hint of menu.querySelectorAll(menuKey)){
        if(!hint.hidden && petRow(hint.closest('[role="menuitem"]')))hint.hidden=true;
      }
    }
  }
  let petPending=false;
  function routePet(event){
    if(!port || !event.isTrusted || event.defaultPrevented || document.hidden)return;
    const item=event.target.closest?.('[role="menuitem"]');
    if(!item || !profileOwner(item.closest(profileMenu)) || !petRow(item) || !visible(item) ||
       item.closest('[aria-disabled="true"],[data-disabled],[data-state="closed"]'))return;
    const bridge=window.electronBridge,send=bridge?.sendMessageFromView;
    if(typeof send!=="function")return;
    if(petPending || event.repeat){
      event.preventDefault();event.stopImmediatePropagation();return;
    }
    // Limit the adapter to this trusted gesture. Renderer dispatch is synchronous
    // and reads electronBridge on every call. No JS event can open a native page.
    const client=port;
    let selected=false;
    function forward(message,...args){
      if(message?.type!=="avatar-overlay-open" || !event.eventPhase)
        return send.call(this,message,...args);
      selected=true;
      return Promise.resolve();
    }
    if(!Reflect.set(bridge,"sendMessageFromView",forward))return;
    petPending=true;
    requestAnimationFrame(()=>{
      if(bridge.sendMessageFromView===forward)Reflect.set(bridge,"sendMessageFromView",send);
      petPending=false;
      if(!selected || client!==port || document.hidden)return;
      if(busy){toast(localLabel("请等待任务提交完成"));return}
      if(root.hasAttribute("data-codex-drawer-open"))window.__codexMobile?.closeIfOpen();
      post({type:"open",page:"mydot"});
    });
  }
  let shortcuts=null;
  function mountSidebar(){
    const nav=document.getElementById?.("app-shell-sidebar");
    if(!nav || !port)return;
    const scroller=nav.querySelector("[data-app-action-sidebar-scroll]");
    if(!scroller || (shortcuts?.isConnected && scroller.contains(shortcuts)))return;
    const first=scroller.querySelector("[data-sidebar-destination]");
    const group=document.createElement("div");
    group.dataset.phoneShortcuts="";
    group.setAttribute("role","group");
    group.setAttribute("aria-label",localLabel("手机工具"));
    for(const [name,textLabel] of destinations){
      const label=localLabel(textLabel);
      const entry=button(name,label,()=>{
        if(!port || !group.isConnected || group!==shortcuts)return;
        if(busy){toast(localLabel("请等待任务提交完成"));return}
        const client=port;
        if(root.hasAttribute("data-codex-drawer-open"))window.__codexMobile?.closeIfOpen();
        requestAnimationFrame(()=>{
          if(client!==port)return;
          if(name==="reconnect"){reconnect();return}
          if(name==="browser"){
            if(!window.solnextBrowser?.open())toast(localLabel("浏览器尚未就绪，请稍后重试"));
            return;
          }
          post({type:"open",page:name});
        });
      });
      entry.dataset.phoneDestination=name;
      const title=document.createElement("span");
      title.textContent=label;
      entry.append(title);group.append(entry);
    }
    shortcuts?.remove();shortcuts=group;
    // Use the renderer's scroll region. The profile and new-chat controls stay pinned.
    if(first?.parentElement)first.parentElement.after(group);
    else scroller.prepend(group);
  }
  // The account, balance and consent stay in Android. Neither the CTA nor closing it
  // can claim a trial, select a route or charge an account.
  const offerLabels=["DeepSeek V4.1 Flash · 查看额度与优惠","DeepSeek V4.1 Flash · Credit & offers"];
  const homeGroup='[class~="group/home-composer-layout"] ';
  const homeGuide=homeGroup+'[data-solnext-home-guide]';
  const homeIcon=homeGroup+'[data-testid="home-icon"][aria-hidden="true"]';
  const homeFeedComposer="[data-home-feed-composer]";
  let modelOffer="", offerDismissed=false;
  const offerRows={home:null,sidebar:null};
  let homeCommunityBar=null;
  function removeHomeCommunity() {
    homeCommunityBar?.remove();
    homeCommunityBar=null;
  }
  function mountHomeCommunity() {
    if(!port || location.pathname!=="/" || active || preview || busy || taskRunning || browserSurfaces.size){
      removeHomeCommunity();
      return;
    }
    const host=document.querySelector(homeFeedComposer);
    if(!host?.isConnected){removeHomeCommunity();return}
    const english=!/^zh(?:[-_]|$)/i.test(root.lang||"zh");
    const langTag=english?"en":"zh";
    if(homeCommunityBar?.isConnected && homeCommunityBar.parentElement===host &&
        homeCommunityBar.dataset.homeCommunityLang===langTag)return;
    removeHomeCommunity();
    const client=port;
    const bar=document.createElement("div");
    bar.dataset.phoneHomeCommunity="";
    bar.dataset.homeCommunityLang=langTag;
    bar.setAttribute("role","group");
    bar.setAttribute("aria-label",localLabel("社区与开源支持"));
    const ready=()=>client===port && bar===homeCommunityBar && bar.isConnected &&
      location.pathname==="/" && !active && !preview && !busy && !taskRunning && !browserSurfaces.size && !overlay();
    const joinLabel=localLabel("加入交流群");
    const joinBtn=button("community",joinLabel,()=>{
      if(!ready())return;
      post({type:"open",page:"community"});
    });
    joinBtn.dataset.homeCommunityAction="community";
    const joinText=document.createElement("span");
    joinText.textContent=joinLabel;
    joinBtn.append(joinText);
    const starLabel=localLabel("给作者点个 Star");
    const starBtn=button("star",starLabel,()=>{
      if(!ready())return;
      post({type:"open",page:"star"});
    });
    starBtn.dataset.homeCommunityAction="star";
    const starText=document.createElement("span");
    starText.textContent=starLabel;
    starBtn.append(starText);
    bar.append(joinBtn,starBtn);
    homeCommunityBar=bar;
    host.append(bar);
  }
  function removeOffer(slot) {
    offerRows[slot]?.remove();
    offerRows[slot]=null;
  }
  function showOffer(slot,anchor,english) {
    const old=offerRows[slot], tier=modelOffer, client=port;
    if(!anchor?.isConnected){removeOffer(slot);return}
    const home=slot==="home";
    const label=offerLabels[english?1:0];
    if(old?.isConnected && old.dataset.offerLabel===label &&
        (home?old.previousElementSibling===anchor:old.parentElement===anchor))return;
    removeOffer(slot);
    const row=document.createElement("div");
    row.dataset.phoneModelOffer=slot;
    row.dataset.offerLabel=label;
    const valid=()=>client===port && row===offerRows[slot] && row.isConnected &&
      modelOffer===tier && !offerDismissed && !active && !preview && !busy && !browserSurfaces.size;
    const open=button("offer",label,()=>{
      if(!valid() || (home && (location.pathname!=="/" || overlay())))return;
      if(!home && root.hasAttribute("data-codex-drawer-open"))window.__codexMobile?.closeIfOpen();
      post({type:"open",page:"models"});
    });
    const title=document.createElement("span");
    title.textContent=label;
    open.append(title);
    const dismiss=button("dismiss",english?"Dismiss model offers":"不再显示模型服务推荐",()=>{
      if(!valid())return;
      offerDismissed=true;
      modelOffer="";
      removeOffer("home");
      removeOffer("sidebar");
      post({type:"dismiss-model-offer"});
    });
    row.append(open,dismiss);
    offerRows[slot]=row;
    if(home)anchor.after(row);
    else anchor.prepend(row);
  }
  function mountOffers() {
    if(!modelOffer || offerDismissed || active || preview || busy || taskRunning || browserSurfaces.size){
      removeOffer("home");
      removeOffer("sidebar");
      return;
    }
    const home=location.pathname==="/";
    const guide=home&&document.querySelector(homeGuide);
    const english=!guide && !/^zh(?:[-_]|$)/i.test(root.lang||"zh");
    showOffer("home",guide||(home&&document.querySelector(homeIcon)),english);
    showOffer("sidebar",shortcuts,english);
  }
  function clearIfUnchanged(snapshot) {
    const node=snapshot.el;
    const unchanged=()=>!snapshot.edited && !composingEditor && node===watchedEditor &&
      node===editor() && currentPath===snapshot.path && location.pathname===snapshot.path &&
      visible(node) && node.innerHTML===snapshot.html && !hasAttachments(node);
    if(!unchanged())return;
    const selection=getSelection();
    if(document.activeElement!==node){
      node.focus({preventScroll:true});
      if(document.activeElement!==node || !unchanged())return;
    }
    const range=document.createRange();range.selectNodeContents(node);
    selection.removeAllRanges();selection.addRange(range);
    document.execCommand("delete",false);
    node.blur();
  }
  function hasAttachments(el) {
    return !!(root.hasAttribute("data-solnext-uploading") ||
      el?.querySelector('img,[contenteditable=false]') ||
      current?.querySelector('[data-composer-attachment-pill],[data-inline-selection-pill],[data-composer-attachments][data-visible-attachments]:not([data-visible-attachments="false"]):not([data-visible-attachments="0"])'));
  }
  // Bound checkpoints to the current document and editor. Hold a draft in
  // Android memory across local-server/WebView failures, never in web storage.
  let watchedEditor=null, composingEditor=null, checkpointTimer=0, lastDraft=null, restore=null;
  let checkpointDue=0, committedAt=null;
  const now=()=>globalThis.performance?.now()??Date.now();
  function cancelCheckpoint(){
    if(checkpointTimer)clearTimeout(checkpointTimer);
    checkpointTimer=0;
  }
  const draftPath=()=>/^\/thread\/[A-Za-z0-9_-]{1,160}$/.test(location.pathname) ? location.pathname : "/";
  const plainText=el=>{const value=el?.innerText;return value?.trim()?value:""};
  function checkpoint(){
    cancelCheckpoint();
    const el=editor();
    if(!port || el!==watchedEditor || composingEditor===el || currentPath!==location.pathname || !visible(el))return;
    const path=draftPath();
    let draft=plainText(el);
    if(draft.length>24000 || hasAttachments(el))draft="";
    if(restore && restore.path===path && !draft)return;
    if(lastDraft?.path===path && lastDraft.draft===draft)return;
    lastDraft={path,draft};
    post({type:"checkpoint",path,draft});
  }
  // A candidate string belongs to the keyboard. Only checkpoint committed
  // edits, and never walk the document for an individual character change.
  function deferCheckpoint(){
    if(!watchedEditor || composingEditor)return;
    checkpointDue=now()+160;
    if(!checkpointTimer)checkpointTimer=setTimeout(flushCheckpoint,160);
  }
  function flushCheckpoint(){
    const remaining=checkpointDue-now();
    checkpointTimer=remaining>0?setTimeout(flushCheckpoint,Math.ceil(remaining)):0;
    if(!checkpointTimer)checkpoint();
  }
  function emptyEditor(el){
    if(!el.firstChild)return true;
    const block=el.firstChild;
    if(block.nextSibling)return false;
    if(block.nodeType===3)return block.length===0;
    if(block.nodeName==="BR")return true;
    if(block.nodeName!=="P"&&block.nodeName!=="DIV")return false;
    const only=block.firstChild;
    return !only || (!only.nextSibling && (only.nodeName==="BR" || (only.nodeType===3 && only.length===0)));
  }
  const draftObserver=new MutationObserver(()=>{
    if(!watchedEditor || composingEditor)return;
    if(pending?.el===watchedEditor)pending.edited=true;
    // Clear a sent or erased draft immediately, also for ProseMirror's empty paragraph.
    if(emptyEditor(watchedEditor))checkpoint();
    else deferCheckpoint();
  });
  document.addEventListener("input",event=>{
    // An edit followed by undo can produce the original HTML before an acknowledgement.
    if(pending?.el.contains(event.target))pending.edited=true;
  },true);
  document.addEventListener("compositionstart",event=>{
    if(!watchedEditor?.contains(event.target))return;
    cancelCheckpoint();
    if(pending?.el===watchedEditor)pending.edited=true;
    committedAt=null;
    composingEditor=watchedEditor;
  },true);
  document.addEventListener("compositionend",event=>{
    if(!watchedEditor?.contains(event.target))return;
    composingEditor=null;
    committedAt=event.timeStamp??now();
    deferCheckpoint();
    if(restore || draftResult)schedule();
  },true);
  // Some IMEs emit a second, unmarked Enter immediately after committing.
  // A key release or the next physical key starts a new gesture.
  function commitEcho(event){
    if(committedAt===null)return false;
    const elapsed=(event.timeStamp??now())-committedAt;
    return elapsed>=0 && elapsed<32;
  }
  window.addEventListener("keyup",event=>{
    if(committedAt!==null && event.key==="Enter" && watchedEditor?.contains(event.target))committedAt=null;
  },true);
  function followEditor(el){
    if(watchedEditor===el)return;
    cancelCheckpoint();
    if(pending && pending.el===watchedEditor)pending.edited=true;
    draftObserver.disconnect();
    composingEditor=null;committedAt=null;
    watchedEditor=el;
    if(!el)return;
    // The native renderer clears its contenteditable programmatically on send.
    draftObserver.observe(el,{childList:true,subtree:true,characterData:true});
    if(!emptyEditor(el) && el.textContent.trim())deferCheckpoint();
  }
  document.addEventListener("focusout",e=>{
    if(!watchedEditor?.contains(e.target))return;
    // Some IMEs lose focus without a final compositionend. Re-read after
    // Android has finished committing or cancelling the candidate.
    if(composingEditor){
      composingEditor=null;
      committedAt=e.timeStamp??now();
      deferCheckpoint();
    }
    else checkpoint();
  },true);
  window.addEventListener("pagehide",checkpoint);
  document.addEventListener("visibilitychange",()=>{if(document.hidden)checkpoint()});
  function insertPending(){
    const el=editor();
    followEditor(el);
    if((!restore && !draftResult) || !el || composingEditor===el || overlay())return;
    const path=draftPath();
    if(restore && restore.path===path){
      const text=plainText(el);
      if(text.trim()===restore.draft.trim())restore=null;
      else if(!text && !hasAttachments(el)){
        if(window.codexAppendDraft?.(restore.draft,el))restore=null;
      } else {
        // A newer renderer draft wins. Do not silently append stale or duplicate text.
        toast("已保留当前会话中的草稿");
        restore=null;
      }
    }
    if(draftResult && draftResult.path===path && window.codexAppendDraft?.(draftResult.text,el))draftResult=null;
  }
  function reconnect(){
    const el=editor();
    if(composingEditor){toast("请先确认输入法候选词");return}
    if(busy||hasAttachments(el)){toast("请先处理附件或等待任务提交完成");return}
    if(current?.querySelector('button[aria-label^="停止"],button[aria-label^="Stop"]')){
      toast("请先停止当前回复或等待完成");return;
    }
    if(!el){toast("请等输入框加载完成再重新连接");return}
    const draft=plainText(el);
    if(draft.length>24000) {toast("草稿过长，请先保存");return}
    cancelCheckpoint();
    post({type:"reconnect",path:draftPath(),draft});
  }
  function submit(){
    const el=editor();
    if(!active||!el||busy||action==="启动中"||composingEditor===el||overlay())return;
    if(currentPath!==location.pathname || el!==watchedEditor || !visible(el)){schedule();return}
    if(!port){toast("连接已断开，已保留草稿");return}
    if(hasAttachments(el)){
      toast("虚拟屏接收文字指令，附件请在对话中发送");return;
    }
    const text=el.innerText.trim();
    if(!text){el.focus();return}
    if(text.length>12000){toast("指令过长，请分段发送");return}
    const id=crypto.randomUUID?.()||String(Date.now());
    pending={id,el,html:el.innerHTML,path:currentPath,edited:false};
    busy=true;reflect();sync();
    post({type:"send",id,text,target});
  }
  function mountControls(){
    const next=findComposer();
    if(!next){followEditor(null);current=null;toggle.remove();send.remove();voiceBtn.remove();return}
    current=next;
    mountContextActions();
    const lead=next.querySelector("[data-composer-leading-controls]")?.firstElementChild;
    if(active && lead && toggle.parentElement!==lead)lead.append(toggle);
    else if(!active)toggle.remove();
    const trail=next.querySelector("[data-composer-trailing-controls]");
    const regular=trail && [...trail.querySelectorAll("button")].find(el=>el!==send && el!==voiceBtn &&
      (el.querySelector(".icon-primary-action") || /^(发送|Send|提交|补充|排队|停止|Stop|Queue|Steer)/i.test(el.getAttribute("aria-label")||"")));
    const previous=next.querySelector("[data-codex-phone-primary]");
    if(!active){
      if(typeof next.querySelectorAll==="function"){
        for(const hiddenBtn of next.querySelectorAll("[data-codex-phone-primary]")){
          hiddenBtn.removeAttribute("data-codex-phone-primary");
        }
      } else if(previous) {
        previous.removeAttribute("data-codex-phone-primary");
      }
    }else if(previous && previous!==regular){
      previous.removeAttribute("data-codex-phone-primary");
    }
    if(active && regular) {
      if(previous!==regular)regular.setAttribute("data-codex-phone-primary","");
      if(send.previousElementSibling!==regular)regular.after(send);
    }else if(active && trail) {
      if(!trail.contains(send))trail.append(send);
    }else send.remove();
    // Official Codex Desktop composer trailing slot: place the realtime voice waveform
    // button directly to the left of the primary circular send/stop button.
    const anchor=active ? send : regular;
    if(trail) {
      if(anchor && anchor.parentElement) {
        if(voiceBtn.nextElementSibling!==anchor || voiceBtn.parentElement!==anchor.parentElement) {
          anchor.before(voiceBtn);
        }
      } else if(!trail.contains(voiceBtn)) {
        trail.append(voiceBtn);
      }
    } else {
      voiceBtn.remove();
    }
    insertPending();
  }
  function sync(mount=true) {
    if(!port||!document.body)return;
    if(currentPath!==location.pathname) {
      mount=true;
      currentPath=location.pathname;
      restore=null;draftResult=null;lastDraft=null;
      followEditor(null);
      post({type:"checkpoint",path:draftPath(),draft:""});
      if(active&&!busy){active=false;reflect();post({type:"mode",task:false})}
    }
    // Keyboard, ResizeObserver and scroll frames only need geometry. A width
    // breakpoint or a replaced editor can change which composer is visible.
    if(mount || mountedWidth!==innerWidth || (current && (!current.isConnected || !watchedEditor?.isConnected))){
      mountedWidth=innerWidth;
      layoutLayers=null;
      mountSidebar();
      mountProfileMenu();
      mountControls();
      mountOffers();
      mountHomeCommunity();
      mount=true;
    }
    const dark=root.dataset.theme==="dark" || (!root.dataset.theme && matchMedia("(prefers-color-scheme:dark)").matches);
    // Preview only requests a rectangle. It must never enable task controls,
    // intercept the renderer's Enter key, or change where a draft is sent.
    const watch=active||preview?current:null;
    const header=!mount&&watch===observed&&observedHeader?.isConnected
      ?observedHeader:watch?.closest("main")?.querySelector(titlebar);
    const r=watch?.getBoundingClientRect();
    const view=window.visualViewport;
    const width=view?.width||innerWidth||1, height=view?.height||innerHeight||1;
    const left=view?.offsetLeft||0, top=view?.offsetTop||0;
    const start=Math.max(46,(header?.getBoundingClientRect().bottom||0)-top);
    const end=r?r.top-top:0;
    const round=n=>Math.round(Math.min(1,Math.max(0,n))*10000)/10000;
    const available=!!r&&!document.hidden&&end>start+6&&end<height&&
      r.right>left&&r.left<left+width&&getComputedStyle(watch).visibility!=="hidden"&&
      !browserSurfaces.size&&!overlay(blockers);
    const x=round(r?(r.left-left)/width:0),right=round(r?(r.right-left)/width:1);
    const y=round(start/height),bottom=round(end/height);
    // Compare the rounded wire values. The observed DOM nodes can change
    // even when their bounds don't, so always update the observer below.
    if(!lastLayout || dark!==lastLayout.dark || available!==lastLayout.available ||
        !Object.is(x,lastLayout.x) || !Object.is(right,lastLayout.right) ||
        !Object.is(y,lastLayout.y) || !Object.is(bottom,lastLayout.bottom)){
      const layout={type:"layout",dark,available,x,right,y,bottom};
      post(layout);
      lastLayout=layout;
    }
    if(observed!==watch || observedHeader!==header){
      observer.disconnect();observed=watch;observedHeader=header;
      if(watch)observer.observe(watch);
      if(header)observer.observe(header);
    }
  }
  let observed=null,observedHeader;
  const observer=new ResizeObserver(measureSoon);
  function measureSoon(){
    if(active||preview)requestSync();
  }
  function schedule(){
    controlsDirty=true;
    requestSync();
  }
  function requestSync(){
    if(queued||!port)return;
    queued=true;
    requestAnimationFrame(()=>{
      queued=false;
      const mount=controlsDirty;
      controlsDirty=false;
      sync(mount);
    });
  }
  window.addEventListener("message",event=>{
    if(event.data!=="codex.mobile/1" || event.ports?.length!==1 || event.source!=null)return;
    if(port && busy){pending=null;busy=false;toast("连接已恢复，请先核对当前任务进度")}
    port?.close();
    removeOffer("home");
    removeOffer("sidebar");
    removeHomeCommunity();
    modelOffer="";
    offerDismissed=false;
    port=event.ports[0];lastLayout=null;
    reflectReplyAnimation(false);
    const attached=port;
    port.onmessage=e=>{
      if(attached!==port)return;
      let msg;
      try {msg=JSON.parse(e.data)}catch{return}
      if(!msg || typeof msg.type!=="string")return;
      if(msg.type==="float-return"){
        closeContextActions();
        if(!document.querySelector('dialog[open],[role="alertdialog"],[role="dialog"]')){
          window.codexSettingsBack?.();
          window.__codexMobile?.closeIfOpen();
        }
        schedule();
        return;
      }
      if(msg.type==="browser-state"){window.solnextBrowser?.receive(msg);return}
      if(msg.type==="codex-tab-open"){window.solnextBrowser?.open(msg.url,msg.requestId);return}
      if(msg.type==="codex-link"){window.solnextBrowser?.follow?.(msg.url);return}
      if(msg.type==="reconnect"){reconnect();return}
      if(msg.type==="restore"){
        if(location.pathname===msg.path && msg.draft)restore={path:msg.path,draft:msg.draft};
      }else if(msg.type==="state"){
        if(typeof msg.replyAnimation==="boolean")reflectReplyAnimation(msg.replyAnimation);
        if(typeof msg.systemDark==="boolean"){
          const theme=msg.systemDark?"dark":"light";
          if(sessionStorage.getItem("solnext.systemTheme")!==theme){
            sessionStorage.setItem("solnext.systemTheme",theme);
            window.dispatchEvent(new Event("solnext-theme-change"));
          }
        }
        modelOffer=!offerDismissed && msg.modelOffer==="plans"?"plans":"";
        preview=msg.preview===true;
        voiceActive=msg.voiceActive===true;
        active=!!msg.task;target=msg.target||"";taskRunning=!!msg.running;action=msg.action||"运行";reflect();
      }else if(msg.type==="resolved"&&pending?.id===msg.id){
        const task=pending;
        busy=false;pending=null;
        if(msg.accepted)clearIfUnchanged(task);
        else toast("指令未确认，请先核对屏幕。草稿已保留");
        reflect();
      }else if(msg.type==="quote"){
        active=false;reflect();draftResult={path:draftPath(),text:msg.text};
      }
      schedule();
    };
    browserSurfaces.clear();
    window.solnextBrowser?.connect(forwardBrowser);
    root.setAttribute("data-phone-client","");
    reflect();sync();syncSettings();post({type:"ready"});
  },true);
  window.addEventListener("keydown",event=>{
    if((event.key==="Enter" || event.key===" ")&&!event.isComposing)routePet(event);
    if(event.key!=="Enter"){
      if(!event.isComposing && event.keyCode!==229)committedAt=null;
      return;
    }
    if(!watchedEditor?.contains(event.target))return;
    if(composingEditor || event.isComposing || event.keyCode===229){
      // Let the keyboard accept its candidate without submitting a second task.
      committedAt=event.timeStamp??now();
      event.stopImmediatePropagation?.();
      return;
    }
    if(event.shiftKey)return;
    if(commitEcho(event)){
      event.preventDefault();event.stopImmediatePropagation();return;
    }
    if(!active || !current?.contains(event.target) || overlay())return;
    event.preventDefault();event.stopImmediatePropagation();
    if(event.isTrusted&&!event.repeat)submit();
  },true);
  window.addEventListener("click",event=>{
    routePet(event);
    const link=event.target.closest?.('a[href]');
    if(port&&link&&event.isTrusted&&!link.hasAttribute("download")&&!event.defaultPrevented&&link.protocol==="https:"&&link.origin!==location.origin){
      event.preventDefault();event.stopImmediatePropagation();
      window.solnextBrowser?.follow?.(link.href);
      return;
    }
    if(!active||!current?.contains(event.target))return;
    if(event.target.closest("[data-codex-phone-primary]")){
      event.preventDefault();event.stopImmediatePropagation();
      if(event.isTrusted)submit();
    }
  },true);
  window.addEventListener("submit",event=>{
    if(!active||(!current?.contains(event.target)&&!event.target.contains(current)))return;
    event.preventDefault();event.stopImmediatePropagation();
    if(event.isTrusted&&!commitEcho(event))submit();
  },true);
  window.codexPhoneBack=()=>{
    if(closeContextActions())return true;
    if(active && !overlay()){choose(false);return true}
    return false;
  };
  const attachmentNodes="[data-composer-attachments],[data-composer-attachment-pill],[data-inline-selection-pill]";
  const controls=[composerSelector,editorSelector,"[data-composer-leading-controls]","[data-composer-trailing-controls]",contextSection,titlebar,"#app-shell-sidebar","[data-app-action-sidebar-scroll]","[data-sidebar-destination]","[data-phone-shortcuts]","[data-solnext-home-guide]",'[data-testid="home-icon"]',"[data-phone-model-offer]",homeFeedComposer,"[data-phone-home-community]",profileMenu,menuKey].join(",");
  const watched=[controls,blockers].join(",");
  const streamedText="[data-markdown-animated],[data-markdown-copy-content],pre,code";
  const transcript='[data-thread-user-message-navigation-content],[data-markdown-text-style="assistant-message"]';
  const chatContent=transcript+","+streamedText;
  const layerAttributes=["open","hidden","inert","aria-hidden","data-state","aria-expanded","role"];
  const layerTargets=[blockers,"dialog",reasoning,composerSelector,titlebar].join(",");
  // React can replace a text node for every token. Such changes cannot add or
  // remove a control. The editor and its geometry have separate observers.
  function textOnly(change){
    if(change.type!=="childList")return false;
    const added=change.addedNodes,removed=change.removedNodes;
    return (added.length===1||removed.length===1) &&
      (!added.length || added.length===1&&added[0].nodeType===3) &&
      (!removed.length || removed.length===1&&removed[0].nodeType===3);
  }
  new MutationObserver(changes=>{
    if(changes.every(textOnly))return;
    // One ID lookup on entry. Once mounted, only the settings workspace is watched.
    if(port && !settingsQueued && !settingsHost?.isConnected &&
       (settingsHost || document.getElementById?.("settings-search")))queueSettings();
    // File pills live outside the contenteditable. Adding one invalidates
    // the text-only checkpoint. Removing the last one makes it restorable.
    if(watchedEditor && !composingEditor && changes.some(change=>{
      if(textOnly(change))return false;
      if(change.type==="attributes")return change.attributeName==="data-visible-attachments" ||
        change.attributeName==="data-solnext-uploading";
      if(!current?.contains(change.target))return false;
      for(const list of [change.addedNodes,change.removedNodes])for(const n of list){
        if(n.nodeType===1 && (n.matches(attachmentNodes)||(n.childElementCount&&n.querySelector(attachmentNodes))))return true;
      }
      return false;
    }))checkpoint();
    if(queued&&controlsDirty)return;
    const needsLayers=active||preview||restore||draftResult;
    const selector=needsLayers?watched:controls;
    // A dialog inside a turn can suspend preview or pending draft insertion.
    // In ordinary chat the transcript contains no phone controls.
    const ignored=needsLayers?streamedText:chatContent;
    for(const change of changes){
      if(textOnly(change))continue;
      if(change.type==="attributes"){
        if(layerAttributes.includes(change.attributeName)){
          if(!needsLayers)continue;
          const el=change.target;
          if(change.attributeName!=="role"&&!el.matches(layerTargets)&&
             !(["hidden","inert","aria-hidden"].includes(change.attributeName)&&el.querySelector(layerTargets)))continue;
        }
        schedule();return;
      }
      if(watchedEditor?.contains(change.target)||change.target.closest?.(ignored))continue;
      if(change.target.closest?.("[data-composer-trailing-controls],[data-composer-leading-controls],header[data-app-shell-titlebar]")){schedule();return}
      for(const list of [change.addedNodes,change.removedNodes])for(const n of list){
        if(n.nodeType!==1 || (!needsLayers && n.matches(transcript)))continue;
        if(n.matches(selector)||(n.childElementCount&&n.querySelector(selector))){schedule();return}
      }
    }
  }).observe(root,{subtree:true,childList:true,attributes:true,attributeFilter:["data-theme","data-visible-attachments","data-solnext-uploading","data-codex-drawer-open","data-codex-right-open",...layerAttributes]});
  for(const name of ["popstate","pageshow","focus"])window.addEventListener(name,schedule,{passive:true});
  window.addEventListener("resize",()=>mountedWidth!==innerWidth?schedule():measureSoon(),{passive:true});
  window.visualViewport?.addEventListener("resize",measureSoon);
  window.visualViewport?.addEventListener("scroll",measureSoon,{passive:true});
  // The short home page scrolls its own container to reveal the composer.
  // Scrolling the transcript or inside the text editor cannot move the card.
  document.addEventListener("scroll",event=>{
    if((active || preview) && current && (event.target===document || event.target.contains?.(current)))measureSoon();
  },{capture:true,passive:true});
  document.addEventListener("visibilitychange",measureSoon);
  const editableInputSelector='[contenteditable="true"],textarea,input:not([type="checkbox"]):not([type="radio"]):not([type="button"]):not([type="submit"]):not([type="file"]):not([type="hidden"])';
  let lastComposerFocusAt=0;
  let lastComposerTypingAt=0;
  function notifyComposerFocus(){
    if(!port)return;
    const t=now();
    if(t-lastComposerFocusAt<120)return;
    lastComposerFocusAt=t;
    post({type:"composer-focus"});
  }
  function notifyComposerTyping(){
    if(!port)return;
    const t=now();
    if(t-lastComposerTypingAt<1200)return;
    lastComposerTypingAt=t;
    post({type:"composer-typing"});
  }
  document.addEventListener("pointerdown",event=>{
    if(!event.isTrusted)return;
    const target=event.target;
    if(!target || typeof target.closest!=="function")return;
    if(target.closest('button,a,[role="button"],[data-composer-leading-controls],[data-composer-trailing-controls]'))return;
    if(target.closest(editableInputSelector)){
      notifyComposerFocus();
      return;
    }
    const owner=target.closest(composerSelector);
    if(owner && owner.querySelector(editorSelector)){
      notifyComposerFocus();
    }
  },{capture:true,passive:true});
  document.addEventListener("click",event=>{
    if(!event.isTrusted)return;
    const target=event.target;
    if(!target || typeof target.closest!=="function")return;
    if(target.closest('button,a,[role="button"],[data-composer-leading-controls],[data-composer-trailing-controls]'))return;
    const edit=target.closest(editableInputSelector) || target.closest(composerSelector)?.querySelector(editorSelector);
    if(edit && visible(edit)){
      if(document.activeElement!==edit)edit.focus({preventScroll:true});
      lastComposerFocusAt=0;
      notifyComposerFocus();
    }
  },{capture:true,passive:true});
  document.addEventListener("focusin",event=>{
    const target=event.target;
    const owner=target?.closest?.(composerSelector);
    if(owner&&owner!==current)schedule();
    else if(owner)measureSoon();
    if(target && typeof target.closest==="function" && target.closest(editableInputSelector)){
      notifyComposerFocus();
    }
  });
  document.addEventListener("input",event=>{
    const target=event.target;
    if(target && typeof target.closest==="function" && target.closest(editableInputSelector)){
      notifyComposerTyping();
    }
  },{capture:true,passive:true});
  document.addEventListener("DOMContentLoaded",schedule,{once:true});
})();
