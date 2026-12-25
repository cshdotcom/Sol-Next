// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const source=readFileSync(new URL("../android/phone.js",import.meta.url),"utf8");
const composerSelector="[data-codex-composer-root]";

// Exercise the shipped script through its private port. Frames and measured
// rectangles are explicit so the tests also catch redundant layout traffic.
function fixture(clock?:{setTimeout:Function,clearTimeout:Function,now:()=>number}){
  const events=()=>{
    const listeners=new Map<string,Function[]>();
    return {
      addEventListener(name:string,fn:Function){listeners.set(name,[...listeners.get(name)||[],fn])},
      emit(name:string,event:any={}){for(const fn of listeners.get(name)||[])fn(event)},
    };
  };
  const element=():any=>({
    ...events(),isConnected:true,nodeType:1,dataset:{},textContent:"",innerText:"",innerHTML:"",
    children:[],append(...nodes:any[]){this.children.push(...nodes)},
    prepend(node:any){node.parentElement=this;this.children.unshift(node)},
    remove(){
      this.isConnected=false;
      if(this.parentElement)this.parentElement.children=this.parentElement.children.filter((child:any)=>child!==this);
    },
    attributes:{},
    setAttribute(key:string,value:string){this.attributes[key]=value},
    removeAttribute(key:string){delete this.attributes[key]},
    getAttribute(key:string){return this.attributes[key]??null},
    toggleAttribute(){},insertAdjacentHTML(){},
    closest(){return null},contains(){return false},matches(){return false},hasAttribute(){return false},
    getClientRects(){return [{}]},querySelector(){return null},
  });
  const root=element(), editor=element(), composer=element(), header=element();
  const frame={left:12,right:388,top:600};
  const bar={bottom:56};
  const attrs=new Set<string>();
  root.dataset.theme="dark";
  root.matches=(s:string)=>[...attrs].some(a=>s.includes("["+a+"]"));
  root.toggleAttribute=(key:string,v:boolean)=>v?attrs.add(key):attrs.delete(key);
  composer.contains=(el:any)=>el===editor;
  composer.querySelector=(s:string)=>s.includes("contenteditable")?editor:null;
  composer.closest=(s:string)=>s==="main"?{querySelector:()=>header}:null;
  composer.getBoundingClientRect=()=>frame;
  header.getBoundingClientRect=()=>bar;
  editor.contains=(el:any)=>el===editor;
  const layer=element();
  const wrapper=element();
  wrapper.firstElementChild=layer;
  wrapper.hasAttribute=(name:string)=>name==="data-radix-popper-content-wrapper";
  let selector="";
  layer.matches=(s:string)=>!!selector&&s.split(",").includes(selector);
  const host=element(),search=element(),selected=element(),heading=element(),title=element();
  const rows:any[]=[];
  let mounted=false,settingsChange:Function|undefined, sidebar:any;
  host.querySelector=(s:string)=>s==='[data-settings-panel-slug][aria-current="page"]'?selected:
    s==='[class~="group/settings"] header h1'?title:null;
  search.closest=(s:string)=>s==="[data-app-shell-workspace]"?host:null;
  title.closest=(s:string)=>s==="header"?heading:null;
  heading.after=(row:any)=>{row.previousElementSibling=heading;rows.push(row)};
  const location={pathname:"/"};
  const heroRows:any[]=[];
  let guide:any,logo:any,homeFeed:any;
  const meta={content:"width=device-width, initial-scale=1.0"};
  const created:any[]=[];
  const document={
    ...events(),body:element(),documentElement:root,activeElement:editor,hidden:false,
    getElementById:(id:string)=>id==="app-shell-sidebar"?sidebar:mounted&&id==="settings-search"?search:null,
    createElement:()=>{const el=element();created.push(el);return el},querySelector:(s:string)=>s==='meta[name="viewport"]'?meta:s.endsWith("[data-solnext-home-guide]")?guide:
      s.endsWith('[data-testid="home-icon"][aria-hidden="true"]')?logo:
      s==="[data-home-feed-composer]"?homeFeed:null,
    querySelectorAll:(s:string)=>s===composerSelector?[composer]:!layer.matches(s)?[]:
      selector==="[data-radix-menu-content]"?[wrapper,layer]:[layer],
  };
  const viewport={...events(),width:400,height:800,offsetTop:0,offsetLeft:0};
  const frames:Function[]=[],messages:any[]=[];
  const deleted:string[]=[];
  editor.focus=()=>{document.activeElement=editor};
  editor.blur=()=>{};
  Object.assign(document,{
    createRange:()=>({selectNodeContents(){}}),
    execCommand(action:string){deleted.push(action);editor.innerText=editor.innerHTML="";return true},
  });
  const encodedLayouts:string[]=[],wire:string[]=[];
  const observed=new Set<any>();
  let resize:Function,mutation:Function,attributes:string[],forward:Function,changed:Function;
  const window:any={...events(),visualViewport:viewport,solnextBrowser:{connect(fn:Function){forward=fn}}};
  window.top=window;
  runInNewContext(source,{
    window,document,location,innerWidth:400,innerHeight:800,AbortController,Node:{DOCUMENT_POSITION_FOLLOWING:4},
    JSON:{parse:JSON.parse,stringify(value:any){
      const raw=JSON.stringify(value);
      if(value?.type==="layout")encodedLayouts.push(raw);
      return raw;
    }},
    getComputedStyle:()=>({visibility:"visible"}),clearTimeout,setTimeout,crypto,
    MessageEvent:class{constructor(type:string,options:object){Object.assign(this,{type},options)}},
    setInterval,clearInterval,
    ...(clock?{setTimeout:clock.setTimeout,clearTimeout:clock.clearTimeout,performance:{now:clock.now}}:{}),
    getSelection:()=>({removeAllRanges(){},addRange(){}}),
    requestAnimationFrame:(fn:Function)=>frames.push(fn),
    ResizeObserver:class{
      constructor(fn:Function){resize=fn}
      observe(el:any){observed.add(el)}
      disconnect(){observed.clear()}
    },
    MutationObserver:class{
      constructor(private fn:Function){}
      observe(el:any,options:any){
        if(el===editor)changed=this.fn;
        if(el===root){mutation=this.fn;attributes=options.attributeFilter}
        if(el===host){expect(options.attributeFilter).toContain("aria-current");settingsChange=this.fn}
      }
      disconnect(){if(this.fn===settingsChange)settingsChange=undefined}
    },
  });
  const port:any={postMessage(s:string){wire.push(s);messages.push(JSON.parse(s))},close(){}};
  window.emit("message",{data:"codex.mobile/1",source:null,ports:[port]});
  function flush(){
    for(const fn of frames.splice(0))fn();
    expect(frames).toHaveLength(0);
    return messages.filter(m=>m.type==="layout").at(-1);
  }
  function attribute(key:string,target=layer){
    expect(attributes).toContain(key);
    mutation([{type:"attributes",attributeName:key,target}]);
    return flush();
  }
  return {
    created,attrs,observed,composer,editor,header,bar,frames,frame,document,viewport,window,messages,flush,
    location,encodedLayouts,wire,deleted,
    receive:(msg:any)=>{port.onmessage({data:JSON.stringify(msg)});return flush()},
    mutate:(records:object[])=>mutation(records),editorChanged:()=>changed([]),
    restore(draft:string){
      port.onmessage({data:JSON.stringify({type:"restore",path:location.pathname,draft})});
      flush();
    },
    dialogInTurn(target:object,open:boolean){
      const role='[role="dialog"]';
      selector=open?role:"";
      const dialog={nodeType:1,matches:(s:string)=>s.split(",").includes(role)};
      mutation([{type:"childList",target,addedNodes:open?[dialog]:[],removedNodes:open?[]:[dialog]}]);
      return flush();
    },
    profile(label:string,keys="Alt+Super+P",icon="pet",sidebarOwner=true){
      const menu=element(),item=element(),hint=element(),trigger=element(),iconNode=element();
      const profileMenu='[role="menu"][aria-labelledby]';
      const shortcut='[data-menu-row-content] > span.ms-2.text-xs.text-codex-description';
      hint.textContent=keys;
      menu.getAttribute=(key:string)=>key==="aria-labelledby"?"account-profile":null;
      menu.querySelectorAll=(s:string)=>s===shortcut?[hint]:[];
      trigger.closest=(s:string)=>sidebarOwner&&s.includes("#app-shell-sidebar")?sidebar:null;
      item.textContent=label+keys;
      item.closest=(s:string)=>s===profileMenu?menu:s==='[role="menuitem"]'?item:null;
      hint.closest=iconNode.closest=item.closest;
      item.querySelector=(s:string)=>s===shortcut?hint:
        (icon==="pet"&&s.includes("pet-egg-"))||(icon==="mini"&&s.includes("window-mini"))?iconNode:null;
      const byId=document.getElementById,all=document.querySelectorAll;
      document.getElementById=(id:string)=>id==="account-profile"?trigger:byId(id);
      document.querySelectorAll=(s:string)=>s===profileMenu?[menu]:all(s);
      menu.matches=(s:string)=>s.includes(profileMenu);
      mutation([{type:"childList",target:root,addedNodes:[menu],removedNodes:[]}]);
      flush();
      const forwarded:string[]=[];
      const send=async (message:any)=>{forwarded.push(message.type)};
      window.electronBridge={sendMessageFromView:send};
      function tap(type="avatar-overlay-open",isTrusted=true,key="",repeat=false) {
        let stopped=false;
        const event={target:iconNode,key,repeat,eventPhase:1,isTrusted,
          preventDefault(){},stopImmediatePropagation(){stopped=true}};
        window.emit(key?"keydown":"click",event);
        // 26.1103 closes its menu and calls electronBridge during the React event.
        event.eventPhase=3;
        if(!stopped)void window.electronBridge.sendMessageFromView({type});
        event.eventPhase=0;
        return stopped;
      }
      return {tap,hint,item,forwarded,send};
    },
    heroRows:()=>heroRows.filter(row=>row.isConnected),
    homeFeedComposer(lang="zh-CN"){
      root.lang=lang;
      const feed=element();
      feed.append=(...nodes:any[])=>{for(const n of nodes){n.parentElement=feed;feed.children.push(n)}};
      homeFeed=feed;
      mutation([{type:"childList",addedNodes:[{nodeType:1,matches:(s:string)=>s.includes("data-home-feed-composer")}],
        removedNodes:[],target:root}]);
      flush();
      return feed;
    },
    home(lang="zh-CN"){
      root.lang=lang;
      const anchor=element();
      anchor.after=(row:any)=>{row.previousElementSibling=anchor;heroRows.push(row)};
      logo=anchor;
      guide=lang.startsWith("zh")?anchor:null;
      mutation([{type:"childList",addedNodes:[{nodeType:1,matches:(s:string)=>s.includes("data-solnext-home-guide")}],
        removedNodes:[],target:root}]);
      flush();
      return anchor;
    },
    replaceSidebar(){
      const scroller=element();
      scroller.contains=(el:any)=>scroller.children.includes(el);
      scroller.prepend=(el:any)=>{el.parentElement=scroller;scroller.children.unshift(el)};
      sidebar=element();
      sidebar.querySelector=(s:string)=>s==="[data-app-action-sidebar-scroll]"?scroller:null;
      window.emit("pageshow");
      flush();
      return scroller;
    },
    settings(slug:string|null){
      mounted=!!slug;
      host.isConnected=mounted;
      selected.dataset.settingsPanelSlug=slug;
      if(settingsChange)settingsChange([{type:"attributes",target:selected,attributeName:"aria-current"}]);
      else mutation([{type:"childList",addedNodes:[],removedNodes:[],target:root}]);
      flush();
      return rows.filter(row=>row.isConnected);
    },
    state:(s:any)=>{port.onmessage({data:JSON.stringify({type:"state",...s})});return flush()},
    resize:()=>{resize();return flush()},
    drawer:(name:string,on:boolean)=>{root.toggleAttribute(name,on);return attribute(name,root)},
    layer:(match:string,attr:string,state?:string)=>{
      selector=match;layer.dataset.state=state;return attribute(attr);
    },
    browser:(action:string,id:string,visible?:boolean)=>{
      forward({type:"browser",action,id,visible});return flush();
    },
  };
}

test("chat skips virtualized turns but observes preview dialogs and mixed attachment batches",()=>{
  const f=fixture();
  const doc=f.document,all=doc.querySelectorAll;
  let scans=0;
  doc.querySelectorAll=(s:string)=>{scans++;return all(s)};
  const subtree=(marker:string)=>({
    nodeType:1,childElementCount:5,
    matches:(s:string)=>s.split(",").includes(marker),
    closest(s:string){return this.matches(s)?this:null},
    querySelector(){scans++;return null},
  });
  const turn=subtree("[data-thread-user-message-navigation-content]");
  const text=subtree('[data-markdown-text-style="assistant-message"]');
  const part=subtree("span");
  const streamed={type:"childList",target:text,addedNodes:[part],removedNodes:[part]};
  const row={...streamed,target:turn};
  for(let i=0;i<500;i++)f.mutate([streamed,row]);
  f.mutate([{type:"childList",target:doc.body,addedNodes:[turn],removedNodes:[turn]}]);
  expect(scans).toBe(0);
  expect(f.frames).toHaveLength(0);
  f.mutate([row,{type:"childList",target:f.editor,addedNodes:[subtree("[data-composer-attachment-pill]")],removedNodes:[]}]);
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:""});
  expect(f.state({preview:true}).available).toBe(true);
  expect(f.dialogInTurn(turn,true).available).toBe(false);
  expect(f.dialogInTurn(turn,false).available).toBe(true);
  f.state({task:true});
  let prevented=false;
  f.window.emit("keydown",{target:f.editor,key:"Enter",isComposing:true,preventDefault(){prevented=true}});
  expect(prevented).toBe(false);
  expect(f.messages.some(m=>m.type==="send")).toBe(false);
});

test("IME candidate changes never serialize a draft or send a command on Enter",async()=>{
  const f=fixture();
  f.state({task:true});
  const editor=f.editor;
  editor.firstChild={nodeType:3,length:1};
  let walks=0;
  Object.defineProperty(editor,"textContent",{get:()=>{walks++;return "zhong"}});
  f.document.emit("compositionstart",{target:editor});
  for(let i=0;i<120;i++)f.editorChanged();
  let stopped=false;
  f.window.emit("keydown",{target:editor,key:"Enter",isTrusted:true,
    stopImmediatePropagation(){stopped=true},preventDefault(){throw Error("must not cancel IME")}});
  expect(stopped).toBe(true);
  expect(walks).toBe(0);
  expect(f.messages.some(m=>m.type==="checkpoint"||m.type==="send")).toBe(false);
  f.document.emit("compositionend",{target:editor});
  editor.innerText="中文";
  for(let i=0;i<60;i++)f.editorChanged();
  expect(walks).toBe(0);
  await new Promise(r=>setTimeout(r,190));
  expect(f.messages.filter(m=>m.type==="checkpoint").map(m=>m.draft)).toEqual(["中文"]);
  editor.firstChild={nodeType:1,nodeName:"P",firstChild:{nodeName:"BR"}};
  editor.innerText="";
  f.editorChanged();
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:""});
});

test("a pending draft waits for a dialog inside the transcript and restores once",()=>{
  const f=fixture();
  const turn={closest:(s:string)=>s.includes("[data-thread-user-message-navigation-content]")?{}:null};
  const appended:string[]=[];
  f.window.codexAppendDraft=(draft:string,editor:object)=>{
    expect(editor).toBe(f.editor);
    appended.push(draft);
    return true;
  };
  f.dialogInTurn(turn,true);
  f.restore("keep this draft");
  expect(appended).toEqual([]);
  f.dialogInTurn(turn,false);
  expect(appended).toEqual(["keep this draft"]);
  f.window.emit("pageshow");
  f.flush();
  expect(appended).toEqual(["keep this draft"]);
});

test("profile Show Pet and Mini keep their localized label and forward official avatar-overlay-open untouched",()=>{
  const f=fixture();
  f.editor.innerText="draft remains";
  f.replaceSidebar();
  const opened=()=>f.messages.filter(m=>m.type==="open").map(m=>m.page);
  for(const [label,keys,icon] of [
    ["显示智能伙伴","Alt+Super+P","pet"],["Show Pet","⌥⌘P","pet"],
    ["ペットを表示","Alt+Super+P",""],["Afficher Mini","Alt+Meta+P","mini"],
  ]){
    const p=f.profile(label,keys,icon);
    expect(p.hint.hidden).toBe(true);
    expect(p.item.textContent).toContain(label);
    expect(p.tap()).toBe(false);
    f.flush();
    expect(p.forwarded).toEqual(["avatar-overlay-open"]);
    expect(opened()).toEqual([]);
    expect(f.window.electronBridge.sendMessageFromView).toBe(p.send);
  }
  const p=f.profile("Show Pet","","pet");
  p.tap("avatar-overlay-open",true,"Enter");
  f.flush();
  expect(p.forwarded).toEqual(["avatar-overlay-open"]);
  expect(opened()).toEqual([]);
  expect(f.editor.innerText).toBe("draft remains");
  expect(f.messages.some(m=>m.type==="send"||m.type==="mode")).toBe(false);
});

test("profile adaptation rejects fabricated gestures, unrelated commands, plugins and stale ports",()=>{
  const f=fixture();
  f.replaceSidebar();
  const plugin=f.profile("Show Pet","Alt+Super+P","pet",false);
  expect(plugin.hint.hidden).toBeFalsy();
  plugin.tap();
  expect(plugin.forwarded).toEqual(["avatar-overlay-open"]);
  const settings=f.profile("Settings","Super+,","other");
  expect(settings.hint.hidden).toBeFalsy();
  settings.tap("open-settings");
  expect(settings.forwarded).toEqual(["open-settings"]);
  const p=f.profile("显示智能伙伴");
  p.tap("avatar-overlay-open",false);
  p.tap("avatar-overlay-open-state-request");
  f.window.electronBridge.sendMessageFromView({type:"avatar-overlay-open"});
  f.flush();
  expect(p.forwarded).toEqual(["avatar-overlay-open","avatar-overlay-open-state-request","avatar-overlay-open"]);
  p.tap();
  const sent:any[]=[];
  f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[
    {postMessage:(raw:string)=>sent.push(JSON.parse(raw)),close(){}},
  ]});
  f.flush();
  expect([...f.messages,...sent].some(m=>m.type==="open")).toBe(false);
});

test("mobile settings open real destinations, stay unique and discard stale actions on navigation",()=>{
  const f=fixture();
  const open=()=>f.messages.filter(m=>m.type==="open").map(m=>m.page);
  const tap=(el:any,isTrusted=true)=>el.emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  expect(f.settings(null)).toHaveLength(0);
  const [general]=f.settings("general-settings");
  expect(general.children.map((el:any)=>el.children[0].textContent)).toEqual(["模型设置","权限与设备"]);
  expect(general.children[1].children[0].children[0].textContent).toBe("含悬浮窗");
  expect(f.settings("general-settings")).toEqual([general]);
  tap(general.children[0],false);
  expect(open()).toEqual([]);
  general.children.forEach((el:any)=>tap(el));
  expect(open()).toEqual(["models","permissions"]);
  const [voice]=f.settings("voice");
  expect(voice.children.map((el:any)=>el.children[0].textContent)).toEqual(["语音模型","AI 接打电话"]);
  tap(general.children[1]);
  voice.children.forEach((el:any)=>tap(el));
  tap(f.settings("computer-use")[0].children[0]);
  tap(f.settings("agent")[0].children[0]);
  expect(open()).toEqual(["models","permissions","voice","calls","permissions","models"]);
  expect(f.settings("appearance")).toHaveLength(1);
  expect(f.settings("voice")).toHaveLength(1);
  expect(f.settings(null)).toHaveLength(0);
  expect(f.settings("general-settings")).toHaveLength(1);
});

test("appearance follows acknowledged account state without leaving the chat",()=>{
  const f=fixture();
  const tap=(el:any,isTrusted=true)=>el.emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  const replies=()=>f.messages.filter(m=>m.type==="replyAnimation");
  const [row]=f.settings("appearance");
  expect(row.children).toHaveLength(1);
  const [toggle]=row.children;
  expect(toggle.getAttribute("role")).toBe("switch");
  expect(toggle.getAttribute("aria-checked")).toBe("false");
  expect(toggle.children[0].textContent).toBe("逐字显示回复");
  tap(toggle,false);
  expect(replies()).toEqual([]);
  tap(toggle);
  expect(replies()).toEqual([{type:"replyAnimation",enabled:true}]);
  expect(f.window.__mobileReplyAnimation).toBe(false);
  f.state({replyAnimation:true});
  expect(toggle.getAttribute("aria-checked")).toBe("true");
  expect(f.window.__mobileReplyAnimation).toBe(true);
  f.state({replyAnimation:"false"});
  expect(f.window.__mobileReplyAnimation).toBe(true);
  tap(toggle);
  f.state({replyAnimation:false});
  expect(toggle.getAttribute("aria-checked")).toBe("false");
  f.settings("general-settings");
  tap(toggle);
  expect(replies()).toEqual([{type:"replyAnimation",enabled:true},{type:"replyAnimation",enabled:false}]);
  expect(f.messages.some(m=>m.type==="open")).toBe(false);
});

test("the shared sidebar keeps one set of phone actions through remounts without switching a draft",()=>{
  const f=fixture();
  const scroller=f.replaceSidebar();
  const first=scroller.children[0];
  const tap=(el:any,isTrusted=true)=>el.emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  f.editor.innerText="创建、学习和探索";
  f.window.emit("pageshow");
  f.flush();
  expect(scroller.children).toHaveLength(1);
  expect(first.children.map((el:any)=>el.dataset.phoneDestination)).toEqual([
    "desktop","commands","globe","system","floating","browser","calls","mydot","computer",
    "models","permissions","community","reconnect"
  ]);
  const action=(group:any,id:string)=>group.children.find((x:any)=>x.dataset.phoneDestination===id);
  expect(action(first,"calls").children[0].textContent).toBe("AI 接打电话");
  tap(action(first,"calls"),false);
  const second=f.replaceSidebar().children[0];
  tap(action(first,"calls"));
  tap(action(second,"calls"));
  tap(action(second,"mydot"));
  tap(action(second,"computer"));
  tap(second.children.find((x:any)=>x.dataset.phoneDestination==="community"));
  f.flush();
  expect(f.messages.filter(m=>["open","mode","send"].includes(m.type))).toEqual([{type:"open",page:"calls"},{type:"open",page:"mydot"},{type:"open",page:"computer"},{type:"open",page:"community"}]);
  expect(f.editor.innerText).toBe("创建、学习和探索");
});

test("desktop layout uses the same draft and restores the original viewport on exit",()=>{
  const f=fixture();
  const scroller=f.replaceSidebar();
  const meta=f.document.querySelector('meta[name="viewport"]');
  f.editor.innerText="原稿 draft";
  const click=(isTrusted=true)=>scroller.children[0].children.find((el:any)=>el.dataset.phoneDestination==="desktop")
    .emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  click(false);
  expect(meta.content).toBe("width=device-width, initial-scale=1.0");
  click(); f.flush();
  expect(meta.content).toContain("width=1180");
  expect(scroller.children).toHaveLength(1);
  expect(f.attrs.has("data-phone-wide")).toBe(true);
  f.receive({type:"desktop-action",name:"phone"});
  expect(meta.content).toBe("width=device-width, initial-scale=1.0");
  expect(f.attrs.has("data-phone-wide")).toBe(false);
  expect(f.messages.filter(m=>m.type==="desktop-layout").map(m=>m.wide)).toEqual([true,false]);
  expect(f.messages.some(m=>m.type==="send")).toBe(false);
  expect(f.editor.innerText).toBe("原稿 draft");
});

test("a verified offer shares only model settings navigation across home and sidebar and stays dismissible",()=>{
  const f=fixture();
  const anchor=f.home();
  const sidebar=f.replaceSidebar().children[0];
  const promo=()=>sidebar.children.filter((n:any)=>n.dataset.phoneModelOffer==="sidebar");
  const tap=(el:any,isTrusted=true)=>el.emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  const actions=()=>f.messages.filter(m=>["open","dismiss-model-offer","send","mode"].includes(m.type));
  f.editor.innerText="保持当前草稿";
  for(const invalid of [null,"","trial","ready","<plans>","constructor",{},123,true]){
    f.state({modelOffer:invalid});
    expect(f.heroRows()).toHaveLength(0);
    expect(promo()).toHaveLength(0);
  }
  f.state({modelOffer:"plans"});
  const [first]=f.heroRows();
  expect(first.previousElementSibling).toBe(anchor);
  expect(first.dataset.offerLabel).toBe("DeepSeek V4.1 Flash · 查看额度与优惠");
  expect(promo()).toHaveLength(1);
  f.state({modelOffer:"plans"});
  f.window.emit("pageshow");f.flush();
  expect(f.heroRows()).toEqual([first]);
  expect(promo()).toHaveLength(1);
  tap(first.children[0],false);
  tap(first.children[1],false);
  expect(actions()).toEqual([]);
  tap(first.children[0]);
  tap(promo()[0].children[0]);
  expect(actions()).toEqual([{type:"open",page:"models"},{type:"open",page:"models"}]);
  f.state({modelOffer:""});
  tap(first.children[0]);
  expect(actions()).toHaveLength(2);
  expect(f.heroRows()).toHaveLength(0);
  f.state({modelOffer:"plans"});
  expect(promo()[0].dataset.offerLabel).toEqual(f.heroRows()[0].dataset.offerLabel);
  const dismiss=promo()[0].children[1];
  tap(dismiss);tap(dismiss);
  f.state({modelOffer:"plans"});
  expect(f.heroRows()).toHaveLength(0);
  expect(promo()).toHaveLength(0);
  expect(actions()).toHaveLength(3);
  expect(actions().at(-1)).toEqual({type:"dismiss-model-offer"});
  expect(f.editor.innerText).toBe("保持当前草稿");
  tap(sidebar.children.find((n:any)=>n.dataset.phoneDestination==="models"));
  f.flush();
  expect(actions().at(-1)).toEqual({type:"open",page:"models"});
});

test("offers follow actual home anchors and hide on tasks, previews, browser panels and inactive states",()=>{
  const f=fixture();
  f.state({modelOffer:"plans"});
  expect(f.heroRows()).toHaveLength(0);
  f.home("en-US");
  expect(f.heroRows()[0].dataset.offerLabel).toBe("DeepSeek V4.1 Flash · Credit & offers");
  const anchor=f.home();
  expect(f.heroRows()).toHaveLength(1);
  expect(f.heroRows()[0].previousElementSibling).toBe(anchor);
  for(const state of [{task:true},{preview:true},{running:true}]){
    f.state({modelOffer:"plans",...state});
    expect(f.heroRows()).toHaveLength(0);
  }
  f.state({modelOffer:"plans"});
  expect(f.heroRows()).toHaveLength(1);
  f.browser("layout","one",true);
  expect(f.heroRows()).toHaveLength(0);
  f.browser("close","one");
  expect(f.heroRows()).toHaveLength(1);
  f.location.pathname="/thread/keep-draft";
  f.window.emit("popstate");f.flush();
  expect(f.heroRows()).toHaveLength(0);
  f.location.pathname="/";
  f.window.emit("popstate");f.flush();
  expect(f.heroRows()).toHaveLength(1);
  f.state({});
  expect(f.heroRows()).toHaveLength(0);
});

test("reconnecting clears offers and refuses late frames from the previous port",()=>{
  const f=fixture();
  f.home();
  f.state({modelOffer:"plans"});
  const [old]=f.heroRows();
  const posted:any[]=[];
  const next:any={postMessage:(message:string)=>posted.push(JSON.parse(message)),close(){}};
  f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[next]});
  expect(f.heroRows()).toHaveLength(0);
  f.state({modelOffer:"plans"});
  expect(f.heroRows()).toHaveLength(0);
  next.onmessage({data:JSON.stringify({type:"state",modelOffer:"plans"})});
  f.flush();
  expect(f.heroRows()).toHaveLength(1);
  expect(f.heroRows()[0].dataset.offerLabel).toBe("DeepSeek V4.1 Flash · 查看额度与优惠");
  old.children[0].emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  old.children[1].emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  expect(posted.filter(message=>["open","dismiss-model-offer"].includes(message.type))).toHaveLength(0);
});

test("chat home shows quiet community and GitHub Star pills only on idle home route",()=>{
  const f=fixture();
  const feed=f.homeFeedComposer("zh-CN");
  const bar=()=>feed.children.filter((n:any)=>n.dataset.phoneHomeCommunity==="");
  const note=()=>feed.children.filter((n:any)=>n.dataset.phoneWirelessNote==="");
  const tap=(el:any,isTrusted=true)=>el.emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  const opened=()=>f.messages.filter(m=>m.type==="open").map(m=>m.page);
  expect(bar()).toHaveLength(1);
  expect(note()).toHaveLength(1);
  expect(note()[0].textContent).toBe("注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。");
  expect(bar()[0].children.map((b:any)=>b.dataset.homeCommunityAction)).toEqual(["community","star"]);
  expect(bar()[0].children.map((b:any)=>b.children[0].textContent)).toEqual(["加入交流群","给作者点个 Star"]);
  // Untrusted clicks are ignored.
  tap(bar()[0].children[0],false);
  tap(bar()[0].children[1],false);
  expect(opened()).toEqual([]);
  tap(bar()[0].children[0]);
  tap(bar()[0].children[1]);
  expect(opened()).toEqual(["community","star"]);
  // English locale renders English pills and note.
  const enFeed=f.homeFeedComposer("en-US");
  const enBar=enFeed.children.filter((n:any)=>n.dataset.phoneHomeCommunity==="");
  const enNote=enFeed.children.filter((n:any)=>n.dataset.phoneWirelessNote==="");
  expect(enBar).toHaveLength(1);
  expect(enNote).toHaveLength(1);
  expect(enNote[0].textContent).toBe("Note: After pairing Wireless debugging, it stays connected even if you turn off Wi-Fi.");
  expect(enBar[0].children.map((b:any)=>b.children[0].textContent)).toEqual(["Join community","Star on GitHub"]);
  // Hides automatically on active tasks, previews, running states, browser panels, and thread routes.
  for(const state of [{task:true},{preview:true},{running:true}]){
    f.state(state);
    expect(enFeed.children.filter((n:any)=>n.dataset.phoneHomeCommunity==="")).toHaveLength(0);
    expect(enFeed.children.filter((n:any)=>n.dataset.phoneWirelessNote==="")).toHaveLength(0);
  }
  f.state({});
  expect(enFeed.children.filter((n:any)=>n.dataset.phoneHomeCommunity==="")).toHaveLength(1);
  expect(enFeed.children.filter((n:any)=>n.dataset.phoneWirelessNote==="")).toHaveLength(1);
  f.location.pathname="/thread/abc123";
  f.window.emit("popstate");f.flush();
  expect(enFeed.children.filter((n:any)=>n.dataset.phoneHomeCommunity==="")).toHaveLength(0);
  expect(enFeed.children.filter((n:any)=>n.dataset.phoneWirelessNote==="")).toHaveLength(0);
});

test("a preview alone never turns a chat draft into a task",()=>{
  const f=fixture();
  expect(f.state({running:true}).available).toBe(false);
  expect(f.observed.size).toBe(0);
  expect(f.state({preview:true})).toMatchObject({available:true,x:.03,right:.97,y:.07,bottom:.75});
  expect(f.attrs.has("data-codex-task")).toBe(false);
  let prevented=false;
  const enter={key:"Enter",target:f.editor,preventDefault(){prevented=true},stopImmediatePropagation(){}};
  f.window.emit("keydown",enter);
  expect(prevented).toBe(false);
  expect(f.window.codexPhoneBack()).toBe(false);
  expect(f.state({task:true,preview:false}).available).toBe(true);
  f.window.emit("keydown",enter);
  expect(prevented).toBe(true);
  expect(f.state({preview:false}).available).toBe(false);
  expect(f.observed.size).toBe(0);
  expect(f.messages.some(m=>m.type==="send")).toBe(false);
});

test("only changed geometry is serialized, exactly once and in wire order",()=>{
  const f=fixture();
  f.state({preview:true});
  f.encodedLayouts.length=f.wire.length=0;
  for(let i=0;i<240;i++){
    f.frame.top=520-i;
    f.viewport.emit("resize");f.viewport.emit("scroll");f.flush();
  }
  expect(f.wire).toHaveLength(240);
  expect(f.encodedLayouts).toHaveLength(240);
  expect(f.encodedLayouts).toEqual(f.wire);
  expect(f.wire[0]).toBe('{"type":"layout","dark":true,"available":true,"x":0.03,"right":0.97,"y":0.07,"bottom":0.65}');
  f.frame.top+=0.001; // same rounded coordinate
  for(let i=0;i<120;i++)f.resize();
  expect(f.encodedLayouts).toHaveLength(240);
  expect(f.wire).toHaveLength(240);
});

test("a new port receives the current layout before ready even if no geometry changed",()=>{
  const f=fixture();
  f.state({preview:true});
  const layout=f.wire.at(-1)!;
  const next:string[]=[];
  f.encodedLayouts.length=0;
  f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[
    {postMessage:(raw:string)=>next.push(raw),close(){}},
  ]});
  f.resize();
  expect(next).toEqual([layout,'{"type":"ready","path":"/","wide":false}']);
  expect(f.encodedLayouts).toEqual([layout]);
});

test("the preview follows a growing editor, title bar, keyboard and home-page scroll without polling",()=>{
  const f=fixture();
  f.state({preview:true});
  expect(f.observed.has(f.composer)&&f.observed.has(f.header)).toBe(true);
  f.frame.top=500;f.bar.bottom=80;
  expect(f.resize()).toMatchObject({y:.1,bottom:.625});
  f.viewport.height=400;f.viewport.offsetTop=20;f.frame.top=320;
  f.viewport.emit("resize");f.viewport.emit("scroll");
  expect(f.frames).toHaveLength(1);
  expect(f.flush()).toMatchObject({available:true,y:.15,bottom:.75});
  f.frame.top=240;
  f.document.emit("scroll",{target:f.editor});
  expect(f.frames).toHaveLength(0);
  f.document.emit("scroll",{target:{contains:(n:any)=>n===f.composer}});
  expect(f.flush().bottom).toBe(.55);
  const before=f.messages.length;
  f.resize();f.resize();
  expect(f.messages).toHaveLength(before);
  f.frame.top=65;
  expect(f.resize().available).toBe(false);
  f.state({preview:false});
  f.viewport.emit("scroll");f.document.emit("scroll",{target:f.document});
  expect(f.frames).toHaveLength(0);
});

test("retained menus, dialogs, drawers and independent browser tabs temporarily hide the card",()=>{
  const f=fixture();
  f.state({preview:true});
  const menu='[data-radix-menu-content]';
  expect(f.layer(menu,"data-state","open").available).toBe(false);
  expect(f.layer(menu,"data-state","closed").available).toBe(true);
  expect(f.layer('dialog[open]',"open").available).toBe(false);
  expect(f.layer("dialog","open").available).toBe(true);
  const trigger='[data-composer-navigation-target="reasoning"]';
  expect(f.layer(trigger+'[aria-expanded="true"]',"aria-expanded").available).toBe(false);
  expect(f.layer(trigger,"aria-expanded","closed").available).toBe(true);
  for(const name of ["data-codex-drawer-open","data-codex-right-open"]){
    expect(f.drawer(name,true).available).toBe(false);
    expect(f.drawer(name,false).available).toBe(true);
  }
  expect(f.browser("layout","a",true).available).toBe(false);
  expect(f.browser("close","stale").available).toBe(false);
  expect(f.browser("layout","a",false).available).toBe(true);
  expect(f.browser("layout","b",true).available).toBe(false);
  expect(f.browser("close","b").available).toBe(true);
  expect(f.messages.filter(m=>m.type==="browser")).toHaveLength(5);
});

function keyEnter(f:ReturnType<typeof fixture>,properties:object={}){
  let stopped=false,prevented=false;
  f.window.emit("keydown",{key:"Enter",isTrusted:true,target:f.editor,
    stopImmediatePropagation(){stopped=true},preventDefault(){prevented=true},...properties});
  return {stopped,prevented};
}

test("IME acceptance and trailing form submission cannot send a virtual screen task",()=>{
  const f=fixture();
  f.state({task:true});
  f.editor.innerText="打开上海地图";
  for(const signal of [{isComposing:true},{keyCode:229}]){
    expect(keyEnter(f,signal)).toEqual({stopped:true,prevented:false});
  }
  f.document.emit("compositionstart",{target:f.editor});
  f.document.emit("compositionend",{target:f.editor,timeStamp:1200});
  expect(keyEnter(f,{timeStamp:1203})).toEqual({stopped:true,prevented:true});
  f.window.emit("submit",{isTrusted:true,target:f.editor,timeStamp:1204,
    preventDefault(){},stopImmediatePropagation(){}});
  expect(f.messages.filter(m=>m.type==="send")).toEqual([]);
  f.window.emit("keyup",{target:f.editor,key:"Enter"});
  keyEnter(f,{timeStamp:1210});
  expect(f.messages.filter(m=>m.type==="send").map(m=>m.text)).toEqual(["打开上海地图"]);
});

test("a late task receipt cannot erase a new edit, candidate or draft on a different route",()=>{
  for(const kind of ["changed-back","candidate","route","attachment","unchanged"]){
    const f=fixture();
    f.state({task:true});
    const el=f.editor;
    el.innerText=el.innerHTML="查一下订单";
    keyEnter(f);
    const sent=f.messages.find(m=>m.type==="send");
    expect(sent?.text).toBe(el.innerText);
    if(kind==="changed-back"){
      el.innerText=el.innerHTML="新指令";f.document.emit("input",{target:el});
      el.innerText=el.innerHTML=sent.text;f.document.emit("input",{target:el});
    }
    if(kind==="candidate")f.document.emit("compositionstart",{target:el});
    if(kind==="route")f.location.pathname="/thread/other";
    if(kind==="attachment")el.querySelector=()=>({});
    f.receive({type:"resolved",id:sent.id,accepted:true});
    expect({kind,deleted:f.deleted}).toEqual({kind,deleted:kind==="unchanged"?["delete"]:[]});
    expect(el.innerText).toBe(kind==="unchanged"?"":sent.text);
  }
});

test("navigation, hidden composer and startup cannot submit against a stale screen",()=>{
  for(const reason of ["route","hidden","starting"]){
    const f=fixture();
    f.state({task:true,action:reason==="starting"?"启动中":"运行"});
    f.editor.innerText="继续";
    if(reason==="route")f.location.pathname="/thread/new";
    if(reason==="hidden")f.editor.getClientRects=()=>[];
    keyEnter(f);
    expect({reason,sent:f.messages.some(m=>m.type==="send")}).toEqual({reason,sent:false});
  }
});

test("ordinary chat, shifted enter and repeated keys keep the original composer in charge",()=>{
  const f=fixture();
  f.editor.innerText="a中国b";
  expect(keyEnter(f)).toEqual({stopped:false,prevented:false});
  f.state({task:true});
  expect(keyEnter(f,{shiftKey:true})).toEqual({stopped:false,prevented:false});
  keyEnter(f,{repeat:true});
  keyEnter(f,{isTrusted:false});
  expect(f.messages.some(m=>m.type==="send")).toBe(false);
  keyEnter(f);
  keyEnter(f);
  expect(f.messages.filter(m=>m.type==="send").map(m=>m.text)).toEqual(["a中国b"]);
});

function mixedTyping(){
  let time=0, timers=0, cleared=0, lookups=0, ancestors=0;
  const deadlines=new Map<number,{due:number,run:Function}>();
  function advance(ms:number){
    time+=ms;
    for(const [id,event] of deadlines)if(event.due<=time){
      deadlines.delete(id);
      event.run();
    }
  }
  const f=fixture({now:()=>time,
    setTimeout(run:Function,delay:number){
      deadlines.set(++timers,{run,due:time+delay});
      return timers;
    },
    clearTimeout(id:number){if(deadlines.delete(id))cleared++},
  });
  f.state({preview:true});
  const original=f.document.getElementById;
  f.document.getElementById=(id:string)=>{lookups++;return original(id)};
  const target={closest(){ancestors++;return null}};
  const node={nodeType:3};
  const stream={type:"childList",target,addedNodes:[node],removedNodes:[node]};
  const editor={...stream,target:f.editor};
  f.editor.firstChild=node;
  f.document.emit("compositionstart",{target:f.editor});
  for(let i=0;i<120;i++){
    f.editor.innerText="zhong";
    f.editorChanged();
    f.mutate([stream,editor]);
    advance(5);
  }
  f.document.emit("compositionend",{target:f.editor,timeStamp:time});
  for(let i=0;i<480;i++){
    advance(5);
    f.editor.innerText="中文 price / 价格 "+i;
    f.editorChanged();
    f.mutate([stream,editor]);
  }
  advance(159);
  const before=f.messages.filter(m=>m.type==="checkpoint").length;
  advance(1);
  const drafts=f.messages.filter(m=>m.type==="checkpoint").map(m=>m.draft);
  return {timers,cleared,lookups,ancestors,before,drafts,frames:f.frames.length};
}

test("streaming text and IME edits share a trailing checkpoint without scanning the shell",()=>{
  const result=mixedTyping();
  expect(result.timers).toBeLessThan(20);
  expect(result.cleared).toBeLessThan(2);
  expect(result).toMatchObject({lookups:0,ancestors:0,before:0,drafts:["中文 price / 价格 479"],frames:0});
});

test("mixed text edits cannot mask a portaled dialog, control replacement or attachment",()=>{
  const f=fixture();
  f.state({preview:true});
  const text={type:"childList",target:f.editor,addedNodes:[{nodeType:3}],removedNodes:[]};
  const dialog={nodeType:1,matches:(s:string)=>s.includes('[role="dialog"]')};
  f.mutate([text,{type:"childList",target:f.document.body,addedNodes:[dialog],removedNodes:[]}]);
  expect(f.frames).toHaveLength(1);
  f.flush();
  const pill={nodeType:1,matches:(s:string)=>s.includes("data-composer-attachment-pill")};
  f.mutate([text,{...text,addedNodes:[pill]}]);
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:""});
  const composer={nodeType:1,matches:(s:string)=>s.includes("data-codex-composer-root")};
  f.mutate([text,{type:"childList",target:f.document.body,addedNodes:[composer],removedNodes:[]}]);
  expect(f.frames).toHaveLength(1);
});

test("focus loss during composition suppresses the implicit submit but the next deliberate Enter works",()=>{
  for(const blur of [true,false]){
    const f=fixture();
    f.state({task:true});
    f.editor.innerText="shang";
    if(blur){
      f.document.emit("compositionstart",{target:f.editor});
      f.document.emit("focusout",{target:f.editor,timeStamp:1800});
    } else {
      keyEnter(f,{timeStamp:1800,keyCode:229});
    }
    f.window.emit("submit",{target:f.editor,isTrusted:true,timeStamp:1805,
      preventDefault(){},stopImmediatePropagation(){}});
    expect(f.messages.some(m=>m.type==="send")).toBe(false);
    f.editor.innerText="上海";
    keyEnter(f,{timeStamp:1850});
    expect(f.messages.filter(m=>m.type==="send").map(m=>m.text)).toEqual(["上海"]);
  }
});

test("the same composer cannot be cleared if a focus handler replaces its content",()=>{
  const f=fixture();
  f.state({task:true});
  f.editor.innerText=f.editor.innerHTML="旧任务";
  keyEnter(f);
  const sent=f.messages.find(m=>m.type==="send");
  f.document.activeElement=f.document.body;
  f.editor.focus=()=>{
    f.document.activeElement=f.editor;
    f.editor.innerText=f.editor.innerHTML="下一次输入";
  };
  f.receive({type:"resolved",id:sent.id,accepted:true});
  expect(f.deleted).toEqual([]);
  expect(f.editor.innerText).toBe("下一次输入");
});

test("tapping or focusing the composer editor emits composer-focus while buttons do not",()=>{
  let t=1000;
  const f=fixture({setTimeout,clearTimeout,now:()=>t});
  f.editor.closest=(s:string)=>s.includes("contenteditable")||s.includes("data-codex-composer-root")?f.editor:null;
  const btn={closest:(s:string)=>s.includes("button")?{}:s.includes("data-codex-composer-root")?f.composer:null};
  // Button tap inside composer must not trigger IME popup
  f.document.emit("pointerdown",{isTrusted:true,target:btn});
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(0);
  // Trusted tap on editor notifies Android to restore Display-0 IME focus
  f.document.emit("pointerdown",{isTrusted:true,target:f.editor});
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(1);
  // Throttled within 120ms, fires again on focusin after cooldown
  t+=50;
  f.document.emit("focusin",{target:f.editor});
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(1);
  t+=150;
  f.document.emit("focusin",{target:f.editor});
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(2);
});


// Drive the renderer from the same port, composer and desktop lifecycle as Android.
function voiceTurn(path="/thread/alpha"){
  let time=0, seq=0, clicks=0;
  const timers=new Map<number,{run:Function,due:number}>();
  const f=fixture({now:()=>time,clearTimeout:(id:number)=>timers.delete(id),
    setTimeout(run:Function,ms:number){timers.set(++seq,{run,due:time+ms});return seq}});
  const node=()=>f.document.createElement();
  const users:any[]=[], button=node(), stop=node();
  button.ariaLabel="Send";
  button.click=()=>{clicks++;f.editor.innerText=""};
  stop.ariaLabel="Stop";
  stop.isConnected=false;
  f.composer.querySelectorAll=(s:string)=>s.includes("trailing-controls")?[button]:s.includes("stop-button")?[stop]:[];
  const all=f.document.querySelectorAll;
  f.document.querySelectorAll=(s:string)=>s==="[data-user-message-bubble]"?users:all(s);
  f.window.codexAppendDraft=(text:string)=>{f.editor.innerText=text;return true};
  Object.assign(f.location,{pathname:path,origin:"https://local.test"});
  f.state({chatVoice:true});
  function advance(ms:number){
    const until=time+ms;
    for(;;){
      const entry=[...timers.entries()].sort((a,b)=>a[1].due-b[1].due)[0];
      if(!entry || entry[1].due>until)break;
      timers.delete(entry[0]);time=entry[1].due;entry[1].run();f.flush();
    }
    time=until;
  }
  function send(id:string,text="同一句话"){
    f.receive({type:"chat-voice-send",id,text,path:f.location.pathname});
  }
  function event(method:string,id:string,status="completed",threadId="alpha",source=f.window){
    f.window.emit("message",{origin:"https://local.test",source,
      data:{type:"mcp-notification",hostId:"local",method,params:{threadId,turn:{id,status}}}});
  }
  function render(id:string,text:string,thread="alpha"){
    const row=node(),user=node(),answer=node(),item=node();
    users.push(user);
    row.dataset.contentSearchTurnKey=id;
    user.textContent="同一句话";
    user.closest=(s:string)=>s==="[data-content-search-turn-key]"?row:null;
    user.compareDocumentPosition=(v:any)=>v===answer?4:2;
    row.querySelectorAll=(s:string)=>s==='[data-completed-response-item] [data-markdown-text-style="assistant-message"]'?[answer]:[];
    item.dataset={completedResponseItem:"message-"+id,responseUpdateThread:thread,responseUpdateTurn:id};
    answer.closest=(s:string)=>s==="[data-completed-response-item]"?item:null;
    answer.textContent=text;
    answer.cloneNode=()=>({textContent:answer.textContent,querySelectorAll:()=>[]});
    return {item,answer};
  }
  return {f,send,event,render,advance,stop,clicks:()=>clicks,results:()=>f.messages.filter(m=>m.type==="chat-voice-result")};
}

test("voice draft insertion does not reopen the keyboard and always restores input mode",()=>{
  for(const success of [true,false]){
    const a=voiceTurn(),{editor,document,window}=a.f;
    if(success)editor.setAttribute("inputmode","text");
    a.advance(1400);
    let mode="",blurs=0;
    editor.blur=()=>{blurs++};
    editor.closest=(s:string)=>s.includes("contenteditable")?editor:null;
    window.codexAppendDraft=(text:string)=>{
      mode=editor.getAttribute("inputmode");
      editor.focus();
      document.emit("focusin",{target:editor});
      editor.innerText=text;
      document.emit("input",{target:editor});
      if(!success)throw Error("insertion cancelled");
      return true;
    };
    a.send("speech");
    expect(mode).toBe("none");
    expect(editor.getAttribute("inputmode")).toBe(success?"text":null);
    expect(blurs).toBeGreaterThan(0);
    expect(a.f.messages.filter(m=>/^composer-(focus|typing)$/.test(m.type))).toHaveLength(0);
    expect(a.clicks()).toBe(success?1:0);
    if(!success){
      expect(editor.innerText).toBe("同一句话");
      expect(a.results()).toHaveLength(1);
    }
  }
});

test("desktop call controls allow voice switching without ignoring an active reply",()=>{
  const f=fixture();
  const control=f.document.createElement();
  control.ariaLabel="Stop voice chat";
  f.composer.querySelectorAll=()=>[control];
  Object.assign(f.location,{origin:"https://local.test",pathname:"/thread/test123"});
  f.window.navigator={mediaDevices:{getUserMedia:async()=>{throw Error("no capture")}}};
  f.window.dispatchEvent=()=>true;
  f.flush();
  const button=f.created.find((el:any)=>el.id==="codex-chat-voice");
  const click=()=>button.emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  const starts=()=>f.messages.filter(m=>m.type==="chat-voice-toggle").length;
  click();
  expect(starts()).toBe(0);
  try {
    f.receive({type:"official-voice-open",path:f.location.pathname,id:"desktop"});
    control.dataset.testid="stop-button";
    click();
    expect(starts()).toBe(0);
    delete control.dataset.testid;
    click();
    expect(starts()).toBe(1);
  } finally { f.receive({type:"official-voice-close",id:"desktop"}) }
});

test("voice follows thread creation, waits for the local completed turn, and reads consecutive identical prompts once each",()=>{
  const a=voiceTurn("/");
  a.send("v1");
  a.f.location.pathname="/thread/client-new-thread%3A00000000-0000-0000-0000-000000000000";
  a.advance(350);
  a.event("turn/started","one","inProgress");
  a.f.location.pathname="/thread/alpha";
  const {answer}=a.render("one","partial");
  a.event("turn/completed","one","completed","other");
  a.event("turn/completed","other");
  a.event("turn/completed","one","completed","alpha",{});
  a.advance(2200);
  expect(a.results()).toEqual([]);
  a.stop.isConnected=true;
  a.event("turn/completed","one");
  a.advance(1400);
  expect(a.results()).toEqual([]);
  answer.textContent="first";
  a.stop.isConnected=false;
  a.advance(1100);
  expect(a.f.messages.filter(m=>m.type==="chat-voice-bound")).toEqual([{type:"chat-voice-bound",id:"v1",path:"/thread/alpha"}]);
  a.send("v1");
  a.send("v2");
  a.send("v2");
  a.event("turn/started","two","inProgress");
  a.render("one","first");
  a.advance(350);
  const pending=a.render("optimistic-two","working");
  a.advance(350);
  pending.item.isConnected=false;
  a.render("two","second");
  a.event("turn/completed","two");
  a.advance(1500);
  expect(a.clicks()).toBe(2);
  expect(a.results().map(({id,text})=>[id,text])).toEqual([["v1","first"],["v2","second"]]);
});

test("voice rejects an empty transcript, changed thread, interrupted reply or a completed item from another turn",()=>{
  const empty=voiceTurn();
  empty.send("empty","   ");
  expect(empty.clicks()).toBe(0);
  for(const mode of ["navigate","failed","interrupted","stale","foreign","cancel"]){
    const a=voiceTurn();
    a.send("v1");a.event("turn/started","one","inProgress");
    a.render(mode==="stale"?"old":"one","do not read",mode==="foreign"?"other":"alpha");
    a.advance(500);
    if(mode==="navigate")a.f.location.pathname="/thread/other";
    if(mode==="cancel")a.f.state({chatVoice:false});
    a.event("turn/completed","one",["failed","interrupted"].includes(mode)?mode:"completed");
    a.advance(12500);
    expect(a.results().map(r=>r.text)).toEqual(mode==="cancel"?[]:[""]);
    expect(a.clicks()).toBe(1);
  }
});

test("voice tap protects drafts, opens the current chat once, and can always end capture",()=>{
  const f=fixture();
  f.composer.querySelectorAll=()=>[];
  f.flush();
  const button=f.created.find((el:any)=>el.id==="codex-chat-voice");
  const tap=(isTrusted=true)=>button.emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  const events=()=>f.messages.filter(m=>m.type.startsWith("chat-voice"));
  tap(false);
  f.editor.innerText="keep my draft";
  tap();
  expect(events()).toHaveLength(0);
  expect(f.editor.innerText).toBe("keep my draft");
  expect(f.document.body.children.at(-1).textContent).toContain("草稿");
  f.editor.innerText="";
  f.state({task:true});
  tap();
  expect(events()).toHaveLength(0);
  f.state({task:false});
  f.location.pathname="/thread/test123";
  tap();
  expect(events()).toEqual([{type:"chat-voice-toggle",path:"/thread/test123"}]);
  f.state({chatVoice:true});
  f.editor.innerText="new draft";
  tap();
  expect(events().at(-1)).toEqual({type:"chat-voice-end"});
  expect(f.editor.innerText).toBe("new draft");
});
