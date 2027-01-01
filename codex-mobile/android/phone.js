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
    desktopVoice:'<rect x="9" y="2" width="6" height="13" rx="3"/><path d="M5 11a7 7 0 0 0 14 0M12 18v4m-4 0h8"/>',
    dragFile:'<path d="M14 2H5a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h11a2 2 0 0 0 2-2v-4M10 14 21 3m-7 0h7v7"/>',
    mobileTerminal:'<rect x="3" y="4" width="18" height="16" rx="3"/><path d="m7 9 3 3-3 3m6 0h4"/>',
    globe:'<circle cx="12" cy="12" r="9"/><ellipse cx="12" cy="12" rx="4" ry="9"/><path d="M3 12h18M5 6.5q7 3 14 0M5 17.5q7-3 14 0"/>',
    tips:'<path d="M9 18h6M10 21h4M9 15c0-3-4-3-4-7a7 7 0 0 1 14 0c0 4-4 4-4 7Z"/><path d="m10 8 2 2 2-2m-2 2v5"/>',
    system:'<rect x="5" y="5" width="14" height="14" rx="3"/><rect x="9" y="9" width="6" height="6" rx="1"/><path d="M9 2v3m6-3v3M9 19v3m6-3v3M2 9h3m-3 6h3m14-6h3m-3 6h3"/>',
    speak:'<path d="M3 10v4m4.5-8v12M12 3v18m4.5-14v10M21 9v6" stroke-width="2.5"/>',
    packs:'<path d="M12 2.5 3.5 7v10L12 21.5l8.5-4.5V7L12 2.5Z"/><path d="M3.5 7 12 11.5 20.5 7M12 11.5v10"/>',
    history:'<path d="M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v5l3 2"/>',
    diagnostics:'<rect x="4" y="3" width="16" height="18" rx="3"/><path d="M7 12h2l2-4 2 8 2-4h2"/>',
    permissions:'<path d="M12 2 4 5v6c0 5 3 8 8 11 5-3 8-6 8-11V5Zm-4 9 3 3 5-5"/>',
    mydot:'<circle cx="12" cy="12" r="4" fill="currentColor" stroke="none"/><path d="M4.5 16a8.5 8.5 0 1 1 4.3 4M5 15.5 3 21l5.8-1.6"/>',
    computer:'<rect x="2" y="4" width="20" height="13" rx="2"/><path d="M12 17v4m-5 0h10"/>',
    community:'<circle cx="9" cy="8" r="3.5"/><path d="M2.5 20v-1a6.5 5 0 0 1 13 0v1M16 5a3.5 3.5 0 0 1 0 6.7M18 14a5 5 0 0 1 3.5 5v1"/>',
    star:'<polygon points="12 2.5 14.9 8.4 21.4 9.3 16.7 13.9 17.8 20.4 12 17.3 6.2 20.4 7.3 13.9 2.6 9.3 9.1 8.4 12 2.5"/>',
    reconnect:'<path d="M20 9a8.5 8.5 0 1 0 0 7M20 4v5h-5"/>',
    offer:'<circle cx="12" cy="12" r="7.7" fill="currentColor" stroke="none" opacity=".16"/><ellipse cx="12" cy="12" rx="11.3" ry="4.75" transform="rotate(-36 12 12)" stroke-width="1.4"/><path d="M12 5.7Q12.9 11.1 18.3 12 12.9 12.9 12 18.3 11.1 12.9 5.7 12 11.1 11.1 12 5.7Z" fill="currentColor" stroke-width=".7"/><circle cx="18.7" cy="4.6" r="1.6" stroke="none" fill="currentColor"/>',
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
  let reconnectRequired=false, statePort=null, modelSwitch=null;
  let port=null, active=false, preview=false, busy=false, taskRunning=false, voiceActive=false, target="", action="运行";
  let pending=null, current=null, lastLayout=null, queued=false, alertTimer=0;
  const quotes=[], received=new Map();
  let incomingImages=null;
  let chatVoice=false, chatVoiceId="", spokenTurn=null, voiceTimer=0;
  let currentPath=location.pathname;
  let controlsDirty=true, recoveryDirty=false, layoutLayers=null, mountedWidth=0;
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
    ["桌面布局","Desktop layout"],["手机布局","Phone layout"],["命令面板","Command palette"],["手机终端","Mobile terminal"],
    ["全球社区","Global community"],["玩机助手","Tips"],["Root 助手","Root assistant"],
    ["请查看对话中的代码","See the code in chat"],["Codex 实时语音","Talk with Codex"],["结束语音对话","End voice chat"],
    ["Skydive 实时看屏","Skydive live screen"],["停止 Skydive","Stop Skydive"],
    ["返回对话","Back to chat"],["启动中虚拟屏任务","Starting virtual screen"],["连接虚拟屏任务","Connect virtual screen"],
    ["输入虚拟屏任务","Type on virtual screen"],["补充虚拟屏任务","Add instructions"],["暂不能补充虚拟屏任务","Cannot add instructions right now"],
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
    ["已保留当前会话中的草稿","Kept the current chat draft."],
    ["填写接续草稿","Draft a follow-up"],["诊断日志","Diagnostics"],
    ["继续核对上一次的执行结果，只做未完成的部分。","Check the previous results and continue only the unfinished work."],
    ["请先确认输入法候选词","Finish IME input first."],
    ["请先处理附件或等待任务提交完成","Finish attachments or wait for the task to start."],
    ["请先停止当前回复或等待完成","Stop the current reply or wait for it to finish."],
    ["请等输入框加载完成再重新连接","Wait for the input box to load before reconnecting."],
    ["草稿过长，请先保存","Draft is too long. Save it first."],
    ["连接已断开，已保留草稿","Disconnected. Your draft has been kept."],
    ["虚拟屏接收文字指令，附件请在对话中发送","Virtual screen accepts text only. Send attachments in chat."],
    ["指令过长，请分段发送","Instruction is too long. Send it in shorter parts."],
    ["连接已恢复，请先核对当前任务进度","Reconnected. Please check your current task progress."],
    ["指令未确认，请先核对屏幕。草稿已保留","Instruction not confirmed. Check the screen; your draft is kept."],
    ["内置推荐","Featured model"],["查看价格","View pricing"],
    ["单价低约 97%","~97% lower rates"],["对比官方标准 API 短文本价（未缓存）","vs. standard API rates for uncached short text"],
    ["不再显示模型服务推荐","Hide model recommendations"],
    ["注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。","Note: After pairing Wireless debugging, it stays connected even if you turn off Wi-Fi."],
  ]);
  const i18n=()=>window.__codexMobileI18n;
  const activeLocaleTag=()=>i18n()?.locale?.(root.lang) || (root.lang || "zh-CN");
  const localLabel=(label,langOverride)=>{
    const tr=i18n()?.t;
    if(typeof tr==="function")return tr(label,langOverride ?? root.lang);
    const raw=langOverride ?? (root.lang||"zh");
    if(/^zh[-_](?:Hant|TW|HK|MO)(?:[-_]|$)/i.test(raw) && label==="注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。")
      return "注意：無線偵錯配對後關閉 Wi-Fi 也可使用，無線偵錯一直保持連線狀態。";
    return /^zh(?:[-_]|$)/i.test(raw)?label:(mobileStrings.get(label)||label);
  };
  const settingsActions=new Map([
    ["general-settings",[["models","模型设置"],["permissions","权限与设备","含悬浮窗"]]],
    ["appearance",[["replyAnimation","逐字显示回复"]]],
    ["voice",[["models","语音模型"],["calls","AI 接打电话"]]],
    ["computer-use",[["permissions","手机权限"],["browser","内置浏览器"]]],
    ["browser-use",[["browser","内置浏览器"]]],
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
  // Browser Use is a separately provisioned desktop agent. Manual Android
  // tabs use their own renderer destination even if that agent is unavailable.
  function openSettingsBrowser(host,search){
    const client=port;
    const back=host.querySelector('[data-sidebar-primary-navigation] button[role="link"]:not([data-settings-panel-slug])');
    if(!back || !window.solnextBrowser?.open){
      toast(localLabel("请先返回对话，再打开浏览器"));
      return;
    }
    back.click();
    const deadline=performance.now()+1800;
    function openWhenReady(){
      if(client!==port || document.hidden)return;
      const active=document.getElementById("settings-search");
      if(active && active!==search)return;
      if(active || document.querySelector("dialog[open],#codex-phone-sheet")){
        if(performance.now()<deadline)requestAnimationFrame(openWhenReady);
        else toast(localLabel("请先返回对话，再打开浏览器"));
        return;
      }
      if(!window.solnextBrowser?.open())toast(localLabel("浏览器尚未就绪，请稍后重试"));
    }
    requestAnimationFrame(openWhenReady);
  }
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
    const useFullwidthParens=/^(?:zh|ja)(?:[-_]|$)/i.test(activeLocaleTag());
    for(const [page,textLabel,help] of actions){
      const label=localLabel(textLabel),hint=help && localLabel(help);
      const icon=page==="replyAnimation"?"models":page;
      const ariaLabel=hint?(useFullwidthParens?label+"（"+hint+"）":label+" ("+hint+")"):label;
      const entry=button(icon,ariaLabel,()=>{
        if(!row.isConnected || row!==settingsRow ||
           host.querySelector(selectedPanel)?.dataset.settingsPanelSlug!==slug)return;
        if(page==="browser"){openSettingsBrowser(host,searchEl);return}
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
    if(!!before!==!!browserSurfaces.size)schedule();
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
    if(!port){toast(localLabel("正在连接手机服务"));return}
    active=value;
    reflect();
    post({type:"mode",task:active});
    sync();
  }
  const toggle=button("phone",localLabel("虚拟屏任务"),()=>choose(!active));
  toggle.id="codex-phone-toggle";
  const toggleText=document.createElement("span");
  toggleText.textContent=localLabel("虚拟屏");
  toggle.append(toggleText,document.createElement("i"));
  const send=button("arrow",localLabel("运行虚拟屏任务"),()=>submit());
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
    if(!port){toast(localLabel("正在连接手机服务"));return}
    post({type:"voice-toggle"});
  });
  const chatBtn=button("speak",localLabel("Codex 实时语音"),()=>{
    if(!port)return toast(localLabel("正在连接手机服务"));
    if(currentPath!==location.pathname)sync();
    if(chatVoice)return post({type:"chat-voice-end",id:chatVoiceId});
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
  function refreshContextActionLabel(){
    const label=localLabel(active?"返回对话":"虚拟屏任务");
    if(taskItem.getAttribute("aria-label")!==label)taskItem.setAttribute("aria-label",label);
    if(taskItem.firstChild?.lastChild && taskItem.firstChild.lastChild.textContent!==label)
      taskItem.firstChild.lastChild.textContent=label;
  }
  function mountContextActions(){
    const list=document.querySelector(contextSection);
    if(!list || !current)return;
    refreshContextActionLabel();
    if(list.contains(taskItem))return;
    const source=list.querySelector('button[data-list-navigation-item]');
    if(!source)return;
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
    toggle.setAttribute("aria-label",localLabel("虚拟屏任务"));
    toggle.title=localLabel("虚拟屏任务");
    if(toggleText.textContent!==localLabel("虚拟屏"))toggleText.textContent=localLabel("虚拟屏");
    toggle.toggleAttribute("data-running",taskRunning);
    root.toggleAttribute("data-phone-running",taskRunning);
    toggle.disabled=busy;
    send.disabled=busy||action==="启动中"||action==="暂不能补充";
    send.setAttribute("aria-label",localLabel(action+"虚拟屏任务"));
    send.title=localLabel(action+"虚拟屏任务");
    send.toggleAttribute("data-pending",busy||action==="启动中");
    refreshContextActionLabel();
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
    ["find",{type:"find-in-thread",trigger:"palette"}],
    // These are host events in the desktop preload. Their command IDs are
    // Electron menu items with no renderer run-command handler.
    ["copyPath",{type:"copy-working-directory"}],
    ["copyLink",{type:"copy-deeplink"}],
    ["new",{type:"run-command",id:"newTask"}],
    ["projectless",{type:"run-command",id:"newProjectlessTask"}],
    ["split",{type:"run-command",id:"stepWorkspaceLayout"}],
    ["panel",{type:"run-command",id:"toggleSidePanel"}],
    ["sideChat",{type:"run-command",id:"openSideChat"}],
    ["mainChat",{type:"run-command",id:"focusMainChat"}],
    ["switchChat",{type:"run-command",id:"toggleChatFocus"}],
    ["tabs",{type:"run-command",id:"showWorkspaceTabView"}],
    ["prevTab",{type:"run-command",id:"previousTab"}],
    ["nextTab",{type:"run-command",id:"nextTab"}],
    ["prevThread",{type:"run-command",id:"previousThread"}],
    ["nextThread",{type:"run-command",id:"nextThread"}],
    ["reopen",{type:"run-command",id:"reopenClosedTab"}],
    ["copyChat",{type:"run-command",id:"copyConversationMarkdown"}],
    ["copyCode",{type:"run-command",id:"copyLastCodeBlock"}],
    ["rename",{type:"run-command",id:"renameThread"}],
    ["pin",{type:"run-command",id:"toggleThreadPin"}],
    ["model",{type:"run-command",id:"composer.openModelPicker"}],
    ["project",{type:"run-command",id:"composer.openProjectPicker"}],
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
  const desktopLayoutKey="codex.mobile.desktopLayout";
  let desktop=false, originalViewport=null, layoutInitialized=false;
  // Do not infer the physical width from innerWidth after installing the
  // desktop viewport. It reflects the emulated width, including on rotation.
  const desktopViewport="width=1180, minimum-scale=0.15, maximum-scale=5, user-scalable=yes, viewport-fit=cover, interactive-widget=resizes-content";
  const phoneViewport="width=device-width, minimum-scale=1, maximum-scale=5, user-scalable=yes, viewport-fit=cover, interactive-widget=resizes-content";
  function syncDesktopViewport(){
    // screen.width stays at the full panel width when Android enters split
    // screen. outerWidth is the actual WebView width in DIP, invariant to pinch.
    const screenWidth=window.screen?.width || innerWidth;
    const width=window.outerWidth>=176 ? Math.min(window.outerWidth,screenWidth) : screenWidth;
    // A phone keyboard can change the visible height without rotating the
    // device. Use only the physical width and screen orientation to decide
    // when to fold desktop panes into drawers. A narrow split is also a phone.
    const panelHeight=window.screen?.height || width;
    const compact=width<600 || (width<=768 && screenWidth<=panelHeight);
    const fitLandscape=!compact && width<1180 && Math.min(width,panelHeight)<600;
    const mobile=window.navigator?.userAgentData?.mobile!==false;
    root.toggleAttribute("data-phone-compact",desktop && compact && mobile);
    if(desktop && mobile && (compact || fitLandscape)){
      if(originalViewport){
        if(originalViewport.width!==width || originalViewport.compact!==compact){
          releaseEditorScale?.();
          originalViewport.width=width;
          originalViewport.compact=compact;
          const v=window.visualViewport;
          const available=v?.width*v?.scale;
          const visible=available>width*.7 && available<=width+1?Math.min(available,width):width;
          originalViewport.meta.content=compact ? phoneViewport+", initial-scale=1" :
            desktopViewport+", initial-scale="+(visible/1180).toFixed(5);
        }
        return;
      }
      let meta=document.querySelector('meta[name="viewport"]');
      const created=!meta;
      if(created){
        meta=document.createElement("meta");
        meta.name="viewport";document.head.append(meta);
      }
      originalViewport={meta,created,content:meta.content,width,compact};
      meta.content=compact ? phoneViewport+", initial-scale=1" : desktopViewport;
    }else if(originalViewport){
      const {meta,created,content}=originalViewport;
      originalViewport=null;
      if(created)meta.remove();
      else meta.content=content;
    }
  }
  // WebView can zoom the split composer and dialog inputs to 500% when a
  // share or draft restore focuses them. Freeze only during the IME animation.
  // Never pin zoom for a gesture, another window size or a different layout.
  let releaseEditorScale=null, pinching=false, lastPinch=-Infinity;
  function protectEditorScale(field, fit=false){
    const v=window.visualViewport;
    if(!desktop || !originalViewport || !v?.scale)return;
    if(!fit && !field?.closest?.('[role="dialog"]') && !field?.closest?.(composerSelector))return;
    releaseEditorScale?.();
    const entry=originalViewport;
    const meta=entry.meta, previous=meta.content;
    if(entry.compact && !fit && v.scale<4.9)return;
    const scale=entry.compact ? 1 : fit || v.scale>=4.9 ? v.width*v.scale/1180 : v.scale;
    if(!Number.isFinite(scale) || scale<.15 || scale>5)return;
    const factor=scale.toFixed(5);
    const pinned=(entry.compact?phoneViewport:desktopViewport).replace("maximum-scale=5","maximum-scale="+factor)+", initial-scale="+factor;
    meta.content=pinned;
    const release=()=>{
      clearTimeout(timer);
      if(originalViewport===entry && meta.content===pinned)meta.content=previous;
      if(releaseEditorScale===release)releaseEditorScale=null;
    };
    const timer=setTimeout(release,1300);
    releaseEditorScale=release;
  }
  document.addEventListener("touchstart",event=>{
    if(event.touches?.length>1){
      pinching=true;
      releaseEditorScale?.();
    }
  },{capture:true,passive:true});
  const pinchFinished=event=>{
    if(pinching && !event.touches?.length){
      pinching=false;
      lastPinch=now();
    }
  };
  for(const type of ["touchend","touchcancel"])
    document.addEventListener(type,pinchFinished,{capture:true,passive:true});
  // Electron resolves a desktop file synchronously during dragstart. Accept
  // its path only in that event's capture/bubble interval, once per gesture.
  // The native side separately confines it to the signed-in workspace.
  let dragGesture=null;
  window.addEventListener("dragstart",event=>{
    dragGesture=null;
    if(!port || !desktop || document.hidden || !event.isTrusted || event.defaultPrevented)return;
    dragGesture=event;
    // Native input may drain microtasks between capture and React. eventPhase
    // returns to NONE after dispatch even if propagation was stopped.
    setTimeout(()=>{if(dragGesture===event)dragGesture=null},0);
  },true);
  window.addEventListener("solnext-local-file-drag",event=>{
    if(!dragGesture?.eventPhase || !port || !desktop || document.hidden || !event.cancelable)return;
    const path=event.detail;
    if(typeof path!=="string" || !path || path.length>4096 || /[\x00-\x1f\x7f\\]/.test(path)
        || path.split("/").some(p=>p==="."||p===".."))return;
    dragGesture=null;
    event.preventDefault();
    post({type:"desktop-drag-file",path});
  });
  window.addEventListener("dragend",()=>{dragGesture=null},true);
  function setDesktopLayout(enable){
    dragGesture=null;
    releaseEditorScale?.();
    desktop=enable;
    root.toggleAttribute("data-phone-wide",desktop);
    syncDesktopViewport();
    shortcuts?.remove();shortcuts=null;
  }
  function desktopAction(name) {
    if(name==="desktop"||name==="phone"){
      const enable=name==="desktop";
      if(desktop===enable)return;
      setDesktopLayout(enable);
      try{
        if(enable)window.localStorage?.setItem(desktopLayoutKey,"1");
        else window.localStorage?.removeItem(desktopLayoutKey);
      }catch{} // Privacy-restricted WebViews can still switch in this document.
      post({type:"desktop-layout",wide:desktop});
      schedule();
      return;
    }
    if(name==="fit"){
      protectEditorScale(null,true);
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
    maybeApplyPendingSystemLocale();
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
        // Only the active desktop call receives mic defaults. Keep explicit
        // device selection and native renderer constraints, including exact values.
        const audio={echoCancellation:{ideal:true},noiseSuppression:{ideal:true},
          ...(constraints.audio===true?{}:constraints.audio)};
        const stream=await get({...constraints,audio});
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
    ["desktop","桌面布局"],["mobileTerminal","手机终端"],
    ["desktopVoice","桌面语音 · 手机麦克风","Desktop voice · phone mic"],
    ["dragFile","拖出文件到其他应用","Drag a file to another app"],
    ["globe","全球社区"],["system","Root 助手"],
    ["floating","悬浮窗与共享"],["browser","内置浏览器"],["calls","AI 接打电话"],
    ["mydot","我的 Dot"],["computer","连接电脑"],
    ["models","模型设置"],["permissions","权限与连接"],["diagnostics","诊断日志"],["community","用户群与支持"],["reconnect","重新连接"]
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
  let lastReportedPrefKey="", prefReqSeq=0, prefRetryTimer=0;
  let pendingSystemLocale=null;
  const PENDING_DRAFTS_KEY="solnext.pendingDrafts";
  const LEGACY_PENDING_DRAFT_KEY="solnext.pendingDraft";
  const DRAFT_REV_KEY="solnext.draftRev";
  const LOCALE_RELOAD_GUARD_KEY="solnext.localeReloadGuard";
  const initialStaticLang=(root.lang||"").trim();
  let rendererLocaleReady=root.dataset?.codexLocaleReady==="true" || root.dataset?.codexLocaleReady==="1" ||
    (!!initialStaticLang && !/^en(?:[-_]|$)/i.test(initialStaticLang));
  let localeReadyTimer=0;
  let draftRevCounter=0;
  let draftReadyPath=null, draftReplyPath=null;
  function readDraftRev(){
    try {
      if(typeof sessionStorage!=="undefined"){
        const stored=Number(sessionStorage.getItem(DRAFT_REV_KEY)||0);
        if(Number.isSafeInteger(stored) && stored>draftRevCounter)draftRevCounter=stored;
      }
    }catch{}
    return draftRevCounter;
  }
  function bumpDraftRev(minRev=0){
    const next=Math.max(readDraftRev(), minRev)+1;
    draftRevCounter=next;
    try {if(typeof sessionStorage!=="undefined")sessionStorage.setItem(DRAFT_REV_KEY,String(next))}catch{}
    return next;
  }
  function observeDraftRev(rev){
    if(typeof rev!=="number" || !Number.isSafeInteger(rev) || rev<=0)return;
    if(rev>readDraftRev()){
      draftRevCounter=rev;
      try {if(typeof sessionStorage!=="undefined")sessionStorage.setItem(DRAFT_REV_KEY,String(rev))}catch{}
    }
  }
  function readPendingDraftMap(){
    try {
      if(typeof sessionStorage==="undefined")return {};
      const raw=sessionStorage.getItem(PENDING_DRAFTS_KEY);
      if(!raw)return {};
      const parsed=JSON.parse(raw);
      return parsed && typeof parsed==="object" && !Array.isArray(parsed) ? parsed : {};
    }catch{return {}}
  }
  function writePendingDraftMap(map){
    try {
      if(typeof sessionStorage==="undefined")return false;
      const keys=Object.keys(map);
      if(!keys.length){
        sessionStorage.removeItem(PENDING_DRAFTS_KEY);
        return true;
      }
      if(keys.length>8){
        const sorted=keys.sort((a,b)=>(map[a]?.rev||0)-(map[b]?.rev||0));
        for(const staleKey of sorted.slice(0,keys.length-8))delete map[staleKey];
      }
      sessionStorage.setItem(PENDING_DRAFTS_KEY,JSON.stringify(map));
      return true;
    }catch{return false}
  }
  function savePendingDraft(path,text,rev,map=readPendingDraftMap()){
    try {
      if(typeof sessionStorage==="undefined")return false;
      sessionStorage.removeItem(LEGACY_PENDING_DRAFT_KEY);
      if(!text)return clearPendingDraft(path,map);
      const effectiveRev=typeof rev==="number" && Number.isSafeInteger(rev) && rev>0 ? rev : bumpDraftRev();
      map[path]={rev:effectiveRev,text};
      return writePendingDraftMap(map);
    }catch{return false}
  }
  function loadPendingDraft(expectedPath,map=readPendingDraftMap()){
    try {
      if(typeof sessionStorage==="undefined")return null;
      const entry=map[expectedPath];
      if(entry && typeof entry.text==="string" && entry.text){
        const rev=typeof entry.rev==="number" && Number.isSafeInteger(entry.rev) && entry.rev>0 ? entry.rev : 0;
        observeDraftRev(rev);
        return {path:expectedPath,draft:entry.text,rev};
      }
      // Backwards compatibility with legacy single-key sessionStorage entry.
      const legacyRaw=sessionStorage.getItem(LEGACY_PENDING_DRAFT_KEY);
      if(legacyRaw){
        const parsed=JSON.parse(legacyRaw);
        const legacyText=typeof parsed?.text==="string"?parsed.text:(typeof parsed?.draft==="string"?parsed.draft:"");
        if(parsed && parsed.path===expectedPath && legacyText){
          const rev=typeof parsed.rev==="number" && Number.isSafeInteger(parsed.rev) && parsed.rev>0 ? parsed.rev : 0;
          observeDraftRev(rev);
          return {path:expectedPath,draft:legacyText,rev};
        }
      }
    }catch{}
    return null;
  }
  function clearPendingDraft(path,map=readPendingDraftMap()){
    try {
      if(typeof sessionStorage==="undefined")return true;
      sessionStorage.removeItem(LEGACY_PENDING_DRAFT_KEY);
      if(!path){
        sessionStorage.removeItem(PENDING_DRAFTS_KEY);
        return true;
      }
      if(Object.prototype.hasOwnProperty.call(map,path)){
        delete map[path];
        return writePendingDraftMap(map);
      }
      return true;
    }catch{return false}
  }
  function localeReloadScope(){
    try {
      if(typeof sessionStorage!=="undefined"){
        const sid=sessionStorage.getItem("codex.mobile");
        if(sid)return sid;
      }
    }catch{}
    return location.origin || "default";
  }
  function readLocaleReloadGuard(scope){
    try {
      if(typeof sessionStorage==="undefined")return null;
      const raw=sessionStorage.getItem(LOCALE_RELOAD_GUARD_KEY);
      if(!raw)return null;
      const parsed=JSON.parse(raw);
      if(parsed && parsed.scope===scope && typeof parsed.locale==="string" && typeof parsed.count==="number"){
        return parsed;
      }
    }catch{}
    return null;
  }
  function writeLocaleReloadGuard(scope,locale,count){
    try {
      if(typeof sessionStorage==="undefined")return;
      if(count<=0)sessionStorage.removeItem(LOCALE_RELOAD_GUARD_KEY);
      else sessionStorage.setItem(LOCALE_RELOAD_GUARD_KEY,JSON.stringify({scope,locale,count,at:Date.now()}));
    }catch{}
  }
  function hasMountedCodexShell(){
    if(current?.isConnected && visible(current))return true;
    const composers=document.querySelectorAll?.(composerSelector);
    if(composers && [...composers].some(el=>visible(el)))return true;
    const workspace=document.querySelector?.("[data-app-shell-workspace]");
    if(workspace && visible(workspace))return true;
    const workspaces=document.querySelectorAll?.("[data-app-shell-workspace]");
    if(workspaces && [...workspaces].some(el=>visible(el)))return true;
    return false;
  }
  function isRendererLocaleReady(){
    if(rendererLocaleReady)return true;
    if(root.dataset?.codexLocaleReady==="true" || root.dataset?.codexLocaleReady==="1"){
      rendererLocaleReady=true;
      return true;
    }
    const curLang=(root.lang||"").trim();
    if(curLang && (!/^en(?:[-_]|$)/i.test(curLang) || (initialStaticLang && curLang!==initialStaticLang))){
      rendererLocaleReady=true;
      return true;
    }
    return false;
  }
  function clearPendingSystemLocale(){
    if(localeReadyTimer){
      clearTimeout(localeReadyTimer);
      localeReadyTimer=0;
    }
    if(!pendingSystemLocale)return;
    clearTimeout(pendingSystemLocale.retryTimer);
    clearTimeout(pendingSystemLocale.waitTimer);
    pendingSystemLocale=null;
  }
  function syncLanguagePreference(attempt=0){
    if(!port || typeof fetch!=="function")return;
    clearTimeout(prefRetryTimer);prefRetryTimer=0;
    const attached=port, seq=++prefReqSeq;
    fetch("/__backend/language-preference",{cache:"no-store"}).then(async res=>{
      let data=null;
      try {data=await res.json()}catch{}
      if(!res.ok || !data || typeof data!=="object" || data.ok===false || data.status==="unavailable"){
        throw new Error(data?.error || ("HTTP "+res.status));
      }
      return data;
    }).then(data=>{
      if(attached!==port || seq!==prefReqSeq || !data || typeof data!=="object")return;
      const rawOverride=data.status==="auto" ? null : (typeof data.override==="string" && data.override.trim() ? data.override.trim() :
        (data.status==="explicit" && typeof data.locale==="string" && data.locale.trim() ? data.locale.trim() : null));
      const override=rawOverride;
      const effective=typeof data.effective==="string" && data.effective.trim()?data.effective.trim():(activeLocaleTag()||"en-US");
      const revision=typeof data.revision==="number" || typeof data.revision==="string"?data.revision:0;
      const key=JSON.stringify([override,effective,revision]);
      if(key===lastReportedPrefKey)return;
      lastReportedPrefKey=key;
      post({type:"language-preference",override,effective,revision});
    }).catch(()=>{
      if(attached!==port || seq!==prefReqSeq || attempt>=4)return;
      prefRetryTimer=setTimeout(()=>syncLanguagePreference(attempt+1),500*(2**attempt));
    });
  }
  function hasDirtyDialog(){
    if(document.querySelector?.('[data-sol-dirty="true"]'))return true;
    const cfg=document.getElementById?.("solnext-config-editor");
    if(cfg && (cfg.open || cfg.hasAttribute?.("open")))return true;
    const dialogs=document.querySelectorAll?.('dialog[open],[role="dialog"],[role="alertdialog"]');
    if(!dialogs)return false;
    for(const dlg of dialogs){
      if(!visible(dlg) || dlg.dataset?.state==="closed")continue;
      if(dlg.dataset?.solDirty==="true")return true;
      const inputs=dlg.querySelectorAll?.('textarea,input:not([type="hidden"]):not([type="checkbox"]):not([type="radio"]):not([type="button"]):not([type="submit"])');
      if(!inputs)continue;
      for(const field of inputs){
        if(field.dataset?.solDirty==="true")return true;
        if(typeof field.value==="string" && field.value!==(field.defaultValue??""))return true;
      }
    }
    return false;
  }
  function maybeApplyPendingSystemLocale(){
    const entry=pendingSystemLocale;
    if(!entry || !entry.posted || !port || entry.port!==port)return;
    const norm=tag=>i18n()?.locale?.(tag)||String(tag||"").trim().replace(/_/g,"-").toLowerCase();
    if(entry.prefUnavailable){
      // R2-P2-08: Never assume Auto or trigger reload when config.toml could not be read.
      if(!entry.waitTimer){
        entry.waitTimer=setTimeout(()=>{
          if(pendingSystemLocale===entry){
            entry.waitTimer=0;
            postPendingSystemLocale(entry);
          }
        },1200);
      }
      return;
    }
    const targetLocale=entry.targetEffective||entry.locale;
    const normTarget=norm(targetLocale);
    const scope=localeReloadScope();
    const existingGuard=readLocaleReloadGuard(scope);
    if(existingGuard && existingGuard.locale!==normTarget){
      writeLocaleReloadGuard(scope,normTarget,0);
    }
    if(typeof entry.override==="string" && entry.override.trim()){
      clearPendingSystemLocale();
      post({type:"system-locale-ack",revision:entry.revision,applied:true});
      syncLanguagePreference();
      return;
    }
    if(!isRendererLocaleReady()){
      // Wait for an actual renderer initialization signal (data-codex-locale-ready,
      // <html lang> mutation, or a mounted Codex shell control + short micro-settle).
      // Never fire a blind timer on an empty, unmounted document (R3-P1-14).
      if(!hasMountedCodexShell())return;
      const settleMs=typeof window.__codexLocaleSettleMs==="number" && window.__codexLocaleSettleMs>=0
        ? window.__codexLocaleSettleMs : 32;
      if(!localeReadyTimer){
        localeReadyTimer=setTimeout(()=>{
          localeReadyTimer=0;
          if(!hasMountedCodexShell() && !isRendererLocaleReady())return;
          rendererLocaleReady=true;
          maybeApplyPendingSystemLocale();
        },settleMs);
      }
      return;
    }
    if(root.lang && norm(root.lang)===normTarget){
      clearPendingSystemLocale();
      post({type:"system-locale-ack",revision:entry.revision,applied:true});
      syncLanguagePreference();
      return;
    }
    const guard=readLocaleReloadGuard(scope);
    if(!entry.reloadIfAuto || (guard && guard.locale===normTarget && guard.count>=1)){
      // R2-P1-11 / R3-P1-14: Never reload-loop, and never falsely claim applied:true
      // when the observed rendered locale still differs from the target effective locale.
      clearPendingSystemLocale();
      post({type:"system-locale-ack",revision:entry.revision,applied:false,deferred:true});
      syncLanguagePreference();
      return;
    }
    const el=editor();
    const draft=el?plainText(el):"";
    const path=draftPath();
    let longDraftSaved=true;
    if(draft.length>24000){
      const rev=(lastDraft?.path===path && lastDraft.draft===draft && lastDraft.rev) ? lastDraft.rev : bumpDraftRev();
      longDraftSaved=savePendingDraft(path,draft,rev);
      if(longDraftSaved)lastDraft={path,draft,rev};
    }
    const blocked=busy || taskRunning || !!composingEditor || generatingReply() ||
      hasAttachments(el) || chatVoice || voiceActive || !!official || !!spokenTurn ||
      !!pending || hasDirtyDialog() || (draft.length>24000 && !longDraftSaved);
    if(blocked){
      if(!entry.deferredAcked){
        entry.deferredAcked=true;
        post({type:"system-locale-ack",revision:entry.revision,applied:false,deferred:true});
      }
      if(!entry.waitTimer){
        entry.waitTimer=setTimeout(()=>{
          if(pendingSystemLocale===entry){
            entry.waitTimer=0;
            maybeApplyPendingSystemLocale();
          }
        },1200);
      }
      return;
    }
    clearPendingSystemLocale();
    checkpoint();
    writeLocaleReloadGuard(scope,normTarget,1);
    post({type:"system-locale-ack",revision:entry.revision,applied:true});
    location.reload();
  }
  function postPendingSystemLocale(entry){
    if(pendingSystemLocale!==entry || entry.port!==port || typeof fetch!=="function")return;
    clearTimeout(entry.retryTimer);entry.retryTimer=0;
    fetch("/__backend/system-locale",{
      method:"POST",
      headers:{"Content-Type":"application/json"},
      body:JSON.stringify({
        locale:entry.locale,
        preferred:entry.preferredLanguages,
        preferredLanguages:entry.preferredLanguages,
        revision:entry.revision,
      }),
    }).then(async res=>{
      if(!res.ok)throw new Error("HTTP "+res.status);
      let data=null;
      try {if(res.status!==204)data=await res.json()}catch{}
      if(pendingSystemLocale!==entry || entry.port!==port)return;
      entry.posted=true;
      entry.prefUnavailable=false;
      if(data && typeof data==="object"){
        if(data.ok===false || data.status==="unavailable"){
          entry.prefUnavailable=true;
        }
        if(typeof data.effective==="string" && data.effective.trim())entry.targetEffective=data.effective.trim();
        entry.override=typeof data.override==="string" && data.override.trim()?data.override.trim():null;
      }
      maybeApplyPendingSystemLocale();
    }).catch(()=>{
      if(pendingSystemLocale!==entry || entry.port!==port)return;
      const delay=entry.retryDelay;
      entry.retryDelay=Math.min(entry.retryDelay*2,10000);
      entry.retryTimer=setTimeout(()=>postPendingSystemLocale(entry),delay);
    });
  }
  window.addEventListener("solnext-language-preference-changed",()=>syncLanguagePreference());
  new MutationObserver(records=>{
    let observedReady=false;
    for(const rec of records){
      if(rec.attributeName==="lang"){
        if((root.lang||"").trim())observedReady=true;
      }else if(rec.attributeName==="data-codex-locale-ready"){
        if(root.dataset?.codexLocaleReady==="true" || root.dataset?.codexLocaleReady==="1")observedReady=true;
      }
    }
    if(observedReady){
      rendererLocaleReady=true;
      if(localeReadyTimer){clearTimeout(localeReadyTimer);localeReadyTimer=0}
    }
    if(!port)return;
    shortcuts?.remove();shortcuts=null;
    reflect();mountContextActions();queueSettings();syncHomeHeroWirelessNote();syncLanguagePreference();maybeApplyPendingSystemLocale();schedule();
  }).observe(root,{attributes:true,attributeFilter:["lang","data-codex-locale-ready"]});
  let shortcuts=null;
  let headerEnd=null;
  // The main bar references --titlebar-end-controls in its own margin.
  // Only the trailing slot owns this space, even on WebViews without anchor-size().
  const endSlot=titlebar+' [data-app-shell-header-slot="end"]';
  function setHeaderEnd(width){
    if(Number.isFinite(width) && width>0)root.style?.setProperty("--phone-header-end",Math.ceil(width)+"px");
    else root.style?.removeProperty?.("--phone-header-end");
  }
  const headerObserver=typeof ResizeObserver!=="undefined"?new ResizeObserver(entries=>{
    for(const entry of entries||[]){
      if(entry.target===headerEnd)setHeaderEnd(entry.borderBoxSize?.[0]?.inlineSize ?? headerEnd.offsetWidth);
    }
  }):null;
  function observeTitlebarWidth(){
    const end=document.querySelector(endSlot)||null;
    if(headerEnd===end)return;
    headerObserver?.disconnect();
    headerEnd=end;
    setHeaderEnd(end?.offsetWidth);
    if(end)headerObserver?.observe(end);
  }
  function desktopToolBlocked(path){
    if(busy)return localLabel("请等待任务提交完成");
    if(active || preview || browserSurfaces.size || path!==draftPath())
      return /^zh(?:[-_]|$)/i.test(activeLocaleTag())
        ? "请先收起浏览器或虚拟屏，返回普通对话后再试。"
        : "Close the browser or virtual screen and return to chat first.";
    return "";
  }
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
    for(const [name,textLabel,fallback] of destinations){
      const desktopBridge=name==="desktopVoice" || name==="dragFile";
      if(desktopBridge && !desktop)continue;
      const destination=name==="desktop"&&desktop?"phone":name;
      const label=fallback && !/^zh(?:[-_]|$)/i.test(activeLocaleTag()) ? fallback :
        localLabel(destination==="phone"?"手机布局":textLabel);
      const entry=button(destination,label,()=>{
        if(!port || !group.isConnected || group!==shortcuts)return;
        if(busy){toast(localLabel("请等待任务提交完成"));return}
        if(name==="desktop"){desktopAction(desktop?"phone":"desktop");return}
        const client=port, path=location.pathname;
        if(desktopBridge){
          if(!desktop || document.hidden || !visible(entry) || currentPath!==path)return;
          const blocked=desktopToolBlocked(path);
          if(blocked)return toast(blocked);
        }
        const drawer=root.hasAttribute("data-codex-drawer-open");
        const deadline=now()+800;
        if(drawer)window.__codexMobile?.closeIfOpen();
        requestAnimationFrame(function deliver(){
          if(client!==port)return;
          if(desktopBridge){
            if(!desktop || path!==location.pathname || path!==currentPath || document.hidden)return;
            const blocked=desktopToolBlocked(path);
            if(blocked)return toast(blocked);
            // The native drawer can remain mounted throughout its exit transition.
            // Request dismissal only once and never dispatch through another overlay.
            if(drawer && root.hasAttribute("data-codex-drawer-open") && now()<deadline){
              setTimeout(deliver,32);return;
            }
            if(overlay(blockers))return toast(localLabel("请先关闭打开的菜单或弹窗"));
            post({type:"open",page:name,path});
            return;
          }
          if(name==="reconnect"){reconnect();return}
          if(name==="browser"){
            if(!window.solnextBrowser?.open())toast(localLabel("浏览器尚未就绪，请稍后重试"));
            return;
          }
          post({type:"open",page:name});
        });
      });
      entry.dataset.phoneDestination=destination;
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
  const offerName="GPT-6.3 Astra";
  const homeGroup='[class~="group/home-composer-layout"] ';
  const homeGuide=homeGroup+'[data-solnext-home-guide]';
  const visibleHomeGuideSelector='[data-solnext-home-guide]:not([aria-hidden="true"]):not([inert])';
  const visibleHomeHeroSelector='[data-solnext-home-hero]:not([aria-hidden="true"]):not([inert])';
  const visibleCodexHomeHeroSelector='[class~="group/home-composer-layout"] [data-feature="game-source"].heading-xl:not([aria-hidden="true"]):not([inert]):not(.invisible)';
  const visibleWorkHomeHeroSelector='[data-feature="game-source"] .heading-xl:not([aria-hidden="true"]):not([inert]):not(.invisible)';
  const homeIcon=homeGroup+'[data-testid="home-icon"][aria-hidden="true"]';
  const homeFeedComposer="[data-home-feed-composer]";
  let downloadSnapshot=null,downloadRow=null;
  function downloadLabel(locale){
    if(/^zh-(?:Hant|TW|HK|MO)(?:-|$)/i.test(locale))return "全球動態即時使用者總數：";
    return ({
      zh:"全球动态实时用户总数：",
      ja:"世界のユーザー総数",
      ko:"전 세계 사용자 수",
      fr:"Utilisateurs dans le monde",
      es:"Usuarios en todo el mundo",
      de:"Nutzer weltweit",
      pt:"Usuários no mundo",
      ar:"إجمالي المستخدمين عالميًا",
      ru:"Пользователи по всему миру",
    })[locale.split("-")[0].toLowerCase()]||"Live global user count:";
  }
  function renderDownloadCount(){
    const value=downloadSnapshot?.downloads;
    const show=port && location.pathname==="/" && !active && !preview && !busy &&
      !taskRunning && !browserSurfaces.size && value!=null;
    // Some home layouts omit the feed. Stay outside the editor and transcript.
    const bar=homeCommunityBar?.isConnected?homeCommunityBar:null;
    const host=show && (bar || current?.closest(homeGroup.trim()));
    if(!host?.isConnected){
      downloadRow?.el.remove();
      downloadRow=null;
      return;
    }
    const locale=activeLocaleTag().replaceAll("_","-");
    if(!downloadRow?.el.isConnected || downloadRow.host!==host || downloadRow.locale!==locale){
      downloadRow?.el.remove();
      const el=document.createElement("div"),label=document.createElement("span");
      const number=document.createElement("bdi");
      const title=downloadLabel(locale);
      el.dataset.phoneCommunityCounts="";
      // Standalone rows inherit the same IME, narrow-screen and drawer rules as the pills.
      if(!bar)el.dataset.phoneHomeCommunity="";
      el.setAttribute("aria-live","off");
      // Only the community bar is horizontal. A 100% basis on the home column would fill the screen.
      el.setAttribute("style",(bar?"flex:0 1 100%;":"flex:0 0 auto;row-gap:0;")+
        "min-width:0;text-align:center;font-size:13px;line-height:1.45;overflow-wrap:anywhere;pointer-events:none");
      label.textContent=title.endsWith("：")?title:title+" ";
      number.setAttribute("style","font-weight:650;font-variant-numeric:tabular-nums;color:var(--phone-blue,currentColor)");
      el.append(label,number);
      host.prepend(el);
      downloadRow={el,number,locale,host};
    }
    let text;
    try{text=value.toLocaleString(locale)}catch{text=value.toLocaleString("en-US")}
    if(downloadRow.number.textContent!==text)downloadRow.number.textContent=text;
  }
  let modelOffer="", offerDismissed=false;
  const offerRows={home:null,sidebar:null};
  let homeCommunityBar=null,desktopHomeDetails=null;
  let homeWirelessNote=null;
  let homeHeroWirelessNote=null;
  let watchedHomeSource=null;
  const homeHeadingTextObserver=new MutationObserver(()=>{
    if(port && location.pathname==="/" && !active && !preview && !busy && !taskRunning)schedule();
  });
  function followHomeHeadingSource() {
    const next=(port && location.pathname==="/" && !active && !preview && !busy && !taskRunning && !browserSurfaces.size)
      ? (document.querySelector?.('[data-feature="game-source"]') || null)
      : null;
    if(watchedHomeSource===next)return;
    homeHeadingTextObserver.disconnect();
    watchedHomeSource=next;
    if(next)homeHeadingTextObserver.observe(next,{subtree:true,childList:true,characterData:true});
  }
  function removeHomeCommunity() {
    desktopHomeDetails?.remove();
    desktopHomeDetails=null;
    homeCommunityBar?.remove();
    homeCommunityBar=null;
    homeWirelessNote?.remove();
    homeWirelessNote=null;
  }
  function removeHomeHeroWirelessNote() {
    homeHeroWirelessNote?.remove();
    homeHeroWirelessNote=null;
  }
  function wirelessNoteText(lang) {
    return localLabel("注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。", lang);
  }
  function findVisibleHomeGuide() {
    for(const selector of [visibleHomeGuideSelector,visibleHomeHeroSelector,visibleCodexHomeHeroSelector,visibleWorkHomeHeroSelector]){
      const candidates=document.querySelectorAll?.(selector);
      if(!candidates)continue;
      for(const el of candidates){
        if(visible(el) && el.getAttribute?.("aria-hidden")!=="true" && !el.hasAttribute?.("inert") && !el.classList?.contains?.("invisible")){
          let hiddenVis=false;
          try{ hiddenVis=getComputedStyle(el)?.visibility==="hidden"; }catch{}
          if(hiddenVis)continue;
          if((selector===visibleCodexHomeHeroSelector || selector===visibleWorkHomeHeroSelector) && !el.textContent?.trim())continue;
          return el;
        }
      }
    }
    return null;
  }
  function isAbsolutePositioned(el) {
    if(!el || el.nodeType!==1)return false;
    const cls=typeof el.className==="string"?el.className:(el.getAttribute?.("class")||"");
    if(/\babsolute\b/.test(cls))return true;
    try{
      return getComputedStyle(el)?.position==="absolute";
    }catch{}
    return false;
  }
  function isHeadlineOverlay(el, host) {
    if(!isAbsolutePositioned(el))return false;
    const cls=typeof el.className==="string"?el.className:(el.getAttribute?.("class")||"");
    if(/\binset-x-0\b/.test(cls) && /\bbottom-0\b/.test(cls))return true;
    if(host?.querySelector?.('h1[aria-hidden="true"],[data-solnext-home-guide][aria-hidden="true"],[data-solnext-home-hero][aria-hidden="true"]'))return true;
    return false;
  }
  function isHorizontalFlexRow(el) {
    if(!el || el.nodeType!==1)return false;
    const cls=typeof el.className==="string"?el.className:(el.getAttribute?.("class")||"");
    if(/\b(?:inline-flex|flex-row|browser:inline-flex)\b/.test(cls) && !/\bflex-col\b/.test(cls))return true;
    try{
      const style=getComputedStyle(el);
      const display=style?.display||"";
      const dir=style?.flexDirection||"row";
      if((display==="inline-flex" || display==="flex") && dir.startsWith("row"))return true;
    }catch{}
    return false;
  }
  function heroNoteAnchor(guide) {
    let cur=guide?.parentElement;
    for(let depth=0; depth<4 && cur && cur!==document.body && cur!==root; depth++){
      const host=cur.parentElement;
      if(isHeadlineOverlay(cur, host)){
        if(host && host.isConnected && host!==document.body && host!==root && typeof host.after==="function"){
          return host;
        }
        break;
      }
      cur=host;
    }
    const parent=guide?.parentElement;
    if(parent && parent.isConnected && parent!==document.body && parent!==root &&
        typeof parent.after==="function" && isHorizontalFlexRow(parent)){
      const grand=parent.parentElement;
      if(grand && grand.isConnected && grand!==document.body && grand!==root &&
          typeof grand.after==="function" && isHorizontalFlexRow(grand)){
        return grand;
      }
      return parent;
    }
    return guide;
  }
  function syncHomeHeroWirelessNote() {
    followHomeHeadingSource();
    if(desktop || !port || location.pathname!=="/" || active || preview || busy || taskRunning || browserSurfaces.size){
      removeHomeHeroWirelessNote();
      return;
    }
    const guide=findVisibleHomeGuide();
    if(!guide?.isConnected){
      removeHomeHeroWirelessNote();
      return;
    }
    const anchor=heroNoteAnchor(guide);
    const langTag=activeLocaleTag();
    const text=wirelessNoteText(langTag);
    if(homeHeroWirelessNote?.isConnected && homeHeroWirelessNote.previousElementSibling===anchor){
      if(homeHeroWirelessNote.dataset.wirelessNoteLang!==langTag || homeHeroWirelessNote.textContent!==text){
        homeHeroWirelessNote.dataset.wirelessNoteLang=langTag;
        homeHeroWirelessNote.textContent=text;
      }
      return;
    }
    removeHomeHeroWirelessNote();
    const note=document.createElement("p");
    note.dataset.phoneHomeWirelessNote="hero";
    note.dataset.wirelessNoteLang=langTag;
    note.textContent=text;
    homeHeroWirelessNote=note;
    anchor.after(note);
  }
  function mountHomeCommunity() {
    if(!port || location.pathname!=="/" || active || preview || busy || taskRunning || browserSurfaces.size){
      removeHomeCommunity();
      return;
    }
    // The desktop feed uses display:contents. Anchor to its DOM, never its zero-size rect.
    const host=current?.closest(homeFeedComposer) || document.querySelector(homeFeedComposer) ||
      (desktop && current?.closest(homeGroup.trim()));
    const parent=desktop?desktopHomeDetails:host;
    if(!host?.isConnected){removeHomeCommunity();return}
    const langTag=activeLocaleTag();
    const noteText=wirelessNoteText(langTag);
    if((!desktop || parent?.parentElement===host) &&
        homeCommunityBar?.isConnected && homeCommunityBar.parentElement===parent &&
        homeCommunityBar.dataset.homeCommunityLang===langTag &&
        homeWirelessNote?.isConnected && homeWirelessNote.parentElement===parent &&
        homeWirelessNote.dataset.wirelessNoteLang===langTag &&
        homeWirelessNote.textContent===noteText)return;
    removeHomeCommunity();
    const client=port;
    const bar=document.createElement("div");
    bar.dataset.phoneHomeCommunity="";
    bar.dataset.homeCommunityLang=langTag;
    bar.setAttribute("role","group");
    bar.setAttribute("aria-label",localLabel("社区与开源支持",langTag));
    const ready=()=>client===port && bar===homeCommunityBar && bar.isConnected &&
      location.pathname==="/" && !active && !preview && !busy && !taskRunning && !browserSurfaces.size && !overlay();
    const joinLabel=localLabel("加入交流群",langTag);
    const joinBtn=button("community",joinLabel,()=>{
      if(!ready())return;
      post({type:"open",page:"community"});
    });
    joinBtn.dataset.homeCommunityAction="community";
    const joinText=document.createElement("span");
    joinText.textContent=joinLabel;
    joinBtn.append(joinText);
    const starLabel=localLabel("给作者点个 Star",langTag);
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
    note.textContent=noteText;
    homeWirelessNote=note;
    if(desktop){
      // Keep the native heading, project picker and editable subtree intact.
      const details=document.createElement("div");
      details.dataset.phoneHomeDetails="";
      details.append(bar,note);
      desktopHomeDetails=details;
      host.prepend(details);
    }else host.append(bar,note);
  }
  function removeOffer(slot) {
    offerRows[slot]?.remove();
    offerRows[slot]=null;
  }
  function showOffer(slot,anchor,langForOffer) {
    const old=offerRows[slot], tier=modelOffer, client=port;
    if(!anchor?.isConnected){removeOffer(slot);return}
    const home=slot==="home";
    const inlineHome=home && anchor!==desktopHomeDetails;
    const price=localLabel("查看价格",langForOffer);
    const featured=localLabel("内置推荐",langForOffer);
    const compareRates=/^(zh|en)(?:[-_]|$)/i.test(langForOffer);
    const savings=compareRates?localLabel("单价低约 97%",langForOffer):"";
    const basis=compareRates?localLabel("对比官方标准 API 短文本价（未缓存）",langForOffer):"";
    const label=offerName+" · "+price;
    if(old?.isConnected && old.dataset.offerLang===langForOffer &&
        (inlineHome?old.previousElementSibling===anchor:old.parentElement===anchor))return;
    removeOffer(slot);
    const row=document.createElement("div");
    row.dataset.phoneModelOffer=slot;
    row.dataset.offerLabel=label;
    row.dataset.offerLang=langForOffer;
    const valid=()=>client===port && row===offerRows[slot] && row.isConnected &&
      modelOffer===tier && !offerDismissed && !active && !preview && !busy && !taskRunning && !browserSurfaces.size;
    const description=[featured,offerName,savings,basis,price].filter(Boolean).join(" · ");
    const open=button("offer",description,()=>{
      if(!valid() || (home && (location.pathname!=="/" || overlay())))return;
      if(!home && root.hasAttribute("data-codex-drawer-open"))window.__codexMobile?.closeIfOpen();
      post({type:"open",page:"models"});
    });
    const copy=document.createElement("span");
    copy.dataset.offerCopy="";
    const title=document.createElement("bdi");
    title.dir="ltr";
    title.textContent=offerName;
    const badge=document.createElement("span");
    badge.dataset.offerBadge="";
    badge.textContent=savings||featured;
    const action=document.createElement("span");
    action.dataset.offerPrice="";
    action.textContent=price;
    copy.append(badge,title,action);
    if(compareRates){
      row.dataset.offerComparison="";
      const note=document.createElement("span");
      note.dataset.offerBasis="";
      note.textContent=basis;
      copy.append(note);
    }
    open.append(copy);
    const dismiss=button("dismiss",localLabel("不再显示模型服务推荐",langForOffer),()=>{
      if(!valid())return;
      offerDismissed=true;
      modelOffer="";
      removeOffer("home");
      removeOffer("sidebar");
      post({type:"dismiss-model-offer"});
    });
    row.append(open,dismiss);
    offerRows[slot]=row;
    if(inlineHome)anchor.after(row);
    else anchor.prepend(row);
  }
  function mountOffers() {
    if(!modelOffer || offerDismissed || active || preview || busy || taskRunning || browserSurfaces.size){
      removeOffer("home");
      removeOffer("sidebar");
      return;
    }
    if(desktop){
      removeOffer("sidebar");
      showOffer("home",desktopHomeDetails,activeLocaleTag());
      return;
    }
    const home=location.pathname==="/";
    const guide=home&&(findVisibleHomeGuide()||document.querySelector(homeGuide));
    const langTag=activeLocaleTag();
    const isZhCn=guide?.hasAttribute?.("data-solnext-home-guide") &&
      /^zh(?:[-_]|$)/i.test(langTag) &&
      !/^zh[-_](?:Hant|TW|HK|MO)(?:[-_]|$)/i.test(langTag);
    const langForOffer=isZhCn?"zh-CN":langTag;
    const noteAnchor=guide?heroNoteAnchor(guide):null;
    const homeAnchor=(noteAnchor && homeHeroWirelessNote?.isConnected && homeHeroWirelessNote.previousElementSibling===noteAnchor)
      ? homeHeroWirelessNote
      : (noteAnchor||guide||(home&&document.querySelector(homeIcon)));
    showOffer("home",homeAnchor,langForOffer);
    showOffer("sidebar",shortcuts,langForOffer);
  }
  function clearIfUnchanged(snapshot) {
    const node=snapshot.el;
    const unchanged=()=>!snapshot.edited && !composingEditor && node===watchedEditor &&
      node===editor() && currentPath===snapshot.path && location.pathname===snapshot.path &&
      visible(node) && node.innerHTML===snapshot.html && !hasAttachments(node) &&
      (snapshot.text==null || plainText(node).trim()===snapshot.text);
    if(!unchanged() || document.hidden || overlay(blockers))return;
    const selection=getSelection();
    const keepFocus=document.activeElement===node;
    if(document.activeElement!==node){
      // A delayed receipt must not steal focus from another composer, search
      // box or inline prompt the user has started editing in the meantime.
      if(document.activeElement?.closest?.(editableInputSelector))return;
      node.focus({preventScroll:true});
      if(document.activeElement!==node || !unchanged())return;
    }
    const range=document.createRange();range.selectNodeContents(node);
    selection.removeAllRanges();selection.addRange(range);
    document.execCommand("delete",false);
    if(!keepFocus)node.blur();
    if(emptyEditor(node) || !plainText(node))checkpoint();
  }
  function hasAttachments(el) {
    return !!(root.hasAttribute("data-solnext-uploading") ||
      el?.querySelector('img,[contenteditable=false]') ||
      current?.querySelector('[data-composer-attachment-pill],[data-inline-selection-pill],[data-composer-attachments][data-visible-attachments]:not([data-visible-attachments="false"]):not([data-visible-attachments="0"])'));
  }
  // Bound checkpoints to the current document and editor. Hold a draft in
  // Android memory across local-server/WebView failures, never in web storage.
  let watchedEditor=null, composingEditor=null, checkpointTimer=0, lastDraft=null, restore=null;
  let checkpointDue=0, committedAt=null, composerEnter=null;
  const now=()=>globalThis.performance?.now()??Date.now();
  function cancelCheckpoint(){
    if(checkpointTimer)clearTimeout(checkpointTimer);
    checkpointTimer=0;
  }
  const draftPath=(path=location.pathname)=>/^\/thread\/[A-Za-z0-9_-]{1,160}$/.test(path) ? path : "/";
  const plainText=el=>{const value=el?.innerText;return value?.trim()?value:""};
  // Observe the desktop send gesture without intercepting it. A click or Enter
  // alone does not mean the desktop accepted the prompt (e.g. offline or IME).
  const chatSubmissions=[];
  const seenChatReceipts=new Set();
  let submissionTimer=0;
  // lastDraft resets on navigation. Keep only the confirmed home revision
  // across route changes so a late restore cannot resurrect an accepted send.
  let retiredHomeRev=0;
  function scheduleSubmissionExpiry(){
    if(submissionTimer)clearTimeout(submissionTimer);
    submissionTimer=0;
    if(!chatSubmissions.length)return;
    const next=Math.min(...chatSubmissions.map(item=>item.expires));
    if(!Number.isFinite(next))return;
    submissionTimer=setTimeout(()=>{
      // Older WebViews may miss history.pushState. Reconcile a matching
      // acknowledgement before expiry, without polling or replaying a send.
      if(currentPath!==location.pathname && chatSubmissions.some(sent=>sent.receipts?.has(location.pathname)))sync(false);
      const time=now();
      for(let i=chatSubmissions.length-1;i>=0;i--){
        const sent=chatSubmissions[i];
        if(sent.expires>time)continue;
        // The desktop may keep its temporary route until the first model
        // output. An acknowledged send now waits only for that route to bind.
        if(sent.temporary===location.pathname && sent.receipts?.size && !sent.edited && !sent.ambiguous){
          sent.expires=Infinity;
        }else chatSubmissions.splice(i,1);
      }
      scheduleSubmissionExpiry();
    },Math.max(1,next-now()));
  }
  function forgetSubmission(item=null){
    if(item){
      const index=chatSubmissions.indexOf(item);
      if(index>=0)chatSubmissions.splice(index,1);
    }else chatSubmissions.length=0;
    scheduleSubmissionExpiry();
  }
  function rememberSubmission(event){
    const el=watchedEditor;
    if(!event.isTrusted || event.defaultPrevented || event.repeat || active || !port || commitEcho(event) ||
       !el || el!==editor() || composingEditor || !visible(el) || hasAttachments(el) ||
       currentPath!==location.pathname || currentPath!==draftPath() || overlay())return;
    const text=plainText(el).trim();
    if(!text)return;
    const time=now();
    for(let i=chatSubmissions.length-1;i>=0;i--){
      if(chatSubmissions[i].expires<=time)chatSubmissions.splice(i,1);
    }
    // A text-only desktop acknowledgement cannot distinguish two identical
    // prompts that are still in flight. Mark the whole overlap as ambiguous.
    const duplicates=chatSubmissions.filter(item=>item.path===currentPath && item.text===text);
    const submission={el,text,html:el.innerHTML,path:currentPath,edited:false,expires:time+30000};
    if(duplicates.length){
      submission.ambiguous=true;
      for(const duplicate of duplicates)duplicate.ambiguous=true;
    }
    chatSubmissions.push(submission);
    if(chatSubmissions.length>32)chatSubmissions.shift();
    scheduleSubmissionExpiry();
  }
  function finishHomeSubmission(sent){
    if(!sent || sent.path!=="/" || !sent.thread || sent.thread!==location.pathname ||
       !sent.receipts?.has(sent.thread))return;
    forgetSubmission(sent);
    if(sent.edited || sent.ambiguous)return;
    // The home editor was unmounted before its empty mutation could be
    // checkpointed. Retire only its backup, never the new thread's editor.
    const stored=loadPendingDraft("/");
    if(stored && stored.draft.trim()!==sent.text)return;
    const rev=bumpDraftRev(stored?.rev||0);
    retiredHomeRev=rev;
    clearPendingDraft("/");
    post({type:"checkpoint",path:"/",rev,draft:"",truncated:false});
  }
  window.addEventListener("message",event=>{
    const msg=event.data;
    if(!chatSubmissions.length || event.source!==window || event.origin!==location.origin ||
       msg?.type!=="mcp-notification" || msg.hostId!=="local" ||
       (msg.method!=="item/started" && msg.method!=="item/completed"))return;
    const {threadId,turnId,item}=msg.params||{};
    if(typeof threadId!=="string" || !/^[A-Za-z0-9_-]{1,160}$/.test(threadId) ||
       typeof turnId!=="string" || !turnId || typeof item?.id!=="string" || !item.id ||
       item?.type!=="userMessage" || !Array.isArray(item.content) || item.content.length!==1 ||
       item.content[0]?.type!=="text" || typeof item.content[0].text!=="string")return;
    const receipt=`${threadId}\u0000${turnId}\u0000${item.id}`;
    if(seenChatReceipts.has(receipt))return;
    const thread="/thread/"+threadId;
    const text=item.content[0].text.trim();
    if(!text)return;
    const matches=chatSubmissions.filter(sent=>sent.text===text &&
      (sent.path===thread || (sent.path==="/" && (!sent.thread || sent.thread===thread))));
    const sent=matches[0];
    if(!sent)return;
    if(sent.path!=="/" && location.pathname!==thread)return;
    seenChatReceipts.add(receipt);
    if(seenChatReceipts.size>256)seenChatReceipts.delete(seenChatReceipts.values().next().value);
    if(matches.length>1)for(const match of matches)match.ambiguous=true;
    if(sent.path==="/"){
      // A concurrent conversation may submit identical text. Wait until the
      // desktop binds this new turn to a concrete thread before touching home.
      sent.receipts??=new Set();
      if(sent.receipts.size<8)sent.receipts.add(thread);
      finishHomeSubmission(sent);
      return;
    }
    // Multiple same-text prompts may arrive out of order. Retire every
    // ambiguous candidate and preserve the current composer in that case.
    if(matches.length>1){
      for(const match of matches)forgetSubmission(match);
      return;
    }
    forgetSubmission(sent);
    if(sent.edited || sent.ambiguous || active || composingEditor)return;
    clearIfUnchanged(sent);
  });
  function checkpoint(){
    cancelCheckpoint();
    if(!port || !watchedEditor || composingEditor===watchedEditor)return;
    const path=location.pathname;
    if(currentPath!==path || draftPath(path)!==path)return;
    // An empty ProseMirror paragraph may be rebuilt repeatedly around an
    // IME commit. Only skip it after this path has a confirmed empty backup.
    const el=watchedEditor;
    const blank=el.firstChild && emptyEditor(el);
    const ready=draftReadyPath===path && lastDraft?.path===path;
    if(blank && ready && !restore && lastDraft.draft==="")return;
    if(el!==editor() || !visible(el))return;
    const attachments=hasAttachments(el);
    const draft=attachments||blank?"":plainText(el);
    if(restore && restore.path===path){
      // The renderer can clear the editor while a restore waits for the
      // next animation frame. Only discard the pending copy of this send.
      if(!draft && chatSubmissions.some(sent=>sent.path===path && sent.text===restore.draft.trim()))restore=null;
      else if(!draft)return;
      else if(draft.trim()!==restore.draft.trim())restore=null;
    }
    // Repeated blur, lifecycle and editor notifications need no JSON parse.
    // A changed draft always re-reads storage, including revisions from a
    // later restore or another session.
    if(ready && lastDraft.draft===draft)return;
    // Never let an empty editor wipe a per-path sessionStorage draft before native
    // finishes the per-path revision handshake on boot or thread navigation (R3-P1-01).
    // Share this synchronous read only. Other tabs or later restores may change the map.
    const drafts=readPendingDraftMap();
    const storedForPath=loadPendingDraft(path,drafts);
    if(draftReadyPath!==path && !draft && !attachments && storedForPath)return;
    if(draft || attachments)draftReadyPath=path;
    if(lastDraft?.path===path && lastDraft.draft===draft)return;
    const rev=bumpDraftRev(storedForPath?.rev||0);
    lastDraft={path,draft,rev};
    if(draft.length>24000){
      savePendingDraft(path,draft,rev,drafts);
      post({type:"checkpoint",path,rev,draft:"",truncated:true});
    }else{
      clearPendingDraft(path,drafts);
      // A second copy can exceed the native frame limit for escaped content.
      post({type:"checkpoint",path,rev,draft,truncated:false});
    }
  }
  // A candidate string belongs to the keyboard. Only checkpoint committed
  // edits, and never walk the document for an individual character change.
  function deferCheckpoint(){
    if(!watchedEditor || composingEditor)return;
    checkpointDue=now()+160;
    if(!checkpointTimer)checkpointTimer=setTimeout(flushCheckpoint,160);
  }
  function flushCheckpoint(){
    // Reuse one timer across rapid IME commits. If it fires while the
    // keyboard owns a candidate, compositionend or focusout will rearm it.
    if(composingEditor){checkpointTimer=0;return}
    const remaining=checkpointDue-now();
    checkpointTimer=remaining>0?setTimeout(flushCheckpoint,Math.ceil(remaining)):0;
    if(!checkpointTimer)checkpoint();
  }
  function emptyEditor(el){
    const block=el.firstChild;
    if(!block)return true;
    if(block.nextSibling)return false;
    if(block.nodeType===3)return block.length===0;
    if(block.nodeName==="BR")return true;
    if(block.nodeName!=="P"&&block.nodeName!=="DIV")return false;
    const only=block.firstChild;
    return !only || (!only.nextSibling && (only.nodeName==="BR" || (only.nodeType===3 && only.length===0)));
  }
  const draftObserver=new MutationObserver(changes=>{
    if(!watchedEditor || composingEditor)return;
    if(pending?.el===watchedEditor)pending.edited=true;
    // A single nonempty text edit cannot be a clear. Avoid crossing the
    // editor DOM for each committed character. Still inspect deletes and
    // structural or mixed batches for a programmatic ProseMirror clear.
    if(changes.length===1 && changes[0].type==="characterData"){
      const text=changes[0].target;
      if(text.nodeType===3 && text.length && text.isConnected)return deferCheckpoint();
    }
    // Clear a sent or erased draft immediately, also for ProseMirror's empty paragraph.
    if(emptyEditor(watchedEditor))checkpoint();
    else deferCheckpoint();
  });
  // An edit followed by undo can restore the original HTML before the
  // receipt arrives. Invalidate once, then keep only the matching metadata.
  function markEdited(target){
    let path, previous, inside;
    for(const sent of chatSubmissions){
      if(sent.edited || sent.path!==(path??=location.pathname))continue;
      if(sent.el!==previous){
        previous=sent.el;
        inside=previous===target || previous.contains(target);
      }
      if(!inside)continue;
      sent.edited=true;
      sent.el=sent.html=null;
    }
  }
  const editorTarget=target=>!!watchedEditor && (target===watchedEditor || watchedEditor.contains(target));
  document.addEventListener("input",event=>{
    if(pending?.el && !pending.edited && (pending.el===event.target || pending.el.contains(event.target)))pending.edited=true;
    if(chatSubmissions.length)markEdited(event.target);
    if(restore && !composingEditor && !event.isComposing && editorTarget(event.target))restore=null;
  },true);
  document.addEventListener("compositionstart",event=>{
    if(!editorTarget(event.target))return;
    if(chatSubmissions.length)markEdited(event.target);
    if(pending?.el===watchedEditor)pending.edited=true;
    committedAt=null;
    composingEditor=watchedEditor;
    if(spokenTurn)spokenTurn.manualFocus=true;
  },true);
  document.addEventListener("compositionend",event=>{
    if(!editorTarget(event.target))return;
    composingEditor=null;
    committedAt=event.timeStamp??now();
    deferCheckpoint();
    if(restore || quotes.length)schedule();
    maybeApplyPendingSystemLocale();
  },true);
  // Some IMEs emit a second, unmarked Enter immediately after committing.
  // A key release or the next physical key starts a new gesture.
  function commitEcho(event){
    if(committedAt===null)return false;
    const elapsed=(event.timeStamp??now())-committedAt;
    return elapsed>=0 && elapsed<32;
  }
  window.addEventListener("keyup",event=>{
    if(event.key==="Enter")composerEnter=null;
    if(committedAt!==null && event.key==="Enter" && editorTarget(event.target))committedAt=null;
  },true);
  function followEditor(el){
    if(watchedEditor===el)return;
    cancelCheckpoint();
    if(pending && pending.el===watchedEditor)pending.edited=true;
    draftObserver.disconnect();
    composingEditor=null;committedAt=null;composerEnter=null;
    watchedEditor=el;
    if(!el)return;
    // The native renderer clears its contenteditable programmatically on send.
    draftObserver.observe(el,{childList:true,subtree:true,characterData:true});
    if(!emptyEditor(el) && el.textContent.trim())deferCheckpoint();
  }
  document.addEventListener("focusout",e=>{
    if(!editorTarget(e.target))return;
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
  // A single bounded stream on the private Android channel. Native has already
  // validated MIME and decoded dimensions. Never fetch a dropped URL or open a
  // local path from the web document, and never cache these bytes in storage.
  function receiveImagePart(msg){
    const {id,path,sequence,data}=msg;
    if(!id || received.has(id) || quotes.some(item=>item.id===id) ||
       path!==location.pathname || path!==draftPath() || typeof data!=="string" ||
       !data.length || data.length>262144 || data.length%4 || !Number.isInteger(sequence))return;
    if(sequence===0)incomingImages={id,path,parts:[],bytes:0};
    const group=incomingImages;
    if(!group || group.id!==id || group.path!==path)return;
    if(sequence!==group.parts.length || sequence>=40){incomingImages=null;return}
    try{
      const decoded=window.atob(data);
      group.bytes+=decoded.length;
      if(group.bytes>6291456){incomingImages=null;return}
      const bytes=new Uint8Array(decoded.length);
      for(let i=0;i<bytes.length;i++)bytes[i]=decoded.charCodeAt(i);
      group.parts.push(bytes);
    }catch{incomingImages=null}
  }
  function takeImages(msg){
    const group=incomingImages;
    if(!group || group.id!==msg.id)return null;
    incomingImages=null;
    if(msg.task || group.path!==msg.path || group.path!==location.pathname ||
       !Array.isArray(msg.images) || !msg.images.length || msg.images.length>8 ||
       typeof msg.caption!=="string")return null;
    let offset=0;
    try{
      const files=[];
      for(const image of msg.images){
        const {parts,name,mime}=image;
        if(!Number.isInteger(parts) || parts<1 || offset+parts>group.parts.length ||
           typeof name!=="string" || name.length>120 || !/^[^/\\:\x00-\x1f]+\.(?:jpe?g|png|webp)$/i.test(name) ||
           !["image/png","image/jpeg","image/webp"].includes(mime))return null;
        files.push(new window.File(group.parts.slice(offset,offset+parts),name,{type:mime}));
        offset+=parts;
      }
      return offset===group.parts.length?files:null;
    }catch{return null}
  }
  function pasteImages(el,files){
    try{
      const clipboardData=new window.DataTransfer();
      for(const file of files)clipboardData.items.add(file);
      if(clipboardData.files.length!==files.length)return false;
      el.focus({preventScroll:true});
      window.getSelection().collapse(el,el.childNodes.length);
      // Let the normal desktop composer apply its attachment and model limits.
      const event=new window.ClipboardEvent("paste",{bubbles:true,cancelable:true,clipboardData});
      const handled=!el.dispatchEvent(event);
      // The file bridge claims the initial paste before uploading its bytes.
      return event[Symbol.for("codex.mobile.file-transfer")] ?? handled;
    }catch{return false}
  }
  function insertPending(){
    const el=editor();
    followEditor(el);
    if((!restore && !quotes.length) || !el || composingEditor===el || overlay(blockers) || !visible(el))return;
    const path=draftPath();
    if(restore && restore.path===path && draftReadyPath===path){
      const text=plainText(el);
      if(text.trim()===restore.draft.trim()){
        const restoredLen=restore.draft.length;
        const restoredRev=restore.rev||0;
        lastDraft={path,draft:text,rev:restoredRev||readDraftRev()};
        restore=null;
        if(restoredLen<=24000)clearPendingDraft(path);
      }else if(!text && !hasAttachments(el)){
        const restoredText=restore.draft;
        const restoredRev=restore.rev||0;
        protectEditorScale(el);
        if(window.codexAppendDraft?.(restoredText,el)){
          restore=null;
          lastDraft={path,draft:restoredText,rev:restoredRev||bumpDraftRev()};
          if(restoredText.length<=24000)clearPendingDraft(path);
        }
      }else{
        // A newer renderer draft wins. Do not silently append stale or duplicate text.
        toast(localLabel("已保留当前会话中的草稿"));
        restore=null;
        clearPendingDraft(path);
      }
    }
    if(location.pathname!==path || spokenTurn || chatVoice)return;
    const index=quotes.findIndex(q=>q.path===path);
    if(index<0)return;
    const q=quotes[index];
    protectEditorScale(el);
    if(q.image){
      if(q.uploading || document.hidden || restore?.path===path || draftReadyPath!==path ||
         active || busy || voiceActive || reconnectRequired)return;
      if(q.files){
        const client=port;
        q.uploading=true;
        const result=pasteImages(el,q.files);
        q.files=null;
        if(typeof result?.then==="function"){
          const complete=accepted=>{
            if(port!==client || !quotes.includes(q))return;
            q.uploading=false;
            if(currentPath!==path || location.pathname!==path)return;
            if(accepted===true && el.isConnected && editor()===el)q.acceptedBy=el;
            schedule();
          };
          result.then(complete,()=>complete(false));
          return;
        }
        q.uploading=false;
        if(result===true)q.acceptedBy=el;
      }
    }
    // Preserve complete workspace references for any replacement editor.
    // Retrying the caption must never re-paste files.
    const text=q.acceptedBy===el?q.caption:q.text;
    // End an imported path with a word boundary. Otherwise the desktop
    // editor interprets the Android workspace variable as a skill search.
    const quoted=text && /(?:^|\n)\$SOL_WORKSPACE\/shared-[a-f0-9]{8}-[a-f0-9]{3}\/\d+-[^\n]+\S$/.test(text)
      ? text+" " : text;
    if(quoted && !window.codexAppendDraft?.(quoted,el))return;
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
      chatVoice=false;cancelSpoken();showVoiceOrb();post({type:"chat-voice-end",id:chatVoiceId});
    }
  });
  window.navigation?.addEventListener("currententrychange",()=>{
    if((chatVoice || chatSubmissions.length) && currentPath!==location.pathname)schedule();
    if(spokenTurn?.sent && spokenTurn.replies.has(location.pathname))checkSpokenIn(spokenTurn,16);
  });
  // The navigation marker wraps the entire transcript, including old turns.
  const userText="[data-user-message-bubble]";
  const answerText='[data-completed-response-item] [data-markdown-text-style="assistant-message"]';
  function lastSpokenUser(){
    const users=document.querySelectorAll(userText);
    return users[users.length-1];
  }
  const voiceRow=user=>user?.closest("[data-content-search-turn-key]") || user?.closest("[data-turn-key]");
  const voiceKey=row=>row?.dataset.contentSearchTurnKey || row?.dataset.turnKey;
  // Some Chat Completions providers never set the optional final_answer phase.
  // A completed item alone could still be a progress update. Observe only the
  // local desktop's turn lifecycle, and never read text from a window message.
  window.addEventListener("message",event=>{
    const turn=spokenTurn, msg=event.data;
    // Reject token deltas before reading the WebView origin or touching DOM.
    if(!turn?.sent || msg?.type!=="mcp-notification" || msg.hostId!=="local")return;
    const item=msg.method==="item/started" || msg.method==="item/completed";
    if(!item && msg.method!=="turn/started" && msg.method!=="turn/completed")return;
    if(event.source!==window || event.origin!==location.origin)return;
    if(item)return observeSpokenItem(turn,msg.params);
    const {threadId,turn:rpc}=msg.params||{};
    if(typeof threadId!=="string" || !/^[A-Za-z0-9_-]{1,160}$/.test(threadId) ||
       typeof rpc?.id!=="string" || !rpc.id || rpc.id.length>256)return;
    const path="/thread/"+threadId;
    if(turn.path!=="/" && turn.path!==path)return;
    const observed=turn.replies.get(path);
    if(msg.method==="turn/started"){
      if(!observed && turn.replies.size<16){
        turn.replies.set(path,{id:rpc.id});
        if(path===location.pathname)checkSpokenIn(turn,48);
      }
    }else if(observed?.id===rpc.id && observed.ended==null){
      observed.ended=now();
      observed.success=rpc.status==="completed";
      observed.interrupted=rpc.status==="interrupted";
      // Yield to the renderer first. The callback only rechecks the visible
      // turn, never reads the reply from the notification or clicks Send.
      if(path===location.pathname)checkSpokenIn(turn,16);
    }
  });
  // The desktop creates a local UUID before app-server assigns a thread.
  // Keep Android on the original route until the real thread is available.
  const temporaryThread=()=>
    /^\/thread\/client-new-thread(?:%3A|:)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(location.pathname);
  const creatingSpokenThread=()=>spokenTurn?.sent && spokenTurn.path==="/" && temporaryThread();
  const stopFallback=/^(停止|Stop|中止|Detener|Arrêter|Stopp)(?:\b|$)/i;
  const endCallFallback=/^(Stop voice chat|End voice chat|停止语音(?:聊天|对话)?|停止語音(?:聊天|對話)?|音声チャットを停止)$/i;
  const isEndCallAria=label=>{
    const text=(label||"").trim();
    if(!text)return false;
    return !!(i18n()?.isEndCallLabel?.(text) || endCallFallback.test(text));
  };
  const isStopAria=label=>{
    const text=(label||"").trim();
    if(!text || isEndCallAria(text))return false;
    return !!(i18n()?.isStopLabel?.(text) || stopFallback.test(text));
  };
  const isSendAria=label=>{
    const text=(label||"").trim();
    if(!text)return false;
    return !!(i18n()?.isSendLabel?.(text) || /^(发送|提交|Send|Envoyer|Enviar|送信|전송|Senden|Invia|Отправить)/i.test(text));
  };
  function nativeStop(button){
    if(!button)return false;
    const label=button.ariaLabel||button.getAttribute?.("aria-label")||"";
    return button.dataset?.testid==="stop-button" || isStopAria(label) || isEndCallAria(label);
  }
  const spokenIds=new Set();
  const generatingReply=()=>!!current && [...current.querySelectorAll('button[aria-label],[data-testid="stop-button"]')].some(b=>{
    if(b===voiceBtn || b===chatBtn || !visible(b))return false;
    if(b.dataset.testid==="stop-button")return true;
    const aria=b.ariaLabel||b.getAttribute?.("aria-label")||"";
    if(isEndCallAria(aria))return official?.path!==location.pathname;
    return isStopAria(aria);
  });
  // A follow-up belongs only to the user bubble which opened this voice turn.
  // Never replay an ambiguous request, edit a draft, or start a new turn here.
  function finishCorrection(turn,job,accepted){
    if(turn!==spokenTurn || turn.inflight!==job)return;
    clearTimeout(job.timer);turn.inflight=null;
    if(!accepted || job.halt)cancelSpoken();
    post({type:"chat-voice-steered",id:turn.id,path:location.pathname,accepted,halt:job.halt});
    if(accepted && !job.halt && editor() && !plainText(editor()))flushCorrection(turn);
  }
  function flushCorrection(turn){
    if(turn!==spokenTurn || !turn.corrections.length || turn.inflight)return;
    const path=location.pathname, reply=turn.replies.get(path);
    const job=turn.corrections[0];
    if(document.hidden || !chatVoice || active || voiceActive || reconnectRequired ||
       now()-job.at>4000 || reply?.ended!=null)return finishSpoken(turn);
    if(!turn.sent || !turn.seen || !reply || path!==turn.path || path==="/")return;
    const user=lastSpokenUser();
    if(!visible(user) || voiceKey(voiceRow(user))!==reply.id)return;
    const el=editor();
    if(!visible(el) || composingEditor || plainText(el) || hasAttachments(el) ||
       overlay(blockers) || restore || quotes.some(q=>q.path===path))return finishSpoken(turn);
    const stops=[...current.querySelectorAll('button[aria-label],[data-testid="stop-button"]')].filter(b=>{
      const label=b.ariaLabel||b.getAttribute("aria-label")||"";
      return b!==voiceBtn && b!==chatBtn && visible(b) && !b.disabled &&
        b.getAttribute("aria-disabled")!=="true" && !isEndCallAria(label) &&
        (b.dataset.testid==="stop-button" || isStopAria(label));
    });
    if(stops.length!==1)return;
    turn.corrections.shift();
    turn.inflight=job;
    job.target=reply.id;
    job.timer=setTimeout(()=>finishCorrection(turn,job,false),8000);
    if(job.halt){
      job.dispatched=true;
      stops[0].click();
      return;
    }
    const mode=el.getAttribute("inputmode");
    try{
      el.setAttribute("inputmode","none");
      protectEditorScale(el);
      el.focus({preventScroll:true});
      if(!window.codexAppendDraft?.(job.text,el) || document.activeElement!==el ||
         plainText(el).trim()!==job.text || !chatVoice || active || voiceActive ||
         document.hidden || location.pathname!==path || editor()!==el ||
         spokenTurn!==turn || turn.inflight!==job || reply.ended!=null ||
         hasAttachments(el) || composingEditor || overlay(blockers))
        return finishCorrection(turn,job,false);
      // The renderer owns the running conversation and its follow-up policy.
      // Invoke its explicit steering action once. Never press generic Send on failure.
      job.dispatched=true;turn.steered=true;
      voiceCommand("composer.steer");
    }catch{finishCorrection(turn,job,false)}
    finally{
      const release=()=>{
        if(!turn.manualFocus && document.activeElement===el && !composingEditor && !plainText(el))el.blur();
      };
      release();
      if(mode===null)el.removeAttribute("inputmode");else el.setAttribute("inputmode",mode);
      if(document.activeElement===el)requestAnimationFrame(release);
    }
  }
  function correctSpoken(msg){
    const turn=spokenTurn;
    if(!turn || turn.id!==msg.id || !chatVoice || !turn.sent ||
       typeof msg.request!=="string" || !/^[a-f0-9-]{36}$/.test(msg.request) ||
       spokenIds.has(msg.request))return;
    if(msg.path!==turn.path || typeof msg.text!=="string" || !msg.text.trim() ||
       msg.text.length>4096 || document.hidden)return finishSpoken(turn);
    if(turn.inflight?.halt || turn.corrections[0]?.halt)return;
    spokenIds.add(msg.request);
    if(spokenIds.size>256)spokenIds.delete(spokenIds.values().next().value);
    if(msg.halt===true){
      turn.corrections.length=0;
      clearTimeout(turn.inflight?.timer);turn.inflight=null;
    }
    if(turn.corrections.length>=4)return finishSpoken(turn);
    turn.corrections.push({id:msg.request,text:msg.text.trim(),at:now(),halt:msg.halt===true});
    flushCorrection(turn);
    if(turn.corrections.length)checkSpokenIn(turn,80);
  }
  function observeSpokenItem(turn,params){
    const {item,threadId,turnId}=params||{};
    if(item?.type!=="userMessage" || typeof item.id!=="string" || !item.id ||
       item.id.length>256 || typeof threadId!=="string" || typeof turnId!=="string" ||
       "/thread/"+threadId!==location.pathname || turn.receipts.has(item.id))return;
    if(turn.receipts.size>=256)return finishSpoken(turn);
    turn.receipts.add(item.id);
    const job=turn.inflight;
    if(!job?.dispatched || job.halt || job.target!==turnId || turn.path!==location.pathname ||
       !Array.isArray(item.content) || item.content.length!==1 || item.content[0]?.type!=="text" ||
       typeof item.content[0].text!=="string" || item.content[0].text.trim()!==job.text)return;
    finishCorrection(turn,job,!document.hidden && chatVoice);
  }
  // One pending check per spoken turn. A synchronous completion during the
  // Send click must not be pushed back by the initial fallback timer.
  function checkSpokenIn(turn,delay){
    if(turn!==spokenTurn || !turn.sent)return;
    const due=now()+delay;
    if(turn.checkAt!=null && turn.checkAt<=due)return;
    clearTimeout(voiceTimer);
    turn.checkAt=due;
    voiceTimer=setTimeout(()=>{
      if(turn!==spokenTurn)return;
      turn.checkAt=null;
      voiceTimer=0;
      monitorSpoken(turn);
    },delay);
  }
  function cancelSpoken(){
    clearTimeout(spokenTurn?.inflight?.timer);
    clearTimeout(voiceTimer);voiceTimer=0;spokenTurn=null;
  }
  function finishSpoken(turn,text=""){
    if(turn!==spokenTurn)return;
    cancelSpoken();
    post({type:"chat-voice-result",id:turn.id,path:location.pathname,text});
    schedule();
    maybeApplyPendingSystemLocale();
  }
  function monitorSpoken(turn) {
    if(turn!==spokenTurn)return;
    // The first reply may open a thread without a layout change. Android must
    // observe chat-path on this port before it accepts the binding or result.
    if(currentPath!==location.pathname)sync();
    const {pathname:path}=location;
    if(creatingSpokenThread() && now()-turn.at<12000 && !document.hidden && !active && !voiceActive){
      if(turn.corrections.length)flushCorrection(turn);
      if(turn!==spokenTurn)return;
      return checkSpokenIn(turn,200);
    }
    if(document.hidden || now()-turn.at>180000 || active || voiceActive ||
       (path!==turn.path && !(turn.path==="/" && path===draftPath() && path!=="/")))
      return finishSpoken(turn);
    const reply=turn.replies.get(path);
    if(reply?.interrupted && turn.inflight?.halt)return finishCorrection(turn,turn.inflight,true);
    if(reply?.ended!=null && (!reply.success || now()-reply.ended>10000))return finishSpoken(turn);
    const user=lastSpokenUser();
    const row=voiceRow(user), key=voiceKey(row);
    // An optimistic row may disappear, receive a server key, or remount when
    // history is virtualized. Node identity is not a durable turn identifier.
    // Ignore the previous row even if the user speaks the same prompt again.
    const previous=user===turn.previous || (key && key===turn.previousKey);
    const visibleUser=!previous && visible(user);
    if(visibleUser && (user.textContent.trim()===turn.text ||
       (turn.seen && reply && key===reply.id && turn.steered))) {
      turn.seen=true;
      if(turn.path!==path){turn.path=path;post({type:"chat-voice-bound",id:turn.id,path})}
      flushCorrection(turn);
      if(turn!==spokenTurn)return;
      // Once the server acknowledged this turn, no item can be read
      // aloud until turn/completed. Periodically check the user and route,
      // but avoid walking the growing response tree on each stream tick.
      if(reply && reply.ended==null)return checkSpokenIn(turn,turn.corrections.length?120:1100);
      const answers=row?.querySelectorAll(answerText);
      let answer;
      for(let i=(answers?.length||0)-1;i>=0;i--){
        const el=answers[i],item=el.closest("[data-completed-response-item]")?.dataset;
        if(!item || path!=="/thread/"+item.responseUpdateThread ||
           (reply && item.responseUpdateTurn!==reply.id))continue;
        if(!(user.compareDocumentPosition(el)&Node.DOCUMENT_POSITION_FOLLOWING) || !visible(el))continue;
        // A later visible progress item rules out reading an earlier item
        // of this turn while its final renderer is still being installed.
        if(item.finalResponse!=="false" && (reply?.success || item.finalResponse==="true" || item.finalResponse===""))
          answer=el;
        break;
      }
      // A stop control can vanish before the final DOM commit. Never
      // credit time spent generating, steering or waiting for the item as
      // time the answer was stable, even if the old text didn't change.
      const readable=answer && !turn.inflight && !turn.corrections.length && !generatingReply();
      const value=readable?answer.textContent?.trim()||"":"";
      if(value!==turn.value || answer!==turn.answer || reply!==turn.settling){
        turn.value=value;turn.answer=answer;turn.settling=reply;turn.changed=now();
      }
      if(value){
        const remaining=(reply?.success?251:1201)-(now()-turn.changed);
        if(remaining>0)return checkSpokenIn(turn,Math.min(350,Math.ceil(remaining)));
        const omit="button,pre,script,style,[aria-hidden=true]";
        if(!answer.querySelector(omit))return finishSpoken(turn,value.slice(0,3500));
        const copy=answer.cloneNode(true);
        copy.querySelectorAll(omit).forEach(el=>el.remove());
        return finishSpoken(turn,(copy.textContent.trim()||localLabel("请查看对话中的代码")).slice(0,3500));
      }
    }else if((turn.seen && visibleUser) ||
             (!turn.seen && !reply && now()-turn.at>12000))return finishSpoken(turn);
    const settling=reply?.success && now()-reply.ended<800;
    checkSpokenIn(turn,settling?80:turn.corrections.length?120:350);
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
    if(reconnectRequired || !chatVoice || active || voiceActive || spokenTurn || typeof msg.text!=="string" || !msg.text.trim() ||
       msg.path!==path || path!==draftPath() ||
       !visible(el) || document.hidden || composingEditor || busy || hasAttachments(el) ||
       plainText(el) || overlay(blockers) || restore || quotes.some(q=>q.path===path))return reject();
    const canSend=()=>[...current.querySelectorAll("[data-composer-trailing-controls] button")].find(b=>
      b!==send && b!==chatBtn && b!==voiceBtn && !b.disabled && b.getAttribute("aria-disabled")!=="true" && visible(b) &&
      !isStopAria(b.ariaLabel||b.getAttribute?.("aria-label")||"") && !isEndCallAria(b.ariaLabel||b.getAttribute?.("aria-label")||"") &&
      isSendAria(b.ariaLabel||b.getAttribute?.("aria-label")||""));
    if(generatingReply())return reject();
    // The desktop insertion command requires focus, but a voice turn must not
    // summon the keyboard, even when the send button mounts on a later frame.
    const mode=el.getAttribute("inputmode");
    let appended=false;
    try {
      el.setAttribute("inputmode","none");
      protectEditorScale(el);
      appended=window.codexAppendDraft?.(msg.text,el);
    } catch {
      // Preserve any partial draft and let Android finish this turn once.
    } finally {
      if(document.activeElement===el && !composingEditor)el.blur();
      if(mode===null)el.removeAttribute("inputmode");
      else el.setAttribute("inputmode",mode);
    }
    if(!appended)return reject();
    const previous=lastSpokenUser();
    const turn=spokenTurn={id:msg.id,path,text:msg.text.trim(),at:now(),replies:new Map(),corrections:[],receipts:new Set(),
      previous,previousKey:voiceKey(voiceRow(previous))};
    function sendOnce(){
      if(spokenTurn!==turn)return;
      if(reconnectRequired || !chatVoice || active || voiceActive || busy || document.hidden || path!==location.pathname ||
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
      // Desktop also refocuses on Send, after the draft insertion has
      // restored the editor's input mode. Don't let that click open the IME.
      const prior=el.getAttribute("inputmode");
      if(!turn.manualFocus)el.setAttribute("inputmode","none");
      try{button.click()}
      finally{
        if(!turn.manualFocus && document.activeElement===el && !composingEditor)el.blur();
        if(prior===null)el.removeAttribute("inputmode");else el.setAttribute("inputmode",prior);
      }
      checkSpokenIn(turn,250);
    }
    requestAnimationFrame(sendOnce);
  }

  function requestReconnect(event){
    event?.preventDefault();
    event?.stopImmediatePropagation();
    post({type:"reconnect-required"});
  }
  const switchToken=token=>typeof token==="string" && /^[a-zA-Z0-9_-]{1,128}$/.test(token);
  async function switchModel(msg,channel){
    const {token,slug,effort,path}=msg;
    if(!switchToken(token) || typeof slug!=="string" || !slug.trim() || typeof path!=="string")return;
    modelSwitch=msg;
    // A renderer import may finish after navigation or a second settings
    // change. Check the same request again at the actual point of mutation.
    const isCurrent=()=>modelSwitch===msg && port===channel && statePort===channel &&
      reconnectRequired && path===currentPath && path===location.pathname && path===draftPath() &&
      !document.hidden && visible(watchedEditor) && watchedEditor===editor() &&
      !busy && !pending && !chatSubmissions.length && !taskRunning && !generatingReply() &&
      !voiceActive && !chatVoice && !official && !spokenTurn && !composingEditor &&
      !root.hasAttribute("data-solnext-uploading") && !quotes.some(q=>q.uploading);
    let ok=false;
    try{
      // The composer stays mounted, including its existing text and attachments.
      if(isCurrent() && typeof globalThis.__codexApplyMobileModel==="function")
        ok=(await globalThis.__codexApplyMobileModel(slug,effort,path,isCurrent))===true && isCurrent();
    }catch{}
    if(modelSwitch===msg)modelSwitch=null;
    // Only Android can release the send gate, via its next state message.
    if(port===channel)post({type:"model-switched",token,slug,path,ok});
  }
  function reconnect(settings=false,token=null){
    const automatic=token!==null;
    const blocked=(reason,message)=>{
      if(automatic)return post({type:"reconnect-blocked",automatic:true,token,reason});
      if(settings)post({type:"reconnect-blocked"});
      toast(localLabel(message));
    };
    const el=editor(), path=draftPath();
    // A temporary desktop thread does not yet own a native draft key.
    if(location.pathname!==path || currentPath!==path || !el || !visible(el) ||
       (automatic && (document.hidden || el!==watchedEditor)))
      return blocked("not-ready","请等输入框加载完成再重新连接");
    if(composingEditor)return blocked("composing","请先确认输入法候选词");
    if(busy || (automatic && (pending || chatSubmissions.length)))
      return blocked("submitting","请先处理附件或等待任务提交完成");
    if(hasAttachments(el) || (automatic && quotes.some(q=>q.uploading)))
      return blocked("attachment","请先处理附件或等待任务提交完成");
    if((automatic && taskRunning) || generatingReply())
      return blocked("running","请先停止当前回复或等待完成");
    if(automatic){
      if(chatVoice || voiceActive || official || spokenTurn)return blocked("voice");
      if(hasDirtyDialog())return blocked("dialog");
      // A local checkpoint can set draftReadyPath before Android has replied.
      // Even after the reply, restore may be waiting for the next paint.
      if(draftReplyPath!==path || restore)return blocked("draft");
    }
    const draft=plainText(el);
    if(draft.length>24000)return blocked("long-draft","草稿过长，请先保存");
    modelSwitch=null;
    cancelCheckpoint();
    const rev=bumpDraftRev();
    if(!automatic)clearPendingDraft(path);
    post({type:"reconnect",path,draft,rev,...(automatic?{automatic:true,token}:{})});
  }
  function submit(){
    if(reconnectRequired)return requestReconnect();
    const el=editor();
    if(!active||!el||busy||action==="启动中"||action==="暂不能补充"||composingEditor===el||overlay())return;
    if(currentPath!==location.pathname || el!==watchedEditor || !visible(el)){schedule();return}
    if(!port){toast(localLabel("连接已断开，已保留草稿"));return}
    if(hasAttachments(el)){
      toast(localLabel("虚拟屏接收文字指令，附件请在对话中发送"));return;
    }
    const text=el.innerText.trim();
    if(!text){el.focus();return}
    if(text.length>12000){toast(localLabel("指令过长，请分段发送"));return}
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
      (el.querySelector(".icon-primary-action") || isSendAria(el.getAttribute("aria-label")||"") || isStopAria(el.getAttribute("aria-label")||"") ||
      /^(发送|Send|提交|补充|排队|停止|Stop|Queue|Steer)/i.test(el.getAttribute("aria-label")||"")));
    // Stop/end-call must remain owned by the renderer, even if a send button
    // was reused in place when generation began.
    const primary=nativeStop(regular)?null:regular;
    const previous=next.querySelector("[data-codex-phone-primary]");
    if(!active){
      if(typeof next.querySelectorAll==="function"){
        for(const hiddenBtn of next.querySelectorAll("[data-codex-phone-primary]")){
          hiddenBtn.removeAttribute("data-codex-phone-primary");
        }
      } else if(previous) {
        previous.removeAttribute("data-codex-phone-primary");
      }
    }else if(previous && previous!==primary){
      previous.removeAttribute("data-codex-phone-primary");
    }
    // One stable order. Observing our own changes must converge in a single pass.
    if(active && primary && previous!==primary)primary.setAttribute("data-codex-phone-primary","");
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
  // Live failures are rendered as standalone activity cards. On reload
  // the same errors can be system-error rows. Only match the final row's
  // renderer-owned aside, never quoted errors, markdown, or tool output.
  let recovery=null;
  const recoveryItem='[data-transcript-key^="system-error"]';
  const liveInterruption='[data-transcript-key^="activity-agent-activity-standalone:"]';
  const recoveryCard='aside.relative.isolate .text-pretty > span.wrap-anywhere';
  const interruptedMarker='span[data-codex-phone-interrupted]';
  const problemMarker='span[data-codex-phone-problem]';
  const problemKind=item=>item?.getAttribute("data-codex-phone-problem");
  function interruptedReply(item){
    if(item.hasAttribute("data-codex-phone-interrupted"))return true;
    if(problemKind(item))return false;
    // Older, unpatched spans can have a wrapped denial. Never treat one
    // as resumable on the strength of its transport prefix alone.
    const raw=item.textContent.trim();
    return /^(?:stream disconnected before completion\b|stream closed before response\.completed\b)/i.test(raw) &&
      !/\b(?:40[123]|429|unauthorized|forbidden|insufficient|permission|quota|cancelled|canceled|stopped|tool)\b|已停止|已取消|登录|授权|余额|额度|工具/i.test(raw);
  }
  function latestError(){
    if(!current || location.pathname!==draftPath() || location.pathname==="/")return null;
    const turns=current.closest("main")?.querySelectorAll?.("[data-turn-key]");
    const last=turns?.[turns.length-1];
    const rows=last?.querySelectorAll("[data-transcript-key]");
    const row=rows?.[rows.length-1];
    if(!row?.matches(recoveryItem) && !row?.matches(liveInterruption))return null;
    const item=row.querySelector(problemMarker) || row.querySelector(interruptedMarker) || row.querySelector(
      row.matches(recoveryItem)?recoveryCard:"[data-local-conversation-item-target-ids] "+recoveryCard);
    if(!visible(item))return null;
    if(problemKind(item) || interruptedReply(item) || /^(?:unexpected status \d{3}\b|request timed out\b|HTTP [45]\d\d\b|error\b|错误|请求失败|网络异常|连接失败)/i.test(item.textContent.trim()))return item;
    return null;
  }
  function latestInterruption(){
    const item=latestError();
    if(!item)return null;
    if(problemKind(item))return interruptedReply(item)?item:null;
    return interruptedReply(item) || /^(?:unexpected status (?:502|503|504|524)\b|request timed out\b)/i.test(item.textContent.trim())?item:null;
  }
  function mountRecovery(){
    const item=latestError(), path=location.pathname;
    const kind=problemKind(item);
    const http=item?.getAttribute("data-codex-phone-status");
    if(item && recovery?.item===item && recovery.path===path && recovery.button.isConnected &&
       recovery.kind===kind && recovery.http===http && recovery.recoverable===interruptedReply(item))return;
    if(recovery && recovery.button!==recovery.diagnostics)recovery.button.remove();
    recovery?.diagnostics.remove();
    recovery=null;
    if(!item)return;
    const button=document.createElement("button");
    button.type="button";
    button.textContent=localLabel("填写接续草稿");
    button.className="codex-phone-recovery";
    button.onclick=event=>{
      if(!event.isTrusted || document.hidden || recovery?.button!==button || !visible(button) ||
         path!==currentPath || path!==location.pathname || latestInterruption()!==item)return;
      const el=editor();
      if(!visible(el) || el!==watchedEditor || active || busy || taskRunning || chatVoice ||
         voiceActive || official || spokenTurn || generatingReply() || pending || overlay(blockers))
        return toast(localLabel("请先停止当前回复或等待完成"));
      if(composingEditor)return toast(localLabel("请先确认输入法候选词"));
      if(hasAttachments(el))return toast(localLabel("请先处理输入框中的附件"));
      if(!emptyEditor(el) || plainText(el) || restore || quotes.some(q=>q.path===path))
        return toast(localLabel("已保留当前会话中的草稿"));
      // A new, visible draft only. Never replay the failed request, copy its
      // contents or trigger a model call without an ordinary send gesture.
      protectEditorScale(el);
      if(window.codexAppendDraft?.(localLabel("继续核对上一次的执行结果，只做未完成的部分。"),el))checkpoint();
    };
    const diagnostics=document.createElement("button");
    diagnostics.type="button";
    diagnostics.className="codex-phone-recovery";
    diagnostics.textContent=localLabel("诊断日志");
    diagnostics.onclick=event=>{
      if(!event.isTrusted || document.hidden || !visible(diagnostics) || path!==location.pathname ||
         path!==currentPath || recovery?.diagnostics!==diagnostics || latestError()!==item)return;
      post({type:"open",page:"diagnostics"});
    };
    // Do not send DOM strings, conversation IDs, routes or provider bodies.
    const error=kind?"":item.textContent.trim().slice(0,100);
    const status=/^[45]\d{2}$/.test(http)?Number(http):Number(/^(?:unexpected status|HTTP) ([45][0-9]{2})\b/i.exec(error)?.[1])||0;
    const code=status?"chat_http":kind==="timeout"?"chat_timeout":interruptedReply(item)?"chat_interrupted":
      /^request timed out/i.test(error)?"chat_timeout":"chat_error";
    post({type:"chat-diagnostic",code,status});
    const recoverable=latestInterruption()===item;
    // A denied request needs a model check, never a replay. Open the existing
    // native settings only for a trusted tap on the latest, unchanged card.
    const configure=!recoverable && ["auth","access","forbidden","model","quota"].includes(kind);
    if(configure){
      button.textContent=localLabel("模型设置");
      button.onclick=event=>{
        if(!event.isTrusted || document.hidden || recovery?.button!==button || !visible(button) ||
           path!==currentPath || path!==location.pathname || latestError()!==item ||
           problemKind(item)!==kind || item.getAttribute("data-codex-phone-status")!==http)return;
        post({type:"open",page:"models"});
      };
    }
    if(recoverable || configure)item.parentElement.append(button);
    item.parentElement.append(diagnostics);
    recovery={item,path,kind,http,recoverable:interruptedReply(item),button:recoverable || configure?button:diagnostics,diagnostics};
  }
  function sync(mount=true) {
    if(!port||!document.body)return;
    if(currentPath!==location.pathname) {
      mount=true;
      cancelCheckpoint();
      for(const quote of quotes)quote.acceptedBy=null;
      currentPath=location.pathname;
      modelSwitch=null;
      restore=null;lastDraft=null;draftReadyPath=draftReplyPath=null;
      const nextPath=draftPath();
      for(const sent of [...chatSubmissions]){
        if(sent.path!=="/" || sent.thread){
          forgetSubmission(sent);
        }else if(nextPath==="/"){
          if(!temporaryThread() || sent.temporary)forgetSubmission(sent);
          else sent.temporary=location.pathname;
        }else{
          sent.thread=nextPath;
          finishHomeSubmission(sent);
        }
      }
      if(!creatingSpokenThread()){
        post({type:"chat-path",path:location.pathname});
        if(nextPath===location.pathname)post({type:"path-change",path:nextPath});
      }
      followEditor(null);
      if(active&&!busy){active=false;reflect();post({type:"mode",task:false})}
    }
    // Keyboard, ResizeObserver and scroll frames only need geometry. A width
    // breakpoint or a replaced editor can change which composer is visible.
    if(mount || mountedWidth!==innerWidth || (current && (!current.isConnected || !watchedEditor?.isConnected))){
      mountedWidth=innerWidth;
      layoutLayers=null;
      observeTitlebarWidth();
      mountSidebar();
      mountProfileMenu();
      mountControls();
      mountRecovery();
      syncHomeHeroWirelessNote();
      mountHomeCommunity();
      mountOffers();
      renderDownloadCount();
      if(pendingSystemLocale?.posted)maybeApplyPendingSystemLocale();
      mount=true;
    }else if(recoveryDirty){
      // Virtualized transcript rows can change the last recoverable error.
      // Leave the live composer, title bar and sidebar alone during scroll.
      mountRecovery();
    }
    recoveryDirty=false;
    const dark=root.dataset.theme==="dark" || (!root.dataset.theme && matchMedia("(prefers-color-scheme:dark)").matches);
    // Preview only requests a rectangle. It must never enable task controls,
    // intercept the renderer's Enter key, or change where a draft is sent.
    const watch=active||preview||desktop?current:null;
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
    if(active||preview||desktop)requestSync();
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
    if(port && busy){pending=null;busy=false;toast(localLabel("连接已恢复，请先核对当前任务进度"))}
    endOfficial();cancelSpoken();chatVoice=false;showVoiceOrb();
    clearPendingSystemLocale();clearTimeout(prefRetryTimer);prefRetryTimer=0;
    port?.close();
    removeOffer("home");
    removeOffer("sidebar");
    removeHomeCommunity();
    downloadSnapshot=null;
    downloadRow?.el.remove();
    downloadRow=null;
    removeHomeHeroWirelessNote();
    homeHeadingTextObserver.disconnect();
    watchedHomeSource=null;
    modelOffer="";
    offerDismissed=false;
    lastReportedPrefKey="";
    // Defer sessionStorage draft restore until Android replies with authoritative
    // native draft state after "ready" (R3-P1-01).
    restore=null;
    lastDraft=null;
    forgetSubmission();
    seenChatReceipts.clear();
    retiredHomeRev=0;
    draftReadyPath=draftReplyPath=null;
    modelSwitch=statePort=null;
    incomingImages=null;
    // Android replays unacknowledged quotes for the new channel's owner.
    quotes.length=0;
    port=event.ports[0];lastLayout=null;
    reflectReplyAnimation(false);
    const attached=port;
    port.onmessage=e=>{
      if(attached!==port)return;
      let msg;
      try {msg=JSON.parse(e.data)}catch{return}
      if(!msg || typeof msg.type!=="string")return;
      if(msg.type==="community-counts"){
        const {downloads,updatedAt}=msg;
        if(!Number.isSafeInteger(updatedAt) || updatedAt<0 || updatedAt<(downloadSnapshot?.updatedAt??0) ||
            (downloads!==null && (!Number.isSafeInteger(downloads) || downloads<0)))return;
        downloadSnapshot={downloads,updatedAt};
        // No composer synchronization or outbound layout traffic for a count refresh.
        renderDownloadCount();
        return;
      }
      if(msg.type==="system-locale"){
        const locale=typeof msg.locale==="string"?msg.locale.trim():"";
        const rawPreferred=Array.isArray(msg.preferredLanguages)?msg.preferredLanguages:
          Array.isArray(msg.preferred)?msg.preferred:(locale?[locale]:[]);
        const preferredLanguages=rawPreferred.filter(x=>typeof x==="string" && x.trim()).map(x=>x.trim());
        const primary=locale||preferredLanguages[0]||"";
        if(!primary)return;
        if(!preferredLanguages.length)preferredLanguages.push(primary);
        clearPendingSystemLocale();
        const entry={
          port:attached,
          locale:primary,
          preferredLanguages,
          revision:msg.revision??0,
          reloadIfAuto:msg.reloadIfAuto===true,
          posted:false,
          deferredAcked:false,
          targetEffective:"",
          override:null,
          retryDelay:400,
          retryTimer:0,
          waitTimer:0,
        };
        pendingSystemLocale=entry;
        postPendingSystemLocale(entry);
        return;
      }
      if(msg.type==="refresh-chat-path"){
        // The renderer can replace the temporary route between the first bubble
        // and the first tool call. Only report this document's real, visible route.
        if(!document.hidden && !temporaryThread() && /^\/thread\/[A-Za-z0-9_-]{1,160}$/.test(location.pathname)){
          post({type:"chat-path",path:location.pathname});
        }
        return;
      }
      if(msg.type==="official-voice-open"){startOfficial(msg);return}
      if(msg.type==="official-voice-close"){if(official?.id===msg.id)endOfficial();return}
      if(msg.type==="desktop-action" && (desktop||msg.name==="desktop")){desktopAction(msg.name);return}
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
      if(msg.type==="model-switch"){switchModel(msg,attached);return}
      if(msg.type==="model-switch-cancel"){
        if(modelSwitch && modelSwitch.token===msg.token)modelSwitch=null;
        return;
      }
      if(msg.type==="reconnect"){
        if(msg.automatic===true){
          if(msg.settings===true && switchToken(msg.token)){
            // A native fallback supersedes a timed-out picker, even when the
            // current draft or attachments prevent rebuilding the WebView.
            modelSwitch=null;
            reconnect(true,msg.token);
          }
        }else reconnect(msg.settings===true);
        return;
      }
      if(msg.type==="restore" || msg.type==="draft-state"){
        const targetPath=typeof msg.path==="string"?msg.path:"";
        if(targetPath && location.pathname===targetPath && draftPath()===targetPath){
          const canonicalPath=draftPath();
          const incomingText=typeof msg.draft==="string"?msg.draft:(typeof msg.text==="string"?msg.text:"");
          const incomingRev=typeof msg.rev==="number" && Number.isSafeInteger(msg.rev) && msg.rev>0 ? msg.rev : 0;
          const incomingTruncated=msg.truncated===true;
          const nativePresent=msg.present!==false && !(canonicalPath==="/" && incomingRev>0 && incomingRev<=retiredHomeRev);
          observeDraftRev(incomingRev);
          draftReadyPath=draftReplyPath=canonicalPath;
          // A delayed ready/path-change reply can predate a local edit or
          // an empty checkpoint. Never reinsert text from that revision.
          if(lastDraft?.path===canonicalPath && lastDraft.rev>=incomingRev)return;
          const sessionDraft=loadPendingDraft(canonicalPath);
          const sessionRev=sessionDraft?.rev||0;
          const existingRev=(restore && restore.path===canonicalPath) ? (restore.rev||0) : 0;
          const localRev=Math.max(sessionRev, existingRev);
          if(!nativePresent){
            if(sessionDraft)restore=sessionDraft;
          }else if(incomingRev>0){
            if(incomingRev>localRev){
              if(!incomingTruncated){
                clearPendingDraft(canonicalPath);
                restore=incomingText ? {path:canonicalPath,draft:incomingText,rev:incomingRev} : null;
              }else{
                restore=null;
              }
            }else if(incomingRev===localRev){
              if(incomingTruncated){
                if(sessionDraft)restore=sessionDraft;
              }else{
                clearPendingDraft(canonicalPath);
                restore=incomingText ? {path:canonicalPath,draft:incomingText,rev:incomingRev} : null;
              }
            }else if(sessionDraft && sessionRev>=existingRev){
              restore=sessionDraft;
            }
          }else if(incomingText){
            if(!sessionDraft || !(sessionRev>0)){
              restore={path:canonicalPath,draft:incomingText,rev:0};
            }else{
              restore=sessionDraft;
            }
          }else if(sessionDraft){
            restore=sessionDraft;
          }
        }
      }else if(msg.type==="state"){
        reconnectRequired=msg.reconnectRequired===true;
        statePort=attached;
        if(!reconnectRequired || msg.running || msg.chatVoice || msg.voiceActive)modelSwitch=null;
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
        chatVoiceId=chatVoice?msg.chatVoiceId:"";
        if(entering && !composingEditor && document.activeElement===editor())document.activeElement?.blur();
        if(!chatVoice)cancelSpoken();
        showVoiceOrb(msg.chatPhase);
        active=!!msg.task;target=msg.target||"";taskRunning=!!msg.running;action=msg.action||"运行";reflect();
        maybeApplyPendingSystemLocale();
      }else if(msg.type==="resolved"&&pending?.id===msg.id){
        const task=pending;
        busy=false;pending=null;
        if(msg.accepted)clearIfUnchanged(task);
        else toast(localLabel("指令未确认，请先核对屏幕。草稿已保留"));
        reflect();
        maybeApplyPendingSystemLocale();
      }else if(msg.type==="chat-level"){
        if(chatVoice && orb?.renderer)orb.renderer.setAudioLevels(msg.levels);
        return;
      }else if(msg.type==="chat-voice-steer"){
        correctSpoken(msg);return;
      }else if(msg.type==="chat-voice-send"){
        sendSpoken(msg);return;
      }else if(msg.type==="quote-image"){
        receiveImagePart(msg);return;
      }else if(msg.type==="quote"){
        const path=msg.path || draftPath(), id=msg.id || "";
        if(id && received.get(id)===path){post({type:"quote-ack",id,path});return}
        if(id && quotes.some(q=>q.id===id))return;
        if(quotes.length>=64 || !msg.text)return;
        const files=takeImages(msg);
        active=msg.task===true;reflect();quotes.push({path,text:msg.text,id,files,image:!!files,caption:msg.caption});
      }
      schedule();
    };
    browserSurfaces.clear();
    window.solnextBrowser?.connect(forwardBrowser);
    root.setAttribute("data-phone-client","");
    if(!layoutInitialized){
      layoutInitialized=true;
      let restoreDesktop=false;
      try{restoreDesktop=window.localStorage?.getItem(desktopLayoutKey)==="1"}catch{}
      if(restoreDesktop)setDesktopLayout(true);
    }
    reflect();sync();syncSettings();
    const initialLang=typeof root.lang==="string"?root.lang.trim():"";
    const readyPayload={type:"ready",path:location.pathname,wide:desktop};
    if(initialLang)readyPayload.locale=initialLang;
    post(readyPayload);
    syncLanguagePreference();
  },true);
  window.addEventListener("keydown",event=>{
    if(event.isTrusted)composerEnter=null;
    if(spokenTurn && event.isTrusted && (event.key==="Tab" || watchedEditor?.contains(event.target)))
      spokenTurn.manualFocus=true;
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
    if(event.isTrusted)composerEnter=event;
    if(event.shiftKey)return;
    if(commitEcho(event) || (event.isTrusted && event.repeat && !event.metaKey && !event.ctrlKey && !event.altKey)){
      event.preventDefault();event.stopImmediatePropagation();return;
    }
    if(reconnectRequired && current?.contains(event.target) && !overlay())return requestReconnect(event);
    if(!active){rememberSubmission(event);return}
    if(!current?.contains(event.target) || overlay())return;
    event.preventDefault();event.stopImmediatePropagation();
    if(event.isTrusted&&!event.repeat)submit();
  },true);
  // Some Android keyboards only request a paragraph, others issue both events.
  // Keep the same IME guard and receipt handling as a physical Enter. The
  // actual chat command belongs to the renderer's configured keymap.
  window.addEventListener("beforeinput",event=>{
    if(!event.isTrusted || event.defaultPrevented || !event.cancelable ||
       !watchedEditor?.contains(event.target))return;
    const key=composerEnter;
    composerEnter=null;
    if(event.inputType!=="insertParagraph" && event.inputType!=="insertLineBreak" &&
       !(event.inputType==="insertText" && event.data==="\n"))return;
    if(composingEditor || event.isComposing){
      event.stopImmediatePropagation();
      return;
    }
    const followsKey=key && watchedEditor.contains(key.target) &&
      event.timeStamp>=key.timeStamp && event.timeStamp-key.timeStamp<100;
    if(commitEcho(event) || (followsKey && (key.defaultPrevented || key.repeat))){
      event.preventDefault();event.stopImmediatePropagation();return;
    }
    // If a modified key was not bound by the editor, let Android insert
    // its newline. It must not become a second, unmodified Enter command.
    if(followsKey && (key.shiftKey || key.altKey || key.ctrlKey || key.metaKey)){
      event.stopImmediatePropagation();return;
    }
    if(reconnectRequired && current?.contains(event.target) && !overlay())return requestReconnect(event);
    if(!active){
      if(!followsKey)rememberSubmission(event);
      return;
    }
    if(!current?.contains(event.target) || overlay())return;
    event.preventDefault();event.stopImmediatePropagation();
    if(!followsKey)submit();
  },true);
  window.addEventListener("click",event=>{
    routePet(event);
    const link=event.target.closest?.('a[href]');
    if(port&&link&&event.isTrusted&&!link.hasAttribute("download")&&!event.defaultPrevented&&link.protocol==="https:"&&link.origin!==location.origin){
      event.preventDefault();event.stopImmediatePropagation();
      window.solnextBrowser?.follow?.(link.href);
      return;
    }
    const btn=event.target.closest?.("button");
    if(nativeStop(btn))return;
    if((reconnectRequired || !active) && current?.contains(event.target)){
      const label=btn?.ariaLabel||btn?.getAttribute?.("aria-label")||"";
      if(btn &&
          (btn===send || btn.type==="submit" && btn.hasAttribute("type") ||
           isSendAria(label) || btn.querySelector?.(".icon-primary-action") || /^(补充|排队|Queue|Steer)/i.test(label))){
        if(reconnectRequired)return requestReconnect(event);
        rememberSubmission(event);
      }
    }
    if(!active||!current?.contains(event.target))return;
    if(event.target.closest("[data-codex-phone-primary]")){
      event.preventDefault();event.stopImmediatePropagation();
      if(event.isTrusted)submit();
    }
  },true);
  window.addEventListener("submit",event=>{
    if(!current || nativeStop(event.submitter) || (!current.contains(event.target)&&!event.target.contains(current)))return;
    if(reconnectRequired)return requestReconnect(event);
    if(!active){rememberSubmission(event);return}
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
  const controls=[composerSelector,editorSelector,"[data-composer-leading-controls]","[data-composer-trailing-controls]",contextSection,titlebar,"#app-shell-sidebar","[data-app-action-sidebar-scroll]","[data-sidebar-destination]","[data-phone-shortcuts]","[data-solnext-home-guide]","[data-solnext-home-hero]",'[data-feature="game-source"]','[data-feature="game-source"] .heading-xl','[data-feature="game-surface"]','[data-testid="home-icon"]',"[data-phone-model-offer]",homeFeedComposer,"[data-phone-home-community]","[data-phone-wireless-note]","[data-phone-home-wireless-note]",profileMenu,menuKey].join(",");
  const homeHeadingTarget='[data-solnext-home-guide],[data-solnext-home-hero],[data-feature="game-source"]';
  const recoveryNodes=[interruptedMarker,problemMarker,"[data-turn-key]","[data-transcript-key]","aside.relative.isolate"].join(",");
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
  function isHomeHeadingMutation(change){
    if(!port || location.pathname!=="/" || active || preview || busy || taskRunning)return false;
    const t=change.target;
    const el=t?.nodeType===3?t.parentElement:t;
    return !!(el && typeof el.closest==="function" && el.closest(homeHeadingTarget));
  }
  new MutationObserver(changes=>{
    if(pendingSystemLocale?.posted)maybeApplyPendingSystemLocale();
    if(changes.every(c=>textOnly(c)&&!isHomeHeadingMutation(c)))return;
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
    const needsLayers=active||preview||desktop||restore||quotes.length;
    const selector=needsLayers?watched:controls;
    // A dialog inside a turn can suspend preview or pending draft insertion.
    // System errors are separate from assistant markdown and user content.
    const ignored=needsLayers?streamedText:chatContent;
    for(const change of changes){
      if(textOnly(change)){
        if(isHomeHeadingMutation(change)){schedule();return}
        continue;
      }
      if(change.type==="attributes"){
        if(change.attributeName.startsWith("data-codex-phone-")){
          recoveryDirty=true;
          continue;
        }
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
        // Check the entire mutation batch for real controls and nested dialogs
        // even after a transcript change has requested a recovery refresh.
        if(n.matches(selector)||(n.childElementCount&&n.querySelector(selector))){schedule();return}
        if(!recoveryDirty && (n.matches(recoveryNodes)||(n.childElementCount&&n.querySelector(recoveryNodes))))
          recoveryDirty=true;
      }
    }
    if(recoveryDirty){
      if(restore||quotes.length)schedule();else requestSync();
    }
  }).observe(root,{subtree:true,childList:true,attributes:true,attributeFilter:["data-theme","data-visible-attachments","data-solnext-uploading","data-codex-drawer-open","data-codex-right-open","data-sol-dirty","data-codex-phone-problem","data-codex-phone-interrupted","data-codex-phone-status",...layerAttributes]});
  for(const name of ["popstate","pageshow","focus"])window.addEventListener(name,schedule,{passive:true});
  window.addEventListener("resize",()=>{
    if(desktop)syncDesktopViewport();
    mountedWidth!==innerWidth?schedule():measureSoon();
  },{passive:true});
  window.visualViewport?.addEventListener("resize",()=>{
    if(desktop)syncDesktopViewport();
    // Selecting a file from the mention popup can re-open the IME without
    // another focus/input event. Correct that late zoom only at the cap.
    if(desktop && originalViewport && !releaseEditorScale && !pinching &&
       window.visualViewport.scale>=4.9 && now()-lastPinch>900)
      protectEditorScale(document.activeElement);
    measureSoon();
  });
  window.visualViewport?.addEventListener("scroll",measureSoon,{passive:true});
  // The short home page scrolls its own container to reveal the composer.
  // Scrolling the transcript or inside the text editor cannot move the card.
  document.addEventListener("scroll",event=>{
    if((active || preview || desktop) && current && (event.target===document || event.target.contains?.(current)))measureSoon();
  },{capture:true,passive:true});
  document.addEventListener("visibilitychange",measureSoon);
  const editableInputSelector='[contenteditable="true"],textarea,input:not([type="checkbox"]):not([type="radio"]):not([type="button"]):not([type="submit"]):not([type="file"]):not([type="hidden"])';
  let lastComposerFocusAt=-Infinity;
  let lastComposerTypingAt=-Infinity;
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
  // A turn can replace its editor in the frame between a tap and Android
  // establishing the input connection. Repair only that completed tap, once.
  let focusGesture=0;
  function checkTappedComposer(owner,edit){
    const gesture=focusGesture,path=location.pathname;
    requestAnimationFrame(()=>{
      if(gesture!==focusGesture || document.hidden || location.pathname!==path ||
         !owner.isConnected || composingEditor || chatVoice || !port ||
         document.activeElement!==document.body || overlay())return;
      const next=owner.querySelector(editorSelector);
      if(!next || !visible(next) || next.getAttribute("inputmode")==="none" ||
         next.getAttribute("aria-disabled")==="true" ||
         (next!==edit && edit.isConnected))return;
      lastComposerFocusAt=-Infinity;
      next.focus({preventScroll:true});
      if(document.activeElement===next)notifyComposerFocus();
    });
  }
  // The desktop todo pill uses a lazy interactive Radix tooltip. Its pointer
  // handler ignores touch and its click handler closes the tooltip. Adapt a
  // completed touch tap to hover, keeping the original list, portal and state.
  const planSelector='span.cursor-interaction[data-state][tabindex="0"]';
  function planTrigger(target){
    const trigger=target.closest(planSelector);
    if(trigger?.querySelector(':scope > svg.text-chart-blue + span.whitespace-nowrap.tabular-nums'))return trigger;
    return null;
  }
  let planTap=null;
  document.addEventListener("pointercancel",event=>{
    if(event.pointerId===planTap?.id)planTap=null;
  },{capture:true,passive:true});
  document.addEventListener("mousedown",event=>{
    // Keep the focused composer and IME in place during the compatibility
    // mouse events following a touch. Never change real mouse/keyboard input.
    if(event.isTrusted && planTap?.trigger.contains(event.target))event.preventDefault();
  },true);
  document.addEventListener("pointerdown",event=>{
    if(!event.isTrusted)return;
    focusGesture++;
    const target=event.target;
    if(!target || typeof target.closest!=="function")return;
    planTap=null;
    const plan=planTrigger(target);
    if(plan){
      if(event.isPrimary!==false && event.pointerType==="touch" && event.button===0)
        planTap={trigger:plan,id:event.pointerId,open:plan.dataset.state!=="closed"};
      return;
    }
    if(target.closest('button,a,[role="button"],[data-composer-leading-controls],[data-composer-trailing-controls]'))return;
    const edit=target.closest(editableInputSelector);
    if(edit){
      if(spokenTurn && target.closest(editorSelector))spokenTurn.manualFocus=true;
      // After hiding the keyboard the same field can still be focused.
      // A second tap shows the IME without firing another focusin event.
      if(event.isPrimary!==false)protectEditorScale(target);
      // Android may grant focus to the host WebView on DOWN while the DOM
      // still points at the body. Bind the real editor before requesting IME.
      // Leave default hit-testing intact for caret placement and text selection.
      if(event.isPrimary!==false && event.pointerType==="touch" &&
         (edit===editor() || edit.matches?.('textarea[data-pending-input-initialized="true"]')) &&
         document.activeElement!==edit && visible(edit))edit.focus({preventScroll:true});
      notifyComposerFocus();
      return;
    }
    const owner=target.closest(composerSelector);
    const field=owner?.querySelector(editorSelector);
    if(field && visible(field)){
      if(spokenTurn)spokenTurn.manualFocus=true;
      if(event.isPrimary!==false)protectEditorScale(owner);
      // Empty padding is part of the composer hit area. Bind the text editor
      // before asking Android to show the keyboard, as for a direct text tap.
      if(event.isPrimary!==false && event.pointerType==="touch" && event.button===0 &&
         field===editor() && document.activeElement!==field && !composingEditor &&
         !target.closest('[contenteditable="false"],[data-composer-attachments],[tabindex]') &&
         field.getAttribute("aria-disabled")!=="true" && field.getAttribute("inputmode")!=="none")
        field.focus({preventScroll:true});
      notifyComposerFocus();
    }
  },{capture:true,passive:true});
  document.addEventListener("click",event=>{
    if(!event.isTrusted)return;
    const target=event.target;
    if(!target || typeof target.closest!=="function")return;
    const tap=planTap;
    planTap=null;
    const plan=planTrigger(target);
    if(plan){
      if(tap?.trigger===plan && !tap.open && event.detail>0){
        // Wait until native click-to-dismiss has finished. Reject stale
        // triggers if the plan or the active conversation changed meanwhile.
        requestAnimationFrame(()=>{
          if(!visible(plan) || plan.dataset.state!=="closed")return;
          const init={bubbles:true,pointerType:"mouse",clientX:event.clientX,clientY:event.clientY};
          plan.dispatchEvent(new PointerEvent("pointerout",init));
          plan.dispatchEvent(new PointerEvent("pointermove",init));
        });
      }
      return;
    }
    if(target.closest('button,a,[role="button"],[data-composer-leading-controls],[data-composer-trailing-controls]'))return;
    const edit=target.closest(editableInputSelector) || target.closest(composerSelector)?.querySelector(editorSelector);
    if(edit && visible(edit)){
      if(spokenTurn && edit.matches(editorSelector))spokenTurn.manualFocus=true;
      if(document.activeElement!==edit){
        lastComposerFocusAt=-Infinity;
        edit.focus({preventScroll:true});
      }
      notifyComposerFocus();
      if(event.detail>0 && event.button===0 && event.pointerType==="touch" &&
         edit.matches(editorSelector) && !chatVoice){
        const owner=edit.closest(composerSelector);
        if(owner)checkTappedComposer(owner,edit);
      }
    }
  },{capture:true,passive:true});
  // Desktop can restore focus on a later frame or on a replacement editor
  // when the new thread mounts. Only dismiss its empty, automatic focus.
  document.addEventListener("focus",event=>{
    const el=event.target;
    if(!chatVoice || !spokenTurn?.sent || spokenTurn.manualFocus || composingEditor ||
       (spokenTurn.path!==location.pathname && spokenTurn.path!=="/") ||
       el!==document.activeElement || !el?.matches?.(editorSelector) ||
       el.getAttribute("inputmode")==="none" || plainText(el))return;
    el.blur();
  },true);
  // Android restores the active editor on window focus, sometimes before
  // hit-testing a first touch in another frame. Only suppress the matching
  // focus restoration. Direct editor pointerdown and click still request IME.
  let restoredEditor=null;
  window.addEventListener("focus",event=>{
    if(event.target!==window)return;
    const active=document.activeElement;
    restoredEditor=active?.matches?.(editorSelector)?active:null;
    if(restoredEditor)requestAnimationFrame(()=>{restoredEditor=null});
  });
  document.addEventListener("focusin",event=>{
    const target=event.target;
    const restored=target===restoredEditor;
    restoredEditor=null;
    const owner=target?.closest?.(composerSelector);
    if(owner&&owner!==current)schedule();
    else if(owner)measureSoon();
    if(target && typeof target.closest==="function" && target.closest(editableInputSelector)){
      // Desktop restores editor focus on tab changes. Only explicit taps
      // should force the Android keyboard over the restored conversation.
      if(!restored && (!desktop || !owner)){
        protectEditorScale(target);
        notifyComposerFocus();
      }
    }
  });
  document.addEventListener("input",event=>{
    const target=event.target;
    if(event.isTrusted && target && typeof target.closest==="function" && target.closest(editableInputSelector)){
      if(!releaseEditorScale && window.visualViewport?.scale>=4.9)protectEditorScale(target);
      notifyComposerTyping();
    }
  },{capture:true,passive:true});
  document.addEventListener("DOMContentLoaded",schedule,{once:true});
})();
