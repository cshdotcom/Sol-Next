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
    desktop:'<rect x="2" y="3" width="20" height="14" rx="2"/><path d="M8 3v14M4.5 7h1m-1 3h1M12 17v4m-4 0h8"/>',
    commands:'<rect x="3" y="4" width="18" height="16" rx="3"/><path d="m7 9 3 3-3 3m6 0h4"/>',
    globe:'<circle cx="12" cy="12" r="9"/><ellipse cx="12" cy="12" rx="4" ry="9"/><path d="M3 12h18M5 6.5q7 3 14 0M5 17.5q7-3 14 0"/>',
    tips:'<path d="M9 18h6M10 21h4M9 15c0-3-4-3-4-7a7 7 0 0 1 14 0c0 4-4 4-4 7Z"/><path d="m10 8 2 2 2-2m-2 2v5"/>',
    system:'<rect x="5" y="5" width="14" height="14" rx="3"/><rect x="9" y="9" width="6" height="6" rx="1"/><path d="M9 2v3m6-3v3M9 19v3m6-3v3M2 9h3m-3 6h3m14-6h3m-3 6h3"/>',
    speak:'<path d="M3 10v4m4.5-8v12M12 3v18m4.5-14v10M21 9v6" stroke-width="2.5"/>',
    packs:'<path d="M12 2.5 3.5 7v10L12 21.5l8.5-4.5V7L12 2.5Z"/><path d="M3.5 7 12 11.5 20.5 7M12 11.5v10"/>',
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
    codexVoice:'<path class="skydive-mark" fill="currentColor" stroke="none" fill-rule="evenodd" d="M 511.74 76.27 C 580.36 57.96 656.61 75.72 710.44 129.55 C 764.28 183.39 782.04 259.64 763.73 328.26 L 763.73 328.27 C 813.90 378.54 836.64 453.46 816.94 527.00 C 797.24 600.54 740.08 654.04 671.49 672.50 L 671.49 672.50 C 653.04 741.08 599.54 798.24 526.00 817.94 C 452.46 837.64 377.54 814.90 327.27 764.73 L 327.27 764.73 C 258.64 783.04 182.39 765.28 128.56 711.45 C 74.72 657.61 56.96 581.36 75.27 512.74 L 75.27 512.74 C 25.10 462.46 2.36 387.55 22.06 314.01 C 41.76 240.47 98.92 186.96 167.51 168.51 L 167.51 168.51 C 185.96 99.92 239.46 42.77 313.01 23.06 C 386.55 3.35 461.46 26.10 511.74 76.27 Z M 337.58 287.59 C 309.75 277.98 283.34 305.63 292.50 334.76 L 366.52 569.59 C 376.71 601.87 419.46 604.28 432.91 573.34 L 474.36 477.92 L 565.52 434.55 C 595.09 420.47 592.80 375.73 561.95 365.06 L 337.58 287.59 Z"/>',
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
  let pending=null, current=null, lastLayout=null, queued=false, alertTimer=0;
  const quotes=[], received=new Map();
  let chatVoice=false, spokenTurn=null, voiceTimer=0;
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
  window.codexDesktopSignal=(signal,enabled,id)=>{
    if(typeof enabled!=="boolean")return;
    if(signal==="display")post({type:"desktop-display",enabled});
    if(signal==="notice"&&typeof id==="string"&&/^[0-9a-f-]{36}$/.test(id))
      post({type:"desktop-notice",enabled,id});
  };
  // These are Android destinations, separate from the renderer's own controls.
  const mobileStrings = new Map([
    ["我的 Dot","My Dot"],["连接电脑","Connect computer"],
    ["模型设置","Models"],["权限与设备","Permissions & devices"],["含悬浮窗","Includes overlay"],
    ["桌面布局","Desktop layout"],["手机布局","Phone layout"],["命令面板","Codex terminal"],
    ["全球社区","Global community"],["玩机助手","Tips"],["Root 助手","Root assistant"],
    ["请查看对话中的代码","See the code in chat"],["Codex 实时语音","Talk with Codex"],["结束语音对话","End voice chat"],
    ["Skydive 实时看屏","Skydive live screen"],["停止 Skydive","Stop Skydive"],
    ["返回对话","Back to chat"],["启动中虚拟屏任务","Starting virtual screen"],["连接虚拟屏任务","Connect virtual screen"],
    ["输入虚拟屏任务","Type on virtual screen"],["补充虚拟屏任务","Add instructions"],
    ["扩展与工具包","Extension packs"],["按需热下载","On-demand packs"],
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
    ["正在连接手机服务","Connecting to phone services"],
    ["请先提交或保存草稿，再开启语音","Send or save your draft before starting voice."],
    ["请先处理输入框中的附件","Send or remove attachments first."],
    ["请先完成正在输入的文字","Finish composing your text first."],
    ["请先关闭打开的菜单或弹窗","Close the open menu or dialog first."],
    ["当前回复结束后即可开始语音","Wait for the current reply to finish."],
    ["请返回普通对话再开启语音","Switch back to regular chat to start voice."],
    ["请先结束 Skydive 看屏语音","End Skydive before starting voice chat."],
    ["请先处理待插入的内容","Review pending content before starting voice."],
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
    if(heading && settingsRow?.lang===root.lang && settingsRow?.dataset.phoneSettings===slug && settingsRow.previousElementSibling===heading)return;
    settingsRow?.remove();
    settingsRow=null;
    replyToggle=replyHint=null;
    if(!heading)return;
    const row=document.createElement("div");
    row.dataset.phoneSettings=slug;row.lang=root.lang;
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
  toggle.insertAdjacentHTML("beforeend","<span>"+localLabel("虚拟屏")+"</span><i></i>");
  const send=button("arrow","运行虚拟屏任务",()=>submit());
  send.id="codex-phone-send";
  const voiceBtn=document.createElement("button");
  voiceBtn.type="button";
  voiceBtn.id="codex-phone-voice";
  voiceBtn.setAttribute("aria-label",localLabel("Skydive 实时看屏"));
  voiceBtn.innerHTML=svg("codexVoice","0 0 840 840",20);
  voiceBtn.addEventListener("pointerdown",e=>e.preventDefault());
  voiceBtn.addEventListener("click",e=>{
    e.preventDefault();e.stopPropagation();
    if(!e.isTrusted)return;
    if(!port){toast("正在连接手机服务");return}
    post({type:"voice-toggle"});
  });
  const chatBtn=button("speak",localLabel("Codex 实时语音"),()=>{
    if(!port)return toast(localLabel("正在连接手机服务"));
    if(currentPath!==location.pathname)sync();
    if(chatVoice)return post({type:"chat-voice-end"});
    const el=editor(),path=location.pathname;
    const reason=voiceActive?"请先结束 Skydive 看屏语音":
      active || path!==draftPath()?"请返回普通对话再开启语音":
      busy?"请等待任务提交完成":!visible(el)?"浏览器尚未就绪，请稍后重试":
      composingEditor?"请先完成正在输入的文字":plainText(el)?"请先提交或保存草稿，再开启语音":
      hasAttachments(el)?"请先处理输入框中的附件":overlay(blockers)?"请先关闭打开的菜单或弹窗":
      restore || quotes.some(q=>q.path===path)?"请先处理待插入的内容":
      generatingReply()?"当前回复结束后即可开始语音":"";
    if(reason)return toast(localLabel(reason));
    post({type:"chat-voice-toggle",path});
  });
  chatBtn.id="codex-chat-voice";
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
    const label=localLabel(active?"返回对话":"虚拟屏任务");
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
    send.setAttribute("aria-label",localLabel(action+"虚拟屏任务"));
    send.title=localLabel(action+"虚拟屏任务");
    send.toggleAttribute("data-pending",busy||action==="启动中");
    voiceBtn.setAttribute("aria-pressed",String(voiceActive));
    voiceBtn.toggleAttribute("data-voice-active",voiceActive);
    const vLabel=localLabel(voiceActive?"停止 Skydive":"Skydive 实时看屏");
    chatBtn.title=localLabel(chatVoice?"结束语音对话":"Codex 实时语音");
    chatBtn.setAttribute("aria-label",chatBtn.title);
    chatBtn.setAttribute("aria-pressed",String(chatVoice));
    voiceBtn.setAttribute("aria-label",vLabel);
    voiceBtn.title=vLabel;
  }
  // A different viewport on the same renderer keeps open tabs, the draft, and live streams intact.
  const desktopCommands=new Map([
    ["commands",{type:"command-menu",source:"sidebar"}],
    ["files",{type:"file-search-command-menu"}],
    ["chats",{type:"chat-search-command-menu",source:"command_menu"}],
    ["find",{type:"find-in-thread"}],
    ["settings",{type:"run-command",id:"settings"}],
    ["folder",{type:"run-command",id:"openFolder"}],
    ["terminal",{type:"run-command",id:"toggleTerminal"}],
    ["tree",{type:"run-command",id:"toggleFileTreePanel"}],
    ["review",{type:"run-command",id:"openReviewTab"}],
    ["skills",{type:"run-command",id:"openSkills"}],
    ["mcp",{type:"run-command",id:"mcpSettings"}],
    ["automations",{type:"run-command",id:"manageTasks"}],
    ["shortcuts",{type:"run-command",id:"keyboardShortcuts"}],
    ["browser",{type:"run-command",id:"newTab"}],
    ["back",{type:"run-command",id:"navigateBack"}],
    ["forward",{type:"run-command",id:"navigateForward"}],
    ["sidebar",{type:"toggle-sidebar"}],
  ]);
  let desktop=false, originalViewport=null;
  function desktopAction(name) {
    if(name==="desktop"||name==="phone"){
      const enable=name==="desktop";
      if(desktop===enable)return;
      let meta=document.querySelector('meta[name="viewport"]');
      if(!meta){
        meta=document.createElement("meta");
        meta.name="viewport";document.head.append(meta);
      }
      if(enable)originalViewport=meta.content;
      desktop=enable;
      root.toggleAttribute("data-phone-wide",desktop);
      // Leave the initial scale unspecified so WebView fits both orientations.
      meta.content=desktop?"width=1180, minimum-scale=0.15, maximum-scale=5, user-scalable=yes":
        (originalViewport||"width=device-width, initial-scale=1");
      post({type:"desktop-layout",wide:desktop});
      shortcuts?.remove();shortcuts=null;
      schedule();
      return;
    }
    const data=desktopCommands.get(name);
    if(data && !document.hidden && !overlay())
      window.dispatchEvent(new MessageEvent("message",{data:{...data},origin:location.origin,source:window}));
  }
  // Delegate to the shipped renderer's own command registry, including its
  // account checks, launch policy, WebRTC transport and thread lifecycle.
  // An unavailable desktop command never falls through to a second microphone.
  let official=null;
  function voiceCommand(id){
    window.dispatchEvent(new MessageEvent("message",{data:{type:"run-command",id},
      origin:location.origin,source:window}));
  }
  function endOfficial(unavailable=false){
    const call=official;
    if(!call)return;
    official=null;
    clearInterval(call.watch);
    if(call.media.getUserMedia===call.scoped) {
      if(call.descriptor)Object.defineProperty(call.media,"getUserMedia",call.descriptor);
      else delete call.media.getUserMedia;
    }
    for(const track of call.tracks)track.stop();
    voiceCommand("realtimeVoice.endCall");
    post({type:"official-voice-ended",id:call.id,unavailable});
  }
  function startOfficial(msg){
    const media=window.navigator?.mediaDevices, el=editor();
    if(official?.id===msg.id)return;
    const reject=()=>post({type:"official-voice-ended",id:msg.id,unavailable:true});
    if(official||!media?.getUserMedia||!visible(el)||chatVoice||voiceActive||active||busy||
      document.hidden||composingEditor||plainText(el)||hasAttachments(el)||overlay(blockers)||
      !msg.id||msg.path!==location.pathname||msg.path!==draftPath()||msg.path==="/")return reject();
    const get=media.getUserMedia.bind(media);
    const call={id:msg.id,media,descriptor:Object.getOwnPropertyDescriptor(media,"getUserMedia"),
      path:msg.path,at:now(),tracks:[],requested:false};
    call.scoped=async constraints=>{
      if(official!==call||call.requested||!constraints?.audio||constraints.video||
         document.hidden||location.pathname!==call.path)throw new DOMException("Voice permission expired","NotAllowedError");
      call.requested=true;
      try {
        const stream=await get(constraints);
        if(official!==call||document.hidden||location.pathname!==call.path){
          stream.getTracks().forEach(track=>track.stop());
          throw new DOMException("Voice permission expired","NotAllowedError");
        }
        call.tracks=stream.getAudioTracks();
        if(!call.tracks.length)throw new Error("No microphone track");
        post({type:"official-voice-mic",id:call.id});
        return stream;
      }catch(error){if(official===call)endOfficial(true);throw error}
    };
    try {Object.defineProperty(media,"getUserMedia",{value:call.scoped,configurable:true})}
    catch{return reject()}
    official=call;
    call.watch=setInterval(()=>{
      if(official!==call)return;
      if(document.hidden||location.pathname!==call.path||active||voiceActive)return endOfficial();
      if(call.tracks.length)return call.tracks.some(t=>t.readyState==="live")?undefined:endOfficial();
      if(now()-call.at>=12000)endOfficial(true);
    },400);
    voiceCommand("composer.startVoiceMode");
  }
  document.addEventListener("visibilitychange",()=>{if(document.hidden)endOfficial()});
  window.addEventListener("pagehide",()=>endOfficial());
  const destinations=[
    ["desktop","桌面布局"],["commands","命令面板"],
    ["globe","全球社区"],["system","Root 助手"],
    ["floating","悬浮窗与共享"],["browser","内置浏览器"],["calls","AI 接打电话"],
    ["mydot","我的 Dot"],["computer","连接电脑"],
    ["models","模型设置"],["permissions","权限与连接"],["community","用户群与支持"],["reconnect","重新连接"]
  ];
  // Desktop profileFooter.showPet / hidePet / showMini dispatch official
  // avatar-overlay-open directly to Codex main process (rendered via official
  // /avatar-overlay companion frame). Only hide desktop keyboard shortcut hints
  // and close the mobile drawer when the user taps the item.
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
  function routePet(event){
    if(!port || !event.isTrusted || event.defaultPrevented || document.hidden)return;
    const item=event.target.closest?.('[role="menuitem"]');
    if(!item || !profileOwner(item.closest(profileMenu)) || !petRow(item) || !visible(item) ||
       item.closest('[aria-disabled="true"],[data-disabled],[data-state="closed"]'))return;
    // Allow official Codex Desktop avatar-overlay-open flow to run untouched;
    // simply fold the mobile sidebar drawer afterward so the companion is visible.
    requestAnimationFrame(()=>{
      if(root.hasAttribute("data-codex-drawer-open"))window.__codexMobile?.closeIfOpen();
    });
  }
  new MutationObserver(()=>{
    if(!port)return;
    shortcuts?.remove();shortcuts=null;
    reflect();queueSettings();schedule();
  }).observe(root,{attributes:true,attributeFilter:["lang"]});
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
      const label=localLabel(name==="desktop"&&desktop?"手机布局":textLabel);
      const entry=button(name==="desktop"&&desktop?"phone":name,label,()=>{
        if(!port || !group.isConnected || group!==shortcuts)return;
        if(busy){toast(localLabel("请等待任务提交完成"));return}
        if(name==="desktop"){desktopAction(desktop?"phone":"desktop");return}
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
  let homeWirelessNote=null;
  function removeHomeCommunity() {
    homeCommunityBar?.remove();
    homeCommunityBar=null;
    homeWirelessNote?.remove();
    homeWirelessNote=null;
  }
  function wirelessNoteText(lang) {
    if(/^zh[-_](?:Hant|TW|HK|MO)(?:[-_]|$)/i.test(lang))return "注意：無線偵錯配對後關閉 Wi-Fi 也可使用，無線偵錯一直保持連線狀態。";
    if(/^zh(?:[-_]|$)/i.test(lang))return "注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。";
    return "Note: After pairing Wireless debugging, it stays connected even if you turn off Wi-Fi.";
  }
  function mountHomeCommunity() {
    if(!port || location.pathname!=="/" || active || preview || busy || taskRunning || browserSurfaces.size){
      removeHomeCommunity();
      return;
    }
    const host=document.querySelector(homeFeedComposer);
    if(!host?.isConnected){removeHomeCommunity();return}
    const rawLang=root.lang||"zh";
    const english=!/^zh(?:[-_]|$)/i.test(rawLang);
    const langTag=english?"en":(/^zh[-_](?:Hant|TW|HK|MO)(?:[-_]|$)/i.test(rawLang)?"zh-TW":"zh");
    if(homeCommunityBar?.isConnected && homeCommunityBar.parentElement===host &&
        homeCommunityBar.dataset.homeCommunityLang===langTag &&
        homeWirelessNote?.isConnected && homeWirelessNote.parentElement===host)return;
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
    const note=document.createElement("p");
    note.dataset.phoneWirelessNote="";
    note.dataset.wirelessNoteLang=langTag;
    note.textContent=wirelessNoteText(rawLang);
    homeWirelessNote=note;
    host.append(bar,note);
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
    if(restore || quotes.length)schedule();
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
    if((!restore && !quotes.length) || !el || composingEditor===el || overlay(blockers) || !visible(el))return;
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
    if(location.pathname!==path || spokenTurn || chatVoice)return;
    const index=quotes.findIndex(q=>q.path===path);
    if(index<0)return;
    const q=quotes[index];
    if(!window.codexAppendDraft?.(q.text,el))return;
    quotes.splice(index,1);
    checkpoint();
    if(q.id) {
      received.set(q.id,path);
      if(received.size>128)received.delete(received.keys().next().value);
      post({type:"quote-ack",id:q.id,path});
    }
    if(quotes.some(x=>x.path===path))schedule();
  }
  // This is a turn in the existing chat. Never route speech through the screen executor.
  // Use the installed desktop renderer (26.1218). Only load its GPU worker during a voice session.
  let orb=null;
  async function showVoiceOrb(phase){
    if(!chatVoice || document.hidden){
      const old=orb;orb=null;
      old?.abort.abort();old?.renderer?.dispose();old?.host.remove();
      return;
    }
    const voiceActivity=phase==="WAIT"?"thinking":phase==="READ"?"speaking":"listening";
    if(orb){
      if(orb.inputs.voiceActivity!==voiceActivity){
        orb.inputs.voiceActivity=voiceActivity;
        orb.renderer?.setInputs({...orb.inputs});
      }
      return;
    }
    const host=document.createElement("div");
    host.id="codex-chat-voice-orb";
    host.setAttribute("data-realtime-voice-orb","");
    host.setAttribute("aria-hidden","true");
    chatBtn.append(host);
    const session=orb={host,abort:new AbortController(),inputs:{
      paletteIndex:0,phase:"active",voiceActivity,previewAudioLevel:0
    }};
    try {
      const [module,colors]=await Promise.all([
        import("/assets/async/929368.8d5f58cfd8.js"),
        import("/assets/async/677363.55f76fda63.js")
      ]);
      if(orb!==session)return;
      const palette={},exports={};
      const dependencies=id=>{
        if(id==="cfty")return palette;
        if(id==="EjEZ")return {l:{blue:"var(--phone-orb-blue)"}};
        throw Error("Incompatible Codex voice renderer");
      };
      dependencies.p="/";
      dependencies.b=document.baseURI;
      dependencies.u=id=>id===327154?"assets/async/327154.f6047f457d.js":"";
      dependencies.d=(target,getters,values)=>{
        for(const [key,get] of Object.entries(getters))Object.defineProperty(target,key,{get});
        if(values)Object.assign(target,values);
      };
      colors.__webpack_modules__.cfty({},palette,dependencies);
      module.__webpack_modules__.skUn({},exports,dependencies);
      const renderer=await exports.HorizonVoiceOrbController.create(host,{
        signal:session.abort.signal,getSize:()=>host.clientWidth,displayScale:0.85,
        presentation:"overlay",onDraw:()=>{},onRenderError:()=>host.setAttribute("data-fallback","")
      });
      if(orb!==session){renderer.dispose();return}
      session.renderer=renderer;
      renderer.setInputs({...session.inputs});
    }catch{
      if(orb===session)host.setAttribute("data-fallback","");
    }
  }
  document.addEventListener("visibilitychange",()=>{
    if(document.hidden && chatVoice){
      chatVoice=false;cancelSpoken();showVoiceOrb();post({type:"chat-voice-end"});
    }
  });
  window.navigation?.addEventListener("currententrychange",()=>{
    if(chatVoice && currentPath!==location.pathname)schedule();
  });
  // The navigation marker wraps the entire transcript, including old turns.
  const userText="[data-user-message-bubble]";
  const answerText='[data-completed-response-item] [data-markdown-text-style="assistant-message"]';
  const voiceRow=user=>user?.closest("[data-content-search-turn-key]") || user?.closest("[data-turn-key]");
  const voiceKey=row=>row?.dataset.contentSearchTurnKey || row?.dataset.turnKey;
  // Some Chat Completions providers never set the optional final_answer phase.
  // A completed item alone could still be a progress update. Observe only the
  // local desktop's turn lifecycle, and never read text from a window message.
  window.addEventListener("message",event=>{
    const turn=spokenTurn, msg=event.data;
    if(!turn?.sent || event.source!==window || event.origin!==location.origin ||
       msg?.type!=="mcp-notification" || msg.hostId!=="local" ||
       (msg.method!=="turn/started" && msg.method!=="turn/completed"))return;
    const {threadId,turn:rpc}=msg.params||{};
    if(typeof threadId!=="string" || !/^[A-Za-z0-9_-]{1,160}$/.test(threadId) ||
       typeof rpc?.id!=="string" || !rpc.id || rpc.id.length>256)return;
    const path="/thread/"+threadId;
    if(turn.path!=="/" && turn.path!==path)return;
    const observed=turn.replies.get(path);
    if(msg.method==="turn/started"){
      if(!observed && turn.replies.size<16)turn.replies.set(path,{id:rpc.id});
    }else if(observed?.id===rpc.id && observed.ended==null){
      observed.ended=now();
      observed.success=rpc.status==="completed";
    }
  });
  // The desktop creates a local UUID before app-server assigns a thread.
  // Keep Android on the original route until the real thread is available.
  const creatingSpokenThread=()=>spokenTurn?.sent && spokenTurn.path==="/" &&
    /^\/thread\/client-new-thread(?:%3A|:)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(location.pathname);
  const stopPattern=/^(停止|Stop|中止|Detener|Arrêter|Stopp)/i;
  const spokenIds=new Set();
  const generatingReply=()=>!!current && [...current.querySelectorAll('button[aria-label],[data-testid="stop-button"]')].some(b=>
    b!==voiceBtn && b!==chatBtn && visible(b) && (b.dataset.testid==="stop-button" ||
    (stopPattern.test(b.ariaLabel||"") && !(official?.path===location.pathname &&
      /^(Stop voice chat|停止语音(?:聊天|对话)?)$/i.test(b.ariaLabel)))));
  function cancelSpoken(){
    clearTimeout(voiceTimer);spokenTurn=null;
  }
  function finishSpoken(turn,text=""){
    if(turn!==spokenTurn)return;
    cancelSpoken();
    post({type:"chat-voice-result",id:turn.id,path:location.pathname,text});
    schedule();
  }
  function monitorSpoken(turn) {
    if(turn!==spokenTurn)return;
    // The first reply may open a thread without a layout change. Android must
    // observe chat-path on this port before it accepts the binding or result.
    if(currentPath!==location.pathname)sync();
    const {pathname:path}=location;
    if(creatingSpokenThread() && now()-turn.at<12000 && !document.hidden && !active && !voiceActive){
      voiceTimer=setTimeout(()=>monitorSpoken(turn),200);
      return;
    }
    if(document.hidden || now()-turn.at>180000 || active || voiceActive ||
       (path!==turn.path && !(turn.path==="/" && path===draftPath() && path!=="/")))
      return finishSpoken(turn);
    const reply=turn.replies.get(path);
    if(reply?.ended!=null && (!reply.success || now()-reply.ended>10000))return finishSpoken(turn);
    const user=[...document.querySelectorAll(userText)].at(-1);
    const row=voiceRow(user), key=voiceKey(row);
    // An optimistic row may disappear, receive a server key, or remount when
    // history is virtualized. Node identity is not a durable turn identifier.
    // Ignore the previous row even if the user speaks the same prompt again.
    const previous=user===turn.previous || (key && key===turn.previousKey);
    if(visible(user) && !previous && user.textContent.trim()===turn.text) {
      turn.seen=true;
      if(turn.path!==path){turn.path=path;post({type:"chat-voice-bound",id:turn.id,path})}
      const answer=[...(row?.querySelectorAll(answerText)||[])].filter(el=>{
        const item=el.closest("[data-completed-response-item]")?.dataset;
        if(!item || path!=="/thread/"+item.responseUpdateThread)return false;
        if(reply && item.responseUpdateTurn && reply.id!==item.responseUpdateTurn)return false;
        const complete=reply ? reply.success && item.responseUpdateTurn===reply.id :
          item.finalResponse==="true" || item.finalResponse==="";
        return complete && item.finalResponse!=="false" &&
          (user.compareDocumentPosition(el)&Node.DOCUMENT_POSITION_FOLLOWING) && visible(el);
      }).at(-1);
      const value=answer?.textContent?.trim()||"";
      if(value!==turn.value){turn.value=value;turn.changed=now()}
      if(value && !generatingReply() && now()-turn.changed>(reply?.success?250:1200)) {
        const copy=answer.cloneNode(true);
        copy.querySelectorAll("button,pre,script,style,[aria-hidden=true]").forEach(el=>el.remove());
        return finishSpoken(turn,(copy.textContent.trim()||localLabel("请查看对话中的代码")).slice(0,3500));
      }
    }else if((turn.seen && !previous && visible(user)) ||
             (!turn.seen && !reply && now()-turn.at>12000))return finishSpoken(turn);
    voiceTimer=setTimeout(()=>monitorSpoken(turn),350);
  }
  function sendSpoken(msg) {
    // Ignore redelivery both during a turn and after its result. Sending a
    // second, empty result would make Android cancel a still-running turn.
    if(typeof msg.id!=="string" || !msg.id.trim() || msg.id.length>128 ||
       spokenTurn?.id===msg.id || spokenIds.has(msg.id))return;
    spokenIds.add(msg.id);
    if(spokenIds.size>256)spokenIds.delete(spokenIds.values().next().value);
    const reject=()=>post({type:"chat-voice-result",id:msg.id,path:location.pathname,text:""});
    if(currentPath!==location.pathname)sync();
    const el=editor(), path=location.pathname;
    if(!chatVoice || active || voiceActive || spokenTurn || typeof msg.text!=="string" || !msg.text.trim() ||
       msg.path!==path || path!==draftPath() ||
       !visible(el) || document.hidden || composingEditor || busy || hasAttachments(el) ||
       plainText(el) || overlay(blockers) || restore || quotes.some(q=>q.path===path))return reject();
    const canSend=()=>[...current.querySelectorAll("[data-composer-trailing-controls] button")].find(b=>
      b!==send && b!==chatBtn && b!==voiceBtn && !b.disabled && b.getAttribute("aria-disabled")!=="true" && visible(b) &&
      !stopPattern.test(b.ariaLabel||"") && /^(发送|提交|Send|Envoyer|Enviar|送信|전송|Senden|Invia|Отправить)/i.test(b.ariaLabel||""));
    if(generatingReply())return reject();
    // The desktop insertion command requires focus, but a voice turn must not
    // summon the keyboard, even when the send button mounts on a later frame.
    const mode=el.getAttribute("inputmode");
    let appended=false;
    try {
      el.setAttribute("inputmode","none");
      appended=window.codexAppendDraft?.(msg.text,el);
    } catch {
      // Preserve any partial draft and let Android finish this turn once.
    } finally {
      if(document.activeElement===el && !composingEditor)el.blur();
      if(mode===null)el.removeAttribute("inputmode");
      else el.setAttribute("inputmode",mode);
    }
    if(!appended)return reject();
    const previous=[...document.querySelectorAll(userText)].at(-1);
    const turn=spokenTurn={id:msg.id,path,text:msg.text.trim(),at:now(),replies:new Map(),
      previous,previousKey:voiceKey(voiceRow(previous))};
    function sendOnce(){
      if(spokenTurn!==turn)return;
      if(!chatVoice || active || voiceActive || busy || document.hidden || path!==location.pathname ||
         el!==editor() || !visible(el) || generatingReply() ||
         overlay(blockers) || composingEditor || hasAttachments(el) || plainText(el).trim()!==turn.text)
        return finishSpoken(turn);
      const button=canSend();
      if(!button){
        if(now()-turn.at>1200)return finishSpoken(turn);
        voiceTimer=setTimeout(sendOnce,80);
        return;
      }
      turn.sent=true;
      button.click();
      if(document.activeElement===el && !composingEditor)el.blur();
      voiceTimer=setTimeout(()=>monitorSpoken(turn),250);
    }
    requestAnimationFrame(sendOnce);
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
    if(!next){followEditor(null);current=null;toggle.remove();send.remove();voiceBtn.remove();chatBtn.remove();return}
    current=next;
    mountContextActions();
    const lead=next.querySelector("[data-composer-leading-controls]")?.firstElementChild;
    if(active && lead && toggle.parentElement!==lead)lead.append(toggle);
    else if(!active)toggle.remove();
    const trail=next.querySelector("[data-composer-trailing-controls]");
    const regular=trail && [...trail.querySelectorAll("button")].find(el=>el!==send && el!==voiceBtn && el!==chatBtn &&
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
    // One stable order. Observing our own changes must converge in a single pass.
    if(active && regular && previous!==regular)regular.setAttribute("data-codex-phone-primary","");
    if(!active || !trail)send.remove();
    if(trail){
      const parent=regular?.parentElement || trail;
      if(active && (send.parentElement!==parent || (regular && send.previousElementSibling!==chatBtn))) {
        if(regular)regular.after(send);else parent.append(send);
      }
      const anchor=active ? send : regular;
      if(chatBtn.parentElement!==parent || (anchor && chatBtn.nextElementSibling!==anchor)){
        if(anchor)anchor.before(chatBtn);else parent.append(chatBtn);
      }
      if(voiceBtn.nextElementSibling!==chatBtn || voiceBtn.parentElement!==parent)chatBtn.before(voiceBtn);
    }else{voiceBtn.remove();chatBtn.remove()}
    insertPending();
  }
  function sync(mount=true) {
    if(!port||!document.body)return;
    if(currentPath!==location.pathname) {
      mount=true;
      currentPath=location.pathname;
      restore=null;lastDraft=null;
      if(!creatingSpokenThread())post({type:"chat-path",path:location.pathname});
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
    endOfficial();cancelSpoken();chatVoice=false;showVoiceOrb();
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
      if(msg.type==="official-voice-open"){startOfficial(msg);return}
      if(msg.type==="official-voice-close"){if(official?.id===msg.id)endOfficial();return}
      if(msg.type==="desktop-action" && desktop){desktopAction(msg.name);return}
      if(msg.type==="desktop-notice-result"){
        window.dispatchEvent(new CustomEvent("codex-notice-result",{detail:{id:msg.id,shown:msg.shown}}));
        return;
      }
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
        const entering=msg.chatVoice===true && !chatVoice;
        chatVoice=msg.chatVoice===true;
        if(entering && !composingEditor && document.activeElement===editor())document.activeElement?.blur();
        if(!chatVoice)cancelSpoken();
        showVoiceOrb(msg.chatPhase);
        active=!!msg.task;target=msg.target||"";taskRunning=!!msg.running;action=msg.action||"运行";reflect();
      }else if(msg.type==="resolved"&&pending?.id===msg.id){
        const task=pending;
        busy=false;pending=null;
        if(msg.accepted)clearIfUnchanged(task);
        else toast("指令未确认，请先核对屏幕。草稿已保留");
        reflect();
      }else if(msg.type==="chat-level"){
        if(chatVoice && orb?.renderer)orb.renderer.setAudioLevels(msg.levels);
        return;
      }else if(msg.type==="chat-voice-send"){
        sendSpoken(msg);return;
      }else if(msg.type==="quote"){
        const path=msg.path || draftPath(), id=msg.id || "";
        if(id && received.get(id)===path){post({type:"quote-ack",id,path});return}
        if(id && quotes.some(q=>q.id===id))return;
        if(quotes.length>=64 || !msg.text)return;
        active=msg.task===true;reflect();quotes.push({path,text:msg.text,id});
      }
      schedule();
    };
    browserSurfaces.clear();
    window.solnextBrowser?.connect(forwardBrowser);
    root.setAttribute("data-phone-client","");
    reflect();sync();syncSettings();post({type:"ready",path:location.pathname,wide:desktop});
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
  // Protect large-text / rich-HTML paste in Android WebView ProseMirror composer:
  // upstream transformPastedHTML drops HTML > 100 KB into a single space (" "),
  // and giant rich-HTML DOM trees can stall Android WebView. When pasting large
  // text or bloated HTML without files, insert the full plain text cleanly in chunks.
  let bypassingLargePaste=false;
  const selectableInputTypes=new Set(["text","search","url","tel","password"]);
  function dispatchPlainPasteFallback(editor,value){
    if(!value)return true;
    bypassingLargePaste=true;
    try{
      const dt=new DataTransfer();
      dt.setData("text/plain",value);
      const ev=new ClipboardEvent("paste",{bubbles:true,cancelable:true,clipboardData:dt});
      editor.dispatchEvent(ev);
      return true;
    }catch{
      return false;
    }finally{
      bypassingLargePaste=false;
    }
  }
  function insertRemainderViaSelectionRange(editor,value){
    if(!value)return true;
    try{
      const sel=window.getSelection?.();
      if(sel && sel.rangeCount>0){
        const range=sel.getRangeAt(0);
        if(editor.contains(range.commonAncestorContainer)){
          range.deleteContents();
          const node=document.createTextNode(value);
          range.insertNode(node);
          range.setStartAfter(node);
          range.collapse(true);
          sel.removeAllRanges();
          sel.addRange(range);
          editor.dispatchEvent(new InputEvent("input",{bubbles:true,inputType:"insertFromPaste",data:value}));
          return true;
        }
      }
      editor.append(document.createTextNode(value));
      editor.dispatchEvent(new InputEvent("input",{bubbles:true,inputType:"insertFromPaste",data:value}));
      return true;
    }catch{
      return false;
    }
  }
  document.addEventListener("paste",event=>{
    if(bypassingLargePaste)return;
    const target=event.target;
    const editor=target?.closest?.(editorSelector+",textarea,input");
    if(!editor)return;
    if(editor instanceof HTMLInputElement){
      const t=(editor.type||"text").toLowerCase();
      if(!selectableInputTypes.has(t) || typeof editor.setRangeText!=="function")return;
    }
    const cd=event.clipboardData;
    if(!cd || (cd.files && cd.files.length>0))return;
    const plain=cd.getData("text/plain")||"";
    const html=cd.getData("text/html")||"";
    if(html.length<=50000 && plain.length<=4000)return;
    let text=plain;
    if(!text && html){
      try{
        const doc=new DOMParser().parseFromString(html,"text/html");
        text=(doc.body?.innerText||doc.body?.textContent||"").trim();
      }catch{}
    }
    if(!text)return;
    event.preventDefault();
    event.stopImmediatePropagation();
    if(editor instanceof HTMLTextAreaElement || editor instanceof HTMLInputElement){
      const start=editor.selectionStart??editor.value.length;
      const end=editor.selectionEnd??editor.value.length;
      let insertText=text;
      if(typeof editor.maxLength==="number" && editor.maxLength>=0){
        const kept=editor.value.length-(end-start);
        const room=Math.max(0,editor.maxLength-kept);
        insertText=insertText.slice(0,room);
      }
      editor.setRangeText(insertText,start,end,"end");
      editor.dispatchEvent(new Event("input",{bubbles:true}));
      return;
    }
    const chunkSize=24000;
    let committed=0;
    for(let i=0;i<text.length;i+=chunkSize){
      const slice=text.slice(i,i+chunkSize);
      if(document.execCommand?.("insertText",false,slice)){
        committed+=slice.length;
      }else{
        break;
      }
    }
    if(committed<text.length){
      const remainder=text.slice(committed);
      const beforeLen=(editor.textContent||"").length;
      const ok=dispatchPlainPasteFallback(editor,remainder);
      const afterLen=(editor.textContent||"").length;
      const insertedNow=Math.max(0,afterLen-beforeLen);
      const stillMissing=ok ? remainder.slice(insertedNow) : remainder;
      if(stillMissing.length>0){
        const beforeRangeLen=(editor.textContent||"").length;
        const rangeOk=insertRemainderViaSelectionRange(editor,stillMissing);
        const afterRangeLen=(editor.textContent||"").length;
        if(!rangeOk || afterRangeLen-beforeRangeLen<stillMissing.length){
          const lost=stillMissing.slice(Math.max(0,afterRangeLen-beforeRangeLen));
          window.__solLastUncommittedPaste=lost;
          console.error("[codex-phone] large paste incomplete; preserved uncommitted suffix length:",lost.length);
        }
      }
    }
  },true);
  window.codexPhoneBack=()=>{
    if(closeContextActions())return true;
    if(active && !overlay()){choose(false);return true}
    return false;
  };
  const attachmentNodes="[data-composer-attachments],[data-composer-attachment-pill],[data-inline-selection-pill]";
  const controls=[composerSelector,editorSelector,"[data-composer-leading-controls]","[data-composer-trailing-controls]",contextSection,titlebar,"#app-shell-sidebar","[data-app-action-sidebar-scroll]","[data-sidebar-destination]","[data-phone-shortcuts]","[data-solnext-home-guide]",'[data-testid="home-icon"]',"[data-phone-model-offer]",homeFeedComposer,"[data-phone-home-community]","[data-phone-wireless-note]",profileMenu,menuKey].join(",");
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
    const needsLayers=active||preview||restore||quotes.length;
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
    if(!port || chatVoice)return;
    const t=now();
    if(t-lastComposerFocusAt<120)return;
    lastComposerFocusAt=t;
    post({type:"composer-focus"});
  }
  function notifyComposerTyping(){
    if(!port || chatVoice)return;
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
