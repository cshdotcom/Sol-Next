// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { androidComposerKeys } from "../renderer-patches.mjs";

const source=readFileSync(new URL("../android/phone.js",import.meta.url),"utf8");
const composerSelector="[data-codex-composer-root]";

// Exercise the shipped script through its private port. Frames and measured
// rectangles are explicit so the tests also catch redundant layout traffic.
function fixture(clock?:{setTimeout:Function,clearTimeout:Function,now:()=>number},environment:Record<string, unknown>={}){
  const events=()=>{
    const listeners=new Map<string,Function[]>();
    return {
      addEventListener(name:string,fn:Function){listeners.set(name,[...listeners.get(name)||[],fn])},
      emit(name:string,event:any={}){for(const fn of listeners.get(name)||[])fn(event)},
    };
  };
  const element=():any=>({
    ...events(),isConnected:true,nodeType:1,dataset:{},textContent:"",innerText:"",innerHTML:"",
    children:[],append(...nodes:any[]){for(const node of nodes){if(node?.nodeType===1)node.parentElement=this;this.children.push(node)}},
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
  const settingsBack={click(){mounted=false}};
  const rows:any[]=[];
  let mounted=false,settingsChange:Function|undefined, sidebar:any;
  host.querySelector=(s:string)=>s==='[data-settings-panel-slug][aria-current="page"]'?selected:
    s.startsWith("[data-sidebar-primary-navigation]")?settingsBack:
    s==='[class~="group/settings"] header h1'?title:null;
  search.closest=(s:string)=>s==="[data-app-shell-workspace]"?host:null;
  title.closest=(s:string)=>s==="header"?heading:null;
  heading.after=(row:any)=>{row.previousElementSibling=heading;rows.push(row)};
  const location={pathname:"/",origin:"https://local.invalid"};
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
  const window:any={...events(),visualViewport:viewport,solnextBrowser:{connect(fn:Function){forward=fn}},...environment};
  window.top=window;
  runInNewContext(source,{
    sessionStorage:environment.sessionStorage,window,document,location,innerWidth:400,innerHeight:800,AbortController,Node:{DOCUMENT_POSITION_FOLLOWING:4},
    __codexApplyMobileModel:environment.__codexApplyMobileModel,
    JSON:{parse:JSON.parse,stringify(value:any){
      const raw=JSON.stringify(value);
      if(value?.type==="layout")encodedLayouts.push(raw);
      return raw;
    }},
    getComputedStyle:()=>({visibility:"visible"}),clearTimeout,setTimeout,crypto,
    PointerEvent:class{constructor(type:string,options:object){Object.assign(this,{type},options)}},
    MessageEvent:class{constructor(type:string,options:object){Object.assign(this,{type},options)}},
    setInterval,clearInterval,performance,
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
    enqueue:(msg:any)=>port.onmessage({data:JSON.stringify(msg)}),
    receive:(msg:any)=>{port.onmessage({data:JSON.stringify(msg)});return flush()},
    mutate:(records:object[])=>mutation(records),editorChanged:(records:object[]=[])=>changed(records),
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

test("successive IME commits reuse one timer, never post candidates, and restart the delay after an idle composition",()=>{
  let now=0,id=0;
  const timers=new Map<number,{run:Function,due:number}>();
  const f=fixture({now:()=>now,
    setTimeout(run:Function,ms:number){timers.set(++id,{run,due:now+ms});return id},
    clearTimeout(key:number){timers.delete(key)},
  });
  const target=f.editor;
  target.firstChild={nodeType:3,length:2};
  const runDue=(time:number)=>{
    now=time;
    for(const [key,{run,due}] of timers)if(due<=time){timers.delete(key);run()}
  };
  const commits=()=>f.messages.filter(m=>m.type==="checkpoint").map(m=>m.draft);
  const initial=id;
  for(let i=0;i<4;i++){
    now=40*i;
    f.document.emit("compositionstart",{target});
    target.innerText="输入"+i;
    f.document.emit("compositionend",{target,timeStamp:now});
    f.editorChanged();
  }
  expect(id-initial).toBe(1);
  runDue(160);
  runDue(279);
  expect(commits()).toEqual([]);
  runDue(280);
  expect(commits()).toEqual(["输入3"]);
  f.editorChanged();
  now=300;
  f.document.emit("compositionstart",{target});
  target.innerText="临时拼音";
  runDue(500);
  expect(commits()).toEqual(["输入3"]);
  target.innerText="输入完成";
  f.document.emit("compositionend",{target,timeStamp:now});
  runDue(659);
  expect(commits()).toEqual(["输入3"]);
  runDue(660);
  expect(commits()).toEqual(["输入3","输入完成"]);
});

test("a single text mutation skips editor walks, but an IME clear or mixed mutation still checkpoints immediately",()=>{
  const f=fixture();
  f.state({task:true});
  const e=f.editor;
  let reads=0;
  const text={nodeType:3,length:3,isConnected:true};
  const block={nodeType:1,nodeName:"P",firstChild:text};
  Object.defineProperty(e,"firstChild",{get(){reads++;return block}});
  const record={type:"characterData",target:text};
  for(let i=0;i<500;i++)f.editorChanged([record]);
  expect(reads).toBe(0);
  expect(f.messages.some(m=>m.type==="checkpoint")).toBe(false);
  e.innerText="输入完成";
  f.document.emit("focusout",{target:e});
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:"输入完成"});
  f.document.emit("compositionstart",{target:e});
  text.length=0;e.innerText="";
  f.editorChanged([record]);
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:"输入完成"});
  f.document.emit("compositionend",{target:e});
  f.editorChanged([record]);
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:""});
  text.length=3;e.innerText="下一条";
  f.document.emit("focusout",{target:e});
  block.firstChild={nodeName:"BR"} as any;
  e.innerText="";
  f.editorChanged([record,{type:"childList",target:block}]);
  expect(f.messages.filter(m=>m.type==="checkpoint").map(m=>m.draft)).toEqual(["输入完成","","下一条",""]);
});

test("input invalidates pending sends once even when undo restores the same text",()=>{
  const f=fixture();
  f.location.pathname="/thread/a";
  f.window.emit("pageshow");f.flush();
  const el=f.editor, child=f.document.createElement(),other=f.document.createElement();
  for(let i=0;i<32;i++){
    el.innerText=el.innerHTML="发送"+i;
    keyEnter(f);
  }
  let scans=0;
  el.contains=(node:any)=>{scans++;return node===el||node===child};
  f.document.emit("input",{target:other});
  expect(scans).toBe(1);
  el.innerText="另一个草稿";
  for(let i=0;i<500;i++)f.document.emit("input",{target:child});
  expect(scans).toBe(2);
  el.innerText=el.innerHTML="发送31";
  userReceipt(f,"a","发送31");
  expect(f.deleted).toEqual([]);
  el.innerText=el.innerHTML="下一条";
  keyEnter(f);
  userReceipt(f,"a","下一条","local","new","item/started","next");
  expect(f.deleted).toEqual(["delete"]);
});

test("unchanged checkpoints skip sibling drafts and layout but changed text, new revisions and attachments are reconciled",()=>{
  const path="/thread/a", key="solnext.pendingDrafts";
  const siblings={"/thread/b":{rev:7,text:"文".repeat(30000)}};
  const data=new Map([[key,JSON.stringify(siblings)]]);
  let reads=0,layouts=0;
  const f=fixture(undefined,{sessionStorage:{
    getItem(k:string){if(k===key)reads++;return data.get(k)??null},
    setItem(k:string,v:string){data.set(k,v)},removeItem(k:string){data.delete(k)},
  }});
  f.location.pathname=path;
  f.window.emit("pageshow");f.flush();
  f.receive({type:"draft-state",path,present:false});
  const e=f.editor;
  e.getClientRects=()=>{layouts++;return [{}]};
  e.firstChild={nodeType:3,length:2};
  e.innerText="草稿";
  f.document.emit("focusout",{target:e});
  reads=0;
  for(let i=0;i<20;i++)f.document.emit("focusout",{target:e});
  expect(reads).toBe(0);
  data.set(key,JSON.stringify({...siblings,[path]:{rev:501,text:"旧".repeat(30000)}}));
  e.innerText="新版";
  f.document.emit("focusout",{target:e});
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:"新版",rev:502});
  expect(JSON.parse(data.get(key)!)).toEqual(siblings);
  e.querySelector=(s:string)=>s.includes("img")?{}:null;
  f.document.emit("focusout",{target:e});
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:"",rev:503});
  e.querySelector=()=>null;
  f.document.emit("focusout",{target:e});
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:"新版",rev:504});
  e.firstChild={nodeName:"P",firstChild:{nodeName:"BR"}};e.innerText="";
  f.editorChanged();
  expect(f.messages.at(-1)).toMatchObject({type:"checkpoint",draft:"",rev:505});
  reads=layouts=0;
  for(let i=0;i<80;i++)f.editorChanged();
  expect([reads,layouts]).toEqual([0,0]);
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

test("manual browser uses a real tab after leaving settings, independent of desktop policy",()=>{
  const f=fixture();
  let opened=0;
  f.window.solnextBrowser.open=()=>{opened++;return true};
  const tap=(el:any,isTrusted=true)=>el.emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  const [control]=f.settings("computer-use");
  expect(control.children.map((b:any)=>b.children[0].textContent)).toEqual(["手机权限","内置浏览器"]);
  const [browser]=f.settings("browser-use");
  tap(control.children[1]);
  tap(browser.children[0],false);
  f.flush();
  expect(opened).toBe(0);
  tap(browser.children[0]);
  expect(opened).toBe(0);
  f.flush();
  expect(opened).toBe(1);
  expect(f.messages.some(m=>m.type==="open" || m.type==="browser")).toBe(false);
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
    "desktop","mobileTerminal","globe","system","floating","browser","calls","mydot","computer",
    "models","permissions","diagnostics","community","reconnect"
  ]);
  const action=(group:any,id:string)=>group.children.find((x:any)=>x.dataset.phoneDestination===id);
  for(const entry of first.children){
    expect(entry.getAttribute("aria-expanded")).toBeNull();
    expect(entry.getAttribute("aria-label")).toBe(entry.children[0].textContent);
  }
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

test("sidebar actions open directly on a fresh drawer and after layout changes",()=>{
  const f=fixture();
  for(const layout of ["phone","desktop","phone"]){
    f.receive({type:"desktop-action",name:layout});
    const group=f.replaceSidebar().children[0];
    const direct=group.children.filter((row:any)=>row.dataset.phoneDestination);
    expect(direct.some((row:any)=>row.dataset.phoneDestination==="tools")).toBe(false);
    for(const page of ["mobileTerminal","globe","system","floating","calls","mydot","computer","models","permissions","diagnostics","community"]){
      const row=direct.find((button:any)=>button.dataset.phoneDestination===page);
      const before=f.messages.length;
      row.emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
      f.flush();
      expect(f.messages.slice(before).filter(m=>m.type==="open")).toEqual([{type:"open",page}]);
    }
  }
  const css=readFileSync(new URL("../android/phone.css",import.meta.url),"utf8");
  expect(css).not.toContain('[data-phone-destination="tools"]');
});

test("the phone terminal closes the narrow drawer without adding a desktop command launcher",()=>{
  const sent:any[]=[];
  const f=fixture(undefined,{dispatchEvent:(e:any)=>sent.push(e)});
  const scroller=f.replaceSidebar();
  const tap=(name:string,isTrusted=true)=>scroller.children[0].children.find((x:any)=>x.dataset.phoneDestination===name)
    .emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  f.attrs.add("data-codex-drawer-open");
  f.document.documentElement.hasAttribute=(name:string)=>f.attrs.has(name);
  f.window.__codexMobile={closeIfOpen:()=>f.attrs.delete("data-codex-drawer-open")};
  expect(scroller.children[0].children.some((x:any)=>x.dataset.phoneDestination==="commands")).toBe(false);
  tap("mobileTerminal",false);
  expect(f.attrs.has("data-codex-drawer-open")).toBe(true);
  tap("mobileTerminal");
  expect(f.attrs.has("data-codex-drawer-open")).toBe(false);
  f.flush();
  expect(sent).toHaveLength(0);
  expect(f.messages.filter(m=>m.type==="open")).toEqual([{type:"open",page:"mobileTerminal"}]);
});

test("file export is consumed only once during a trusted desktop drag",async()=>{
  const f=fixture();
  const drag=(isTrusted:boolean)=>{
    const gesture={isTrusted,eventPhase:1};
    f.window.emit("dragstart",gesture);
    return gesture;
  };
  const request=(detail:unknown)=>{
    let consumed=false;
    f.window.emit("solnext-local-file-drag",{cancelable:true,detail,preventDefault(){consumed=true}});
    return consumed;
  };
  drag(true);
  expect(request("test.txt")).toBe(false);
  f.receive({type:"desktop-action",name:"desktop"});
  expect(request("test.txt")).toBe(false);
  drag(false);
  expect(request("test.txt")).toBe(false);
  const stale=drag(true);
  stale.eventPhase=0;
  expect(request("test.txt")).toBe(false);
  drag(true);
  await Promise.resolve();
  for(const input of [false, "", "a\0b", "../a", "a/../b", "a\\b","u".repeat(4097)])expect(request(input)).toBe(false);
  expect(request("/data/work/阅读记录/README.md")).toBe(true);
  expect(request("file2")).toBe(false);
  drag(true);
  f.window.emit("dragend");
  expect(request("test.txt")).toBe(false);
  expect(f.messages.filter(m=>m.type==="desktop-drag-file")).toEqual([
    {type:"desktop-drag-file",path:"/data/work/阅读记录/README.md"},
  ]);
});

test("desktop actions use only the renderer's exact command IDs and preload events",()=>{
  const sent:any[]=[];
  const f=fixture(undefined,{dispatchEvent:(e:any)=>sent.push(e.data)});
  const act=(name:string)=>f.receive({type:"desktop-action",name});
  f.editor.innerText="草稿";
  act("new"); // desktop controls are not active on a phone
  act("desktop");
  act("arbitrary");
  act("logOut");
  act("constructor");
  f.document.hidden=true;
  act("new");f.document.hidden=false;
  expect(sent).toHaveLength(0);
  const ids={new:"newTask",projectless:"newProjectlessTask",split:"stepWorkspaceLayout",panel:"toggleSidePanel",
    sideChat:"openSideChat",mainChat:"focusMainChat",switchChat:"toggleChatFocus",tabs:"showWorkspaceTabView",
    prevTab:"previousTab",nextTab:"nextTab",prevThread:"previousThread",nextThread:"nextThread",reopen:"reopenClosedTab",
    copyChat:"copyConversationMarkdown",copyCode:"copyLastCodeBlock",rename:"renameThread",pin:"toggleThreadPin",
    model:"composer.openModelPicker",project:"composer.openProjectPicker",browser:"newTab",terminal:"toggleTerminal",
    tree:"toggleFileTreePanel",review:"openReviewTab",folder:"openFolder"};
  for(const [key,id] of Object.entries(ids)){
    act(key);
    expect(sent.splice(0)).toEqual([{type:"run-command",id}]);
  }
  act("copyPath");act("copyLink");act("commands");
  expect(sent).toEqual([{type:"copy-working-directory"},{type:"copy-deeplink"},{type:"command-menu",source:"sidebar"}]);
  expect(f.editor.innerText).toBe("草稿");
});

test("explicit layout persists across documents and restores native width on unfolding and exit",()=>{
  const values=new Map<string,string>();
  const localStorage={getItem:(k:string)=>values.get(k),setItem:(k:string,v:string)=>values.set(k,v),
    removeItem:(k:string)=>values.delete(k)};
  const screen={width:400,height:880};
  const viewport=(f:ReturnType<typeof fixture>)=>f.document.querySelector('meta[name="viewport"]').content;
  const start=()=>fixture(undefined,{localStorage,screen});
  const f=start();
  const original=viewport(f);
  expect(values.size).toBe(0);
  f.receive({type:"desktop-action",name:"desktop"});
  const loaded=start();
  expect(loaded.messages.find(m=>m.type==="ready")?.wide).toBe(true);
  expect(viewport(loaded)).toContain("width=device-width");
  expect(viewport(loaded)).toContain("initial-scale=1");
  expect(loaded.attrs.has("data-phone-compact")).toBe(true);
  screen.width=880;screen.height=400;
  loaded.window.visualViewport.width=410;loaded.window.visualViewport.scale=2;
  loaded.window.emit("resize");loaded.flush();
  expect(viewport(loaded)).toContain("width=1180");
  expect(viewport(loaded)).toContain("initial-scale="+(820/1180).toFixed(5));
  loaded.window.visualViewport.scale=1.45;
  loaded.window.emit("resize");loaded.flush();
  expect(viewport(loaded)).toContain("initial-scale="+(820/1180).toFixed(5));
  screen.height=810;
  loaded.window.emit("resize");loaded.flush();
  expect(viewport(loaded)).toBe(original);
  expect(loaded.attrs.has("data-phone-wide")).toBe(true);
  expect(viewport(start())).toBe(original);
  screen.width=360;
  loaded.window.emit("resize");loaded.flush();
  expect(viewport(loaded)).toContain("width=device-width");
  const nonPhone=fixture(undefined,{localStorage,screen,navigator:{userAgentData:{mobile:false}}});
  expect(viewport(nonPhone)).toBe(original);
  loaded.receive({type:"desktop-action",name:"phone"});
  expect(viewport(loaded)).toBe(original);
  expect(start().messages.find(m=>m.type==="ready")?.wide).toBe(false);
  expect(values.size).toBe(0);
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
  expect(meta.content).toContain("width=device-width");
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
  expect(first.dataset.offerLabel).toBe("GPT-6.3 Astra · 查看价格");
  expect(promo()).toHaveLength(1);
  for(const row of [first,promo()[0]]){
    const [open,close]=row.children;
    expect(open.getAttribute("aria-label")).toBe("内置推荐 · GPT-6.3 Astra · 单价低约 97% · 对比官方标准 API 短文本价（未缓存） · 查看价格");
    expect(open.children[0].children.map((n:any)=>n.textContent)).toEqual(["单价低约 97%","GPT-6.3 Astra","查看价格","对比官方标准 API 短文本价（未缓存）"]);
    expect(close.getAttribute("aria-label")).toBe("不再显示模型服务推荐");
    expect(close.type).toBe("button");
  }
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
  expect(f.heroRows()[0].dataset.offerLabel).toBe("GPT-6.3 Astra · View pricing");
  expect(f.heroRows()[0].children[0].getAttribute("aria-label")).toContain("~97% lower rates");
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

test("changing the model allows draft cleanup without submitting to the old account",()=>{
  const f=fixture();
  f.state({task:false,reconnectRequired:true});
  f.composer.querySelectorAll=()=>[];
  f.editor.innerText="still editing";
  f.editor.querySelector=()=>({});
  f.receive({type:"reconnect",settings:true});
  expect(f.messages.at(-1)?.type).toBe("reconnect-blocked");
  let blocked=0;
  const event={target:f.editor,isTrusted:true,key:"Enter",preventDefault(){blocked++},stopImmediatePropagation(){}};
  f.window.emit("keydown",event);
  f.window.emit("submit",event);
  f.editor.closest=(selector:string)=>selector==="button"?f.editor:null;
  f.editor.ariaLabel="Send";
  f.window.emit("click",event);
  expect(blocked).toBe(3);
  expect(f.messages.filter(m=>m.type==="reconnect-required")).toHaveLength(3);
  expect(f.messages.some(m=>m.type==="reconnect"||m.type==="send")).toBe(false);
  f.editor.querySelector=()=>null;
  f.receive({type:"reconnect",settings:true});
  expect(f.messages.at(-1)).toMatchObject({type:"reconnect",path:"/",draft:"still editing"});
  f.state({task:false,reconnectRequired:false});
  f.window.emit("keydown",event);
  expect(blocked).toBe(3);
});

const switchRequest={type:"model-switch",token:"switch-1",slug:"raccoon/sn-deepseek",effort:"high",path:"/"};
const switchReply={type:"model-switched",token:switchRequest.token,slug:switchRequest.slug,path:"/"};
test("in-place model changes keep text and attachments and wait for Android to release Send",async()=>{
  const calls:any[]=[];
  const f=fixture(undefined,{__codexApplyMobileModel:async(slug:string,effort:string,path:string,current:()=>boolean)=>{
    calls.push([slug,effort,path,current()]);
    return true;
  }});
  f.composer.querySelectorAll=()=>[];
  f.editor.innerText="草稿";
  const attachment={};
  f.editor.querySelector=()=>attachment;
  f.state({reconnectRequired:true});
  let blocked=0;
  const enter={target:f.editor,isTrusted:true,key:"Enter",preventDefault(){blocked++},stopImmediatePropagation(){}};
  f.enqueue(switchRequest);
  f.window.emit("keydown",enter);
  await new Promise<void>(resolve=>setImmediate(resolve));
  expect(calls).toEqual([[switchRequest.slug,"high","/",true]]);
  expect(f.messages.at(-1)).toEqual({...switchReply,ok:true});
  f.window.emit("keydown",enter);
  expect(blocked).toBe(2);
  f.state({reconnectRequired:false});
  f.window.emit("keydown",enter);
  expect(blocked).toBe(2);
  expect(f.editor.innerText).toBe("草稿");
  expect(f.editor.querySelector()).toBe(attachment);
  expect(f.deleted).toEqual([]);
  expect(f.messages.some(m=>m.type==="reconnect"||m.type==="send")).toBe(false);
});

test("model switch refuses busy, unguarded, stale, and noncanonical views without applying a model",()=>{
  for(const kind of ["unlocked","task","voice","reply","upload","route","temporary","submitting"]){
    let calls=0;
    const f=fixture(undefined,{__codexApplyMobileModel:async()=>{calls++;return true}});
    f.composer.querySelectorAll=()=>[];
    if(kind==="submitting"){f.editor.innerText="old prompt";keyEnter(f)}
    f.state({reconnectRequired:kind!=="unlocked",running:kind==="task",chatVoice:kind==="voice"});
    if(kind==="upload")f.document.documentElement.hasAttribute=(key:string)=>key==="data-solnext-uploading";
    if(kind==="reply"){
      const stop=f.document.createElement();stop.dataset.testid="stop-button";f.composer.querySelectorAll=()=>[stop];
    }
    if(kind==="route")f.location.pathname="/thread/other";
    if(kind==="temporary"){
      f.location.pathname="/thread/client-new-thread%3A1234";f.window.emit("popstate");f.flush();
    }
    const path=kind==="temporary"?f.location.pathname:"/";
    f.enqueue({...switchRequest,path});
    expect({kind,calls,result:f.messages.at(-1)}).toEqual({kind,calls:0,result:{...switchReply,path,ok:false}});
  }
});

test("async model commits are fenced by the request, port, conversation and send gate",async()=>{
  for(const kind of ["token","port","path","state","running","cancel","fallback"]){
    const jobs:{current:()=>boolean,finish:(ok:boolean)=>void}[]=[];
    const f=fixture(undefined,{__codexApplyMobileModel:(_:string,__:string,___:string,current:()=>boolean)=>
      new Promise<boolean>(finish=>jobs.push({current,finish}))});
    f.composer.querySelectorAll=()=>[];
    f.state({reconnectRequired:true});
    f.enqueue(switchRequest);
    expect(jobs[0].current()).toBe(true);
    if(kind==="cancel"){
      f.enqueue({type:"model-switch-cancel",token:"previous-token"});
      expect(jobs[0].current()).toBe(true);
      f.enqueue({type:"model-switch-cancel",token:switchRequest.token});
    }
    if(kind==="fallback"){
      f.editor.querySelector=()=>({});
      f.enqueue({...autoReconnect,token:""});
      expect(jobs[0].current()).toBe(true);
      f.enqueue(autoReconnect);
      expect(f.messages.at(-1)).toMatchObject({type:"reconnect-blocked",reason:"attachment"});
    }
    if(kind==="token")f.enqueue({...switchRequest,token:"switch-2"});
    if(kind==="port"){
      const port:any={postMessage:(s:string)=>f.messages.push(JSON.parse(s)),close(){}};
      f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[port]});
      port.onmessage({data:JSON.stringify({type:"state",reconnectRequired:true})});
    }
    if(kind==="path"){
      for(const path of ["/thread/next","/"]){f.location.pathname=path;f.window.emit("popstate");f.flush()}
    }
    if(kind==="state" || kind==="running"){
      f.state({reconnectRequired:kind==="running",running:kind==="running"});
      f.state({reconnectRequired:true});
    }
    expect(jobs[0].current()).toBe(false);
    jobs[0].finish(true);
    await new Promise<void>(resolve=>setImmediate(resolve));
    expect(f.messages.filter(m=>m.type==="model-switched")).toEqual(kind==="port"?[]:[{...switchReply,ok:false}]);
    if(kind==="token"){
      expect(jobs[1].current()).toBe(true);
      jobs[1].finish(true);
      await new Promise<void>(resolve=>setImmediate(resolve));
      expect(f.messages.at(-1)).toEqual({...switchReply,token:"switch-2",ok:true});
    }
  }
});

test("missing or unsuccessful model hooks only notify Android and never trigger a local reload",async()=>{
  for(const hook of [undefined,async()=>false,async()=>{throw new Error("no route")}]){
    const f=fixture(undefined,{__codexApplyMobileModel:hook});
    f.composer.querySelectorAll=()=>[];
    f.state({reconnectRequired:true});
    const start=f.messages.length;
    f.enqueue(switchRequest);
    await new Promise<void>(resolve=>setImmediate(resolve));
    expect(f.messages.slice(start)).toEqual([{...switchReply,ok:false}]);
  }
});

const autoReconnect={type:"reconnect",settings:true,automatic:true,token:"b881a100-8c73-4bff-9ef4-519b0994335f"};
test("automatic model fallback waits for the current draft reply and restoration paint",()=>{
  const f=fixture();
  f.composer.querySelectorAll=()=>[];
  f.window.codexAppendDraft=(text:string)=>{f.editor.innerText=text;return true};
  f.state({reconnectRequired:true});
  const start=f.messages.length;
  f.enqueue(autoReconnect);
  f.enqueue({type:"restore",path:"/",draft:"未发送",rev:12});
  f.enqueue(autoReconnect);
  expect(f.messages.slice(start)).toEqual(Array(2).fill({
    type:"reconnect-blocked",automatic:true,token:autoReconnect.token,reason:"draft",
  }));
  f.flush();
  expect(f.editor.innerText).toBe("未发送");
  expect(f.messages.some(m=>m.type==="reconnect")).toBe(false);
  f.enqueue(autoReconnect);
  expect(f.messages.at(-1)).toEqual({type:"reconnect",automatic:true,token:autoReconnect.token,
    path:"/",rev:13,draft:"未发送"});
  expect(f.deleted).toEqual([]);
  expect(f.messages.some(m=>m.type==="send")).toBe(false);
});

test("automatic model fallback refuses unsafe views silently and never schedules its own retry",()=>{
  for(const [kind,reason] of [
    ["hidden","not-ready"],["temporary","not-ready"],["route","not-ready"],["detached","not-ready"],
    ["ime","composing"],["attachment","attachment"],["upload","attachment"],["task","running"],
    ["reply","running"],["voice","voice"],["dialog","dialog"],["long","long-draft"],
  ]){
    const f=fixture();
    f.composer.querySelectorAll=()=>[];
    f.receive({type:"draft-state",path:"/",present:false});
    f.editor.innerText=kind==="long"?"文".repeat(24001):"未完成的草稿";
    if(kind==="temporary"){
      f.location.pathname="/thread/client-new-thread%3Aanything";f.window.emit("popstate");f.flush();
    }
    if(kind==="route")f.location.pathname="/thread/other";
    if(kind==="detached")f.editor.isConnected=false;
    if(kind==="hidden")f.document.hidden=true;
    if(kind==="ime")f.document.emit("compositionstart",{target:f.editor});
    if(kind==="attachment")f.editor.querySelector=()=>({});
    if(kind==="upload")f.document.documentElement.hasAttribute=(name:string)=>name==="data-solnext-uploading";
    if(kind==="task")f.state({running:true});
    if(kind==="voice")f.state({voiceActive:true});
    if(kind==="dialog")f.document.querySelector=(s:string)=>s.includes("data-sol-dirty")?f.editor:null;
    if(kind==="reply"){
      const stop=f.document.createElement();stop.dataset.testid="stop-button";
      f.composer.querySelectorAll=()=>[stop];
    }
    const start=f.messages.length,created=f.created.length;
    f.enqueue(autoReconnect);
    expect({kind,messages:f.messages.slice(start)}).toEqual({kind,messages:[
      {type:"reconnect-blocked",automatic:true,token:autoReconnect.token,reason},
    ]});
    expect(f.created.length).toBe(created);
    expect(f.deleted).toEqual([]);
    expect(f.frames).toHaveLength(0);
  }
});

test("automatic reconnect never restores a submitted prompt or erases its replacement",()=>{
  for(const edited of [true,false]){
    const f=fixture();
    f.composer.querySelectorAll=()=>[];
    f.location.pathname="/thread/existing";
    f.window.emit("pageshow");f.flush();
    f.receive({type:"restore",path:f.location.pathname,draft:"",rev:5});
    f.editor.innerHTML=f.editor.innerText="第一条";
    keyEnter(f);
    f.enqueue(autoReconnect);
    expect(f.messages.at(-1)).toMatchObject({type:"reconnect-blocked",reason:"submitting"});
    if(edited){
      f.editor.innerHTML=f.editor.innerText="下一条";
      f.document.emit("input",{target:f.editor});
    }
    userReceipt(f,"existing","第一条");
    f.enqueue(autoReconnect);
    expect(f.messages.at(-1)).toMatchObject({type:"reconnect",token:autoReconnect.token,automatic:true,
      path:f.location.pathname,draft:edited?"下一条":""});
    expect(f.messages.some(m=>m.type==="send")).toBe(false);
  }
});

test("a new phone port or a missing token cannot reuse an automatic reconnect handshake",()=>{
  const f=fixture();
  f.composer.querySelectorAll=()=>[];
  f.restore("");
  const start=f.messages.length;
  f.enqueue({...autoReconnect,token:""});
  f.enqueue({...autoReconnect,settings:false});
  expect(f.messages).toHaveLength(start);
  const port:any={postMessage:(s:string)=>f.messages.push(JSON.parse(s)),close(){}};
  f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[port]});
  f.editor.innerText="本地已输入";
  f.document.emit("focusout",{target:f.editor});
  const before=f.messages.length;
  f.enqueue(autoReconnect);
  expect(f.messages).toHaveLength(before);
  port.onmessage({data:JSON.stringify(autoReconnect)});
  expect(f.messages.at(-1)).toMatchObject({type:"reconnect-blocked",reason:"draft"});
});

test("a temporary thread cannot replace the home draft when switching models",()=>{
  const f=fixture();
  f.composer.querySelectorAll=()=>[];
  f.editor.innerText="另一个会话";
  f.location.pathname="/thread/client-new-thread%3A00000000-0000-0000-0000-000000000000";
  f.window.emit("popstate");f.flush();
  f.receive({type:"reconnect",settings:true});
  expect(f.messages.at(-1)?.type).toBe("reconnect-blocked");
  expect(f.messages.some(m=>m.type==="reconnect")).toBe(false);
  f.location.pathname="/thread/actual";
  f.window.emit("popstate");f.flush();
  f.receive({type:"reconnect",settings:true});
  expect(f.messages.at(-1)).toMatchObject({type:"reconnect",path:"/thread/actual",draft:"另一个会话"});
});

test("stop remains a renderer action across a model change, even with an attachment or a stale send marker",()=>{
  const f=fixture();
  const stop=f.document.createElement();
  stop.dataset.testid="stop-button";
  stop.type="submit";
  stop.hasAttribute=(name:string)=>name==="type";
  stop.querySelector=()=>({});
  stop.closest=(selector:string)=>selector==="button"||selector==="[data-codex-phone-primary]"?stop:null;
  f.editor.querySelector=()=>({});
  f.composer.contains=(target:any)=>target===stop || target===f.editor || target===f.composer;
  f.composer.querySelectorAll=()=>[stop];
  let blocked=0;
  const event={target:stop,isTrusted:true,preventDefault(){blocked++},stopImmediatePropagation(){}};
  for(const task of [false,true]){
    f.state({task,reconnectRequired:true});
    f.window.emit("click",event);
    f.window.emit("submit",{...event,target:f.composer,submitter:stop});
  }
  expect(blocked).toBe(0);
  expect(f.messages.some(m=>m.type==="send"||m.type==="reconnect-required")).toBe(false);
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
  expect(f.heroRows()[0].dataset.offerLabel).toBe("GPT-6.3 Astra · 查看价格");
  old.children[0].emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  old.children[1].emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  expect(posted.filter(message=>["open","dismiss-model-offer"].includes(message.type))).toHaveLength(0);
});

test("desktop home mounts 1114 details on the first feed even when the count arrives before the renderer",()=>{
  const f=fixture(undefined,{localStorage:{getItem:(k:string)=>k==="codex.mobile.desktopLayout"?"1":null}});
  f.editor.innerText="原有草稿";
  f.receive({type:"community-counts",downloads:6400,updatedAt:1});
  f.state({modelOffer:"plans"});
  const feed=f.homeFeedComposer();
  feed.getClientRects=()=>[]; // display: contents
  const rows=()=>feed.children.filter((n:any)=>n.dataset.phoneHomeDetails==="");
  expect(rows()).toHaveLength(1);
  const details=rows()[0];
  const bar=details.children.find((n:any)=>n.dataset.phoneHomeCommunity==="");
  const note=details.children.find((n:any)=>n.dataset.phoneWirelessNote==="");
  const offer=details.children.find((n:any)=>n.dataset.phoneModelOffer==="home");
  expect(note.textContent).toContain("无线调试");
  expect(bar.children[0].children[1].textContent).toBe("6,400");
  const tap=(el:any)=>el.emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  tap(bar.children[1]);tap(bar.children[2]);tap(offer.children[0]);
  expect(f.messages.filter(m=>m.type==="open").map(m=>m.page)).toEqual(["community","star","models"]);
  f.receive({type:"community-counts",downloads:6500,updatedAt:2});
  f.window.emit("pageshow");f.flush();
  expect(rows()).toHaveLength(1);
  expect(rows()[0]).toBe(details);
  expect(bar.children[0].children[1].textContent).toBe("6,500");
  expect(f.editor.innerText).toBe("原有草稿");
  expect(f.document.activeElement).toBe(f.editor);
  expect(f.heroRows()).toHaveLength(0);
  f.location.pathname="/thread/abc";
  f.window.emit("popstate");f.flush();
  expect(rows()).toHaveLength(0);
  tap(bar.children[1]);
  expect(f.messages.filter(m=>m.type==="open")).toHaveLength(3);
});

test("desktop home migrates the details block when the feed loads late, without duplicate counts",()=>{
  const f=fixture();
  const layout=f.document.body, closest=f.composer.closest;
  f.composer.closest=(s:string)=>s==='[class~="group/home-composer-layout"]'?layout:closest(s);
  f.receive({type:"desktop-action",name:"desktop"});
  f.receive({type:"community-counts",downloads:1114,updatedAt:1});
  const rows=(el:any)=>el.children.filter((n:any)=>n.dataset.phoneHomeDetails==="");
  expect(rows(layout)).toHaveLength(1);
  const feed=f.homeFeedComposer();
  expect(rows(layout)).toHaveLength(0);
  expect(rows(feed)).toHaveLength(1);
  f.state({preview:true});
  expect(rows(feed)).toHaveLength(0);
  f.state({});
  expect(rows(feed)).toHaveLength(1);
  f.receive({type:"desktop-action",name:"phone"});
  expect(rows(feed)).toHaveLength(0);
  expect(feed.children.filter((n:any)=>n.dataset.phoneHomeCommunity==="")).toHaveLength(1);
});

test("home uses only native downloads and updates the number without disturbing the draft or buttons",()=>{
  const f=fixture();
  const feed=f.homeFeedComposer();
  const bar=feed.children.find((n:any)=>n.dataset.phoneHomeCommunity==="");
  const row=()=>bar.children.find((n:any)=>n.dataset.phoneCommunityCounts==="");
  const buttons=[...bar.children];
  f.editor.innerText="继续写";
  const sent=f.wire.length;
  const send=(downloads:any,updatedAt:any)=>f.receive({type:"community-counts",downloads,users:123,updatedAt});
  expect(row()).toBeUndefined();
  send(6400,100);
  const first=row();
  expect(first.children.map((n:any)=>n.textContent.trim())).toEqual(["全球动态实时用户总数：","6,400"]);
  send(0,101);
  expect(row()).toBe(first);
  expect(first.children[1].textContent).toBe("0");
  send(9000,100);
  for(const invalid of [-1,1.5,"7000",true,{},undefined,Number.MAX_SAFE_INTEGER+1])send(invalid,103);
  send(500,"bad");
  expect(first.children[1].textContent).toBe("0");
  send(1234567890123,102);
  expect(first.children[1].textContent).toBe("1,234,567,890,123");
  send(null,104);
  send(100,103);
  expect(row()).toBeUndefined();
  expect(bar.children).toEqual(buttons);
  expect(f.document.activeElement).toBe(f.editor);
  expect(f.editor.innerText).toBe("继续写");
  expect(f.wire.length).toBe(sent);
});

test("download totals follow home visibility, locale and the current private phone port",()=>{
  const f=fixture();
  const send=(downloads:number)=>f.receive({type:"community-counts",downloads,updatedAt:downloads});
  send(8000);
  const feed=f.homeFeedComposer("en-US");
  const row=()=>feed.children.find((n:any)=>n.dataset.phoneHomeCommunity==="")?.children
    .find((n:any)=>n.dataset.phoneCommunityCounts==="");
  expect(row().children.map((n:any)=>n.textContent.trim())).toEqual(["Live global user count:","8,000"]);
  f.state({preview:true});
  expect(row()).toBeUndefined();
  f.state({});
  expect(row().children[1].textContent).toBe("8,000");
  f.location.pathname="/thread/abc";
  f.window.emit("popstate");f.flush();
  send(8100);
  expect(row()).toBeUndefined();
  f.document.documentElement.lang="zh-TW";
  f.location.pathname="/";
  f.window.emit("popstate");f.flush();
  expect(row().children[1].textContent).toBe("8,100");
  expect(row().children.length).toBe(2);
  const next:any={postMessage(){},close(){}};
  f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[next]});
  send(9900);
  expect(row()).toBeUndefined();
  next.onmessage({data:JSON.stringify({type:"community-counts",downloads:2,updatedAt:1})});
  expect(row().children[1].textContent).toBe("2");
});

test("home without a feed places one compact download row outside the composer",()=>{
  const f=fixture();
  const layout=f.document.body;
  const closest=f.composer.closest;
  f.composer.closest=(s:string)=>s==='[class~="group/home-composer-layout"]'?layout:closest(s);
  f.receive({type:"community-counts",downloads:30,updatedAt:1});
  const rows=()=>layout.children.filter((n:any)=>n.dataset.phoneCommunityCounts==="");
  expect(rows()).toHaveLength(1);
  expect(rows()[0].getAttribute("style")).toContain("flex:0 0 auto");
  f.state({});
  expect(rows()).toHaveLength(1);
  f.homeFeedComposer();
  expect(rows()).toHaveLength(0);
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

test("a delayed native restore cannot resurrect a sent or erased draft",()=>{
  const f=fixture();
  const restored:string[]=[];
  f.window.codexAppendDraft=(text:string)=>{restored.push(text);return true};
  f.editor.innerText="刚才的问题";
  f.document.emit("focusout",{target:f.editor});
  const saved=f.messages.filter(m=>m.type==="checkpoint").at(-1);
  f.editor.innerText="";
  f.editorChanged();
  const empty=f.messages.filter(m=>m.type==="checkpoint").at(-1);
  expect(empty.rev).toBeGreaterThan(saved.rev);
  for(const rev of [saved.rev,0,empty.rev]){
    f.receive({type:"restore",path:"/",rev,draft:saved.draft});
  }
  expect(restored).toEqual([]);
});

test("a native restore queued just before desktop clears the sent message is retired in the same frame",()=>{
  const f=fixture();
  f.location.pathname="/thread/same";
  f.window.emit("pageshow");f.flush();
  const restored:string[]=[];
  f.window.codexAppendDraft=(text:string)=>{restored.push(text);return true};
  f.editor.innerText=f.editor.innerHTML="已经发送";
  keyEnter(f);
  f.enqueue({type:"restore",path:"/thread/same",rev:7,draft:"已经发送"});
  f.editor.innerText=f.editor.innerHTML="";
  f.editorChanged();
  f.flush();
  expect(restored).toEqual([]);
  expect(f.messages.filter(m=>m.type==="checkpoint").at(-1)).toMatchObject({path:"/thread/same",rev:8,draft:""});
});

test("a temporary desktop thread must not request, restore or overwrite the home draft",()=>{
  const f=fixture();
  const restored:string[]=[];
  f.window.codexAppendDraft=(text:string)=>{restored.push(text);return true};
  f.location.pathname="/thread/client-new-thread%3A00000000-0000-0000-0000-000000000000";
  f.window.emit("pageshow");f.flush();
  f.receive({type:"restore",path:"/",rev:3,draft:"首页草稿"});
  f.document.emit("focusout",{target:f.editor});
  expect(restored).toEqual([]);
  expect(f.messages.filter(m=>["path-change","checkpoint"].includes(m.type))).toEqual([]);
  f.location.pathname="/thread/actual";
  f.window.emit("pageshow");f.flush();
  expect(f.messages.filter(m=>m.type==="path-change")).toEqual([{type:"path-change",path:"/thread/actual"}]);
});

function userReceipt(f:ReturnType<typeof fixture>,threadId:string,text:string,hostId="local",itemId="item",method="item/started",turnId="turn"){
  f.window.emit("message",{source:f.window,origin:f.location.origin,data:{
    type:"mcp-notification",hostId,method,
    params:{threadId,turnId,item:{type:"userMessage",id:itemId,content:[{type:"text",text}]}},
  }});
}

test("only a trusted gesture on the interrupted last turn can fill an empty draft, never replay a request",()=>{
  for(const scenario of ["live","stream","gateway","timeout","older","resolved","quoted","other","untrusted","navigated","attachment","draft","busy","stale"]){
    const f=fixture();
    const path="/thread/qa";
    f.location.pathname=path;
    const parent:any=f.document.createElement(),item:any=f.document.createElement();
    item.parentElement=parent;
    item.textContent=scenario==="gateway"?"unexpected status 502 Bad Gateway: private details":
      scenario==="timeout"?"request timed out":scenario==="other"?"Here is a request timed out example":
      "stream disconnected before completion: private details";
    const live=scenario==="live"||scenario==="gateway";
    const key=live?"activity-agent-activity-standalone:":scenario==="quoted"?"message-":"system-error";
    const row={
      matches:(s:string)=>s==='[data-transcript-key^="'+key+'"]',
      querySelector:(s:string)=>s.endsWith("aside.relative.isolate .text-pretty > span.wrap-anywhere") &&
        s.includes("[data-local-conversation-item-target-ids]")===live?item:null,
    };
    const normal={querySelectorAll:()=>[] as any[]};
    const turn={querySelectorAll:(s:string)=>s!=="[data-transcript-key]"?[]:
      scenario==="resolved"?[row,{matches:()=>false}]:[row]};
    const turns=scenario==="older"?[turn,normal]:[turn];
    const main={querySelector:()=>f.header,querySelectorAll:(s:string)=>s==="[data-turn-key]"?turns:[]};
    f.composer.closest=(s:string)=>s==="main"?main:null;
    f.composer.querySelectorAll=(s:string)=>scenario==="busy"&&s.includes("stop-button")?[Object.assign(f.document.createElement(),{dataset:{testid:"stop-button"}})]:[];
    const drafts:string[]=[];
    f.window.codexAppendDraft=(text:string,el:any)=>{
      expect(el).toBe(f.editor);
      el.innerText=text;drafts.push(text);return true;
    };
    f.window.emit("pageshow");f.flush();
    if(["older","other","quoted","resolved"].includes(scenario)){
      expect(parent.children).toHaveLength(0);continue;
    }
    expect(parent.children).toHaveLength(2);
    const notices=f.messages.filter((m:any)=>m.type==="chat-diagnostic");
    expect(notices).toHaveLength(1);
    expect(JSON.stringify(notices)).not.toContain("private details");
    if(scenario==="gateway")expect(notices[0]).toEqual({type:"chat-diagnostic",code:"chat_http",status:502});
    const action=parent.children[0];
    const diagnostic=parent.children[1];
    diagnostic.onclick({isTrusted:false});
    expect(f.messages.filter((m:any)=>m.page==="diagnostics")).toHaveLength(0);
    if(scenario==="gateway"){
      diagnostic.onclick({isTrusted:true});
      expect(f.messages.filter((m:any)=>m.page==="diagnostics")).toEqual([{type:"open",page:"diagnostics"}]);
    }
    if(scenario==="navigated")f.location.pathname="/thread/b";
    if(scenario==="attachment")f.editor.querySelector=(s:string)=>s.includes("img")?{}:null;
    if(scenario==="draft")f.editor.innerText="existing";
    if(scenario==="stale")turns.push(normal);
    const initial=f.messages.length;
    for(let i=0;i<2;i++)action.onclick({isTrusted:scenario!=="untrusted"});
    expect(drafts).toHaveLength(["live","stream","gateway","timeout"].includes(scenario)?1:0);
    expect(drafts.join("")).not.toContain("private details");
    if(scenario==="draft")expect(f.editor.innerText).toBe("existing");
    expect(f.messages.slice(initial).filter(m=>m.type!=="checkpoint")).toEqual([]);
  }
});

test("live inline and restored stream interruptions retain private diagnostics and require a manual draft gesture",()=>{
  const i18n=require("../android/i18n.js");
  const translated="回复中断，部分操作可能已执行。请先核对进度，再决定是否继续。";
  for(const kind of ["inline","history","raw","older","quote","reconnecting"]){
    const f=fixture(undefined,{__codexMobileI18n:i18n});
    f.document.documentElement.lang="en-US";
    f.location.pathname="/thread/active";
    const host=f.document.createElement(),item=f.document.createElement();
    item.parentElement=host;
    const marked=!["raw","reconnecting"].includes(kind);
    item.textContent=marked?i18n.t(translated,"en-US"):kind==="raw"?"stream closed before response.completed":"Reconnecting 1/5";
    item.hasAttribute=(name:string)=>marked && name==="data-codex-phone-interrupted";
    const key=kind==="inline"?"activity-agent-activity-standalone:":kind==="quote"?"user-message":"system-error";
    const row={matches:(s:string)=>s==='[data-transcript-key^="'+key+'"]',
      querySelector:(s:string)=>s===(marked?"span[data-codex-phone-interrupted]":"aside.relative.isolate .text-pretty > span.wrap-anywhere")?item:null};
    const turns=[{querySelectorAll:()=>[row]}];
    if(kind==="older")turns.push({querySelectorAll:()=>[]});
    const main={querySelector:()=>f.header,querySelectorAll:()=>turns};
    f.composer.closest=(s:string)=>s==="main"?main:null;
    f.composer.querySelectorAll=()=>[];
    const drafts:string[]=[];
    f.window.codexAppendDraft=(text:string)=>{drafts.push(text);return true};
    for(let i=0;i<2;i++){f.window.emit("pageshow");f.flush()}
    const signals=f.messages.filter(m=>m.type==="chat-diagnostic" || m.type==="send");
    expect(drafts).toEqual([]);
    if(["older","quote","reconnecting"].includes(kind)){
      expect(signals).toEqual([]);expect(host.children).toEqual([]);continue;
    }
    expect(signals).toEqual([{type:"chat-diagnostic",code:"chat_interrupted",status:0}]);
    const [action,logs]=host.children;
    expect(action.textContent).toBe("Draft a follow-up");
    expect(logs.textContent).toBe("Diagnostics");
    action.onclick({isTrusted:false});
    expect(drafts).toEqual([]);
    action.onclick({isTrusted:true});
    expect(drafts).toEqual(["Check the previous results and continue only the unfinished work."]);
    expect(f.messages.some(m=>m.type==="send")).toBe(false);
  }
});

test("recycled denial cards allow only trusted model settings gestures and never replay old drafts",()=>{
  for(const live of [false,true]){
    const f=fixture();
    f.location.pathname="/thread/active";
    const host=f.document.createElement(),item=f.document.createElement();
    item.parentElement=host;
    item.hasAttribute=(key:string)=>item.getAttribute(key)!=null;
    item.textContent="private diagnostic http://127.0.0.1:1234";
    const key=live?"activity-agent-activity-standalone:":"system-error";
    const row={matches:(s:string)=>s==='[data-transcript-key^="'+key+'"]',
      querySelector:(s:string)=>s==="span[data-codex-phone-problem]"?item:null};
    const turns=[{querySelectorAll:()=>[row]}];
    const main={querySelector:()=>f.header,querySelectorAll:()=>turns};
    f.composer.closest=(s:string)=>s==="main"?main:null;
    f.composer.querySelectorAll=()=>[];
    const drafts:string[]=[];
    f.window.codexAppendDraft=(text:string)=>{drafts.push(text);return true};
    const sync=()=>{f.window.emit("pageshow");f.flush()};
    item.setAttribute("data-codex-phone-problem","timeout");
    item.setAttribute("data-codex-phone-interrupted","");
    sync();
    const [action]=host.children;
    expect(host.children.length).toBe(2);
    const notices=()=>f.messages.filter(m=>m.type==="chat-diagnostic"||m.type==="send");
    expect(notices()).toEqual([{type:"chat-diagnostic",code:"chat_timeout",status:0}]);
    let stale:any;
    for (const [kind,code] of [["auth",401],["access",403],["forbidden",403],["model",403],["quota",429],["limit",429],["local",0],["unknown",0],["stopped",409],["tool",0]] as const){
      item.setAttribute("data-codex-phone-problem",kind);
      item.setAttribute("data-codex-phone-status",String(code));
      item.removeAttribute("data-codex-phone-interrupted");
      action.onclick({isTrusted:true});
      const before=notices().length;
      sync();sync();
      expect(notices()).toHaveLength(before+1);
      expect(notices().at(-1)).toEqual({type:"chat-diagnostic",code:code?"chat_http":"chat_error",status:code});
      const configure=["auth","access","forbidden","model","quota"].includes(kind);
      expect(host.children).toHaveLength(configure?2:1);
      const opens=()=>f.messages.filter(m=>m.type==="open" && m.page==="models");
      const count=opens().length;
      stale?.onclick({isTrusted:true});
      expect(opens()).toHaveLength(count);
      if(configure){
        const settings=host.children[0];
        settings.onclick({isTrusted:false});
        f.location.pathname="/thread/other";
        settings.onclick({isTrusted:true});
        f.location.pathname="/thread/active";
        expect(opens()).toHaveLength(count);
        settings.onclick({isTrusted:true});
        expect(opens().slice(count)).toEqual([{type:"open",page:"models"}]);
        stale=settings;
      }
      expect(drafts).toHaveLength(0);
      expect(f.messages.some(m=>m.type==="send")).toBe(false);
    }
  }
});

test("regular chat only clears unchanged text after its own local user message is accepted",()=>{
  for(const kind of ["enter","click","edit","undo","composition","attachment","navigate","other","different","remote"]){
    const f=fixture();
    f.location.pathname="/thread/a";
    f.window.emit("pageshow");f.flush();
    const el=f.editor;
    el.innerHTML=el.innerText="帮我查订单";
    f.document.emit("focusout",{target:el});
    if(kind==="click"){
      const btn={ariaLabel:"发送",closest:(sel:string)=>sel==="button"?btn:null};
      f.composer.contains=(node:any)=>node===btn || node===el;
      f.window.emit("click",{isTrusted:true,target:btn});
    }else expect(keyEnter(f)).toEqual({prevented:false,stopped:false});
    expect(f.deleted).toEqual([]);
    if(kind==="edit" || kind==="undo"){
      el.innerHTML=el.innerText="下一条";
      f.document.emit("input",{target:el});
      if(kind==="undo")el.innerHTML=el.innerText="帮我查订单";
    }
    if(kind==="composition")f.document.emit("compositionstart",{target:el});
    if(kind==="attachment")el.querySelector=()=>({});
    if(kind==="navigate")f.location.pathname="/thread/b";
    userReceipt(f,kind==="other"?"b":"a",kind==="different"?"另一个问题":"帮我查订单",kind==="remote"?"remote":"local");
    const accepted=kind==="enter" || kind==="click";
    expect({kind,deleted:f.deleted}).toEqual({kind,deleted:accepted?["delete"]:[]});
    expect(f.messages.some(m=>m.type==="send")).toBe(false);
    if(accepted)expect(f.messages.filter(m=>m.type==="checkpoint").at(-1)).toMatchObject({path:"/thread/a",draft:""});
  }
});

test("identical rapid resubmissions keep the new draft when receipts cannot identify the gesture",()=>{
  const f=fixture();
  f.location.pathname="/thread/a";
  f.window.emit("pageshow");f.flush();
  const el=f.editor;
  el.innerText=el.innerHTML="同一句问题";
  keyEnter(f);
  // The renderer clears the accepted text before its notification reaches us.
  el.innerText=el.innerHTML="";
  f.editorChanged();
  el.innerText=el.innerHTML="同一句问题";
  f.document.emit("input",{target:el});
  keyEnter(f);
  userReceipt(f,"a","同一句问题","local","item-1","item/started","turn-1");
  userReceipt(f,"a","同一句问题","local","item-1","item/completed","turn-1");
  expect(f.deleted).toEqual([]);
  expect(el.innerText).toBe("同一句问题");
  // A second distinct receipt still cannot disambiguate the overlapping sends.
  userReceipt(f,"a","同一句问题","local","item-2","item/started","turn-2");
  expect(f.deleted).toEqual([]);
  expect(el.innerText).toBe("同一句问题");
});

test("started and completed notifications for one item only acknowledge one draft once",()=>{
  const f=fixture();
  f.location.pathname="/thread/a";
  f.window.emit("pageshow");f.flush();
  f.editor.innerText=f.editor.innerHTML="确认后清除";
  keyEnter(f);
  userReceipt(f,"a","确认后清除","local","item-1","item/started","turn-1");
  userReceipt(f,"a","确认后清除","local","item-1","item/completed","turn-1");
  expect(f.deleted).toEqual(["delete"]);
});

test("separate same-text sends can clear after the first acknowledgement retires",()=>{
  const f=fixture();
  f.location.pathname="/thread/a";
  f.window.emit("pageshow");f.flush();
  const el=f.editor;
  el.innerText=el.innerHTML="逐条确认";
  keyEnter(f);
  el.innerText=el.innerHTML="";
  f.editorChanged();
  userReceipt(f,"a","逐条确认","local","item-1","item/started","turn-1");
  el.innerText=el.innerHTML="逐条确认";
  f.document.emit("input",{target:el});
  keyEnter(f);
  userReceipt(f,"a","逐条确认","local","item-2","item/started","turn-2");
  expect(f.deleted).toEqual(["delete"]);
});

test("a new WebView port retires stale chat receipts before restored draft can be cleared",()=>{
  const f=fixture();
  f.location.pathname="/thread/a";
  f.window.emit("pageshow");f.flush();
  f.editor.innerText=f.editor.innerHTML="旧会话文字";
  keyEnter(f);
  const next:any={postMessage(){},close(){}};
  f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[next]});
  f.editor.innerText=f.editor.innerHTML="重连后重新输入";
  f.document.emit("input",{target:f.editor});
  userReceipt(f,"a","旧会话文字","local","old-item","item/started","old-turn");
  expect(f.deleted).toEqual([]);
  expect(f.editor.innerText).toBe("重连后重新输入");
});

test("a receipt on another thread cannot consume a current identical draft candidate",()=>{
  const f=fixture();
  f.location.pathname="/thread/a";
  f.window.emit("pageshow");f.flush();
  f.editor.innerText=f.editor.innerHTML="同样的内容";
  keyEnter(f);
  f.location.pathname="/thread/b";
  f.window.emit("pageshow");f.flush();
  f.editor.innerText=f.editor.innerHTML="同样的内容";
  keyEnter(f);
  userReceipt(f,"a","同样的内容","local","item-a","item/started","turn-a");
  expect(f.deleted).toEqual([]);
  userReceipt(f,"b","同样的内容","local","item-b","item/started","turn-b");
  expect(f.deleted).toEqual(["delete"]);
});

test("first-message receipt clears only its home backup across either order of navigation and receipt",()=>{
  for(const kind of ["before","after","next-edit","other-thread","home-edit"]){
    const f=fixture();
    f.editor.innerHTML=f.editor.innerText="第一次发送";
    f.document.emit("focusout",{target:f.editor});
    keyEnter(f);
    if(kind==="home-edit"){
      f.editor.innerHTML=f.editor.innerText="留在首页的新内容";
      f.document.emit("input",{target:f.editor});
      f.document.emit("focusout",{target:f.editor});
    }
    if(kind==="before")userReceipt(f,"actual","第一次发送");
    expect(f.deleted).toEqual([]);
    f.location.pathname="/thread/client-new-thread%3A00000000-0000-0000-0000-000000000000";
    f.window.emit("pageshow");f.flush();
    f.location.pathname="/thread/actual";
    f.window.emit("pageshow");f.flush();
    if(kind==="next-edit"){
      f.editor.innerHTML=f.editor.innerText="第二条";
      f.document.emit("input",{target:f.editor});
    }
    if(kind!=="before")userReceipt(f,kind==="other-thread"?"other":"actual","第一次发送");
    expect(f.deleted).toEqual([]);
    const home=f.messages.filter(m=>m.type==="checkpoint" && m.path==="/");
    expect(home.at(-1).draft).toBe(kind==="other-thread"?"第一次发送":kind==="home-edit"?"留在首页的新内容":"");
  }
});

test("a confirmed home share stays retired when an older native restore lands after returning",()=>{
  const f=fixture();
  const text="请核对屏幕上的选项";
  const appended:string[]=[];
  f.window.codexAppendDraft=(value:string,el:any)=>{
    appended.push(value);
    el.innerText=el.innerHTML=value;
    return true;
  };
  f.receive({type:"quote",id:"shared",path:"/",text});
  const home=()=>f.messages.filter(m=>m.type==="checkpoint" && m.path==="/").at(-1);
  const backup=home();
  expect(backup.draft).toBe(text);
  const btn={ariaLabel:"发送",closest:(sel:string)=>sel==="button"?btn:null};
  f.composer.contains=(node:any)=>node===btn || node===f.editor;
  f.window.emit("click",{isTrusted:true,target:btn});
  f.editor.innerText=f.editor.innerHTML="";
  f.location.pathname="/thread/new";
  f.window.emit("pageshow");f.flush();
  userReceipt(f,"new",text+"\n");
  const retired=home();
  expect(retired.draft).toBe("");
  expect(retired.rev).toBeGreaterThan(backup.rev);
  f.location.pathname="/";
  f.window.emit("pageshow");f.flush();
  f.receive({...backup,type:"restore",present:true});
  f.receive({...retired,type:"restore",present:true});
  expect(appended).toEqual([text]);
  expect(f.editor.innerText).toBe("");
  f.receive({type:"restore",path:"/",rev:retired.rev+1,draft:"下一条未发送的草稿",present:true});
  expect(f.editor.innerText).toBe("下一条未发送的草稿");
  f.editor.innerText=f.editor.innerHTML="";
  const next:any={postMessage(){},close(){}};
  f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[next]});
  next.onmessage({data:JSON.stringify({type:"restore",path:"/",rev:backup.rev,draft:"新连接上的草稿",present:true})});
  f.flush();
  expect(f.editor.innerText).toBe("新连接上的草稿");
  expect(f.deleted).toEqual([]);
});

test("a slow first reply keeps only an acknowledged home send in the same temporary thread",()=>{
  for(const scenario of ["receipt","early","unconfirmed","other","other-temp","return-home","edited","duplicate","no-navigation-api","bound","legacy-bound"]){
    let now=0,id=0,route=()=>{};
    const timers=new Map<number,{at:number,fn:Function}>();
    const f=fixture({now:()=>now,
      setTimeout(fn:Function,ms:number){timers.set(++id,{at:now+ms,fn});return id},
      clearTimeout(id:number){timers.delete(id)},
    },["no-navigation-api","legacy-bound"].includes(scenario)?{}:{navigation:{addEventListener(type:string,fn:()=>void){
      if(type==="currententrychange")route=fn;
    }}});
    const home=()=>f.messages.filter(m=>m.type==="checkpoint"&&m.path==="/").at(-1);
    const value="检查当前界面";
    const temporary="/thread/client-new-thread%3A00000000-0000-0000-0000-000000000000";
    const navigate=(path:string)=>{
      f.location.pathname=path;
      if(!f.window.navigation)f.window.emit("pageshow");
      else route();
      f.flush();
    };
    f.window.codexAppendDraft=(value:string,el:any)=>{el.innerText=el.innerHTML=value;return true};
    f.receive({type:"quote",id:"share",path:"/",text:value});
    const btn={ariaLabel:"发送",closest:(sel:string)=>sel==="button"?btn:null};
    f.composer.contains=(node:any)=>node===btn || node===f.editor;
    f.window.emit("click",{isTrusted:true,target:btn});
    if(scenario==="duplicate")f.window.emit("click",{isTrusted:true,target:btn});
    if(scenario==="edited"){
      f.editor.innerText=f.editor.innerHTML="新的问题";
      f.document.emit("input",{target:f.editor});
      f.document.emit("focusout",{target:f.editor});
    }
    if(scenario==="early")userReceipt(f,"actual",value);
    f.editor.innerText=f.editor.innerHTML="";
    navigate(temporary);
    f.window.emit("pageshow");f.flush();
    if(scenario!=="early"&&scenario!=="unconfirmed")userReceipt(f,"actual",value);
    if(scenario==="other-temp")navigate(temporary.slice(0,-1)+"1");
    if(scenario==="return-home")navigate("/");
    if(scenario==="legacy-bound")f.location.pathname="/thread/actual";
    if(scenario==="bound"){
      navigate("/thread/actual");
      expect(home().draft).toBe("");
    }
    now=36000;
    for(const [id,t] of [...timers])if(t.at<=now){timers.delete(id);t.fn()}
    if(scenario==="bound"||scenario==="legacy-bound"){
      expect(home().draft).toBe("");
      continue;
    }
    expect(home().draft).toBe(scenario==="edited"?"新的问题":value);
    if(scenario==="unconfirmed")userReceipt(f,"actual",value);
    navigate(scenario==="other"?"/thread/different":"/thread/actual");
    const accepted=["receipt","early","no-navigation-api"].includes(scenario);
    expect({scenario,draft:home().draft}).toEqual({scenario,draft:accepted?"":scenario==="edited"?"新的问题":value});
    expect(f.deleted).toEqual([]);
  }
});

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

function todoPillFixture(){
  const f=fixture();
  f.flush();
  const hover:any[]=[];
  const pill=f.document.createElement(),label=f.document.createElement(),ring=f.document.createElement();
  pill.dataset.state="closed";
  pill.contains=(node:any)=>node===pill || node===label || node===ring;
  pill.querySelector=(q:string)=>q===":scope > svg.text-chart-blue + span.whitespace-nowrap.tabular-nums"?label:null;
  pill.dispatchEvent=(event:any)=>hover.push([event.type,event.pointerType,event.clientX,event.clientY]);
  label.closest=ring.closest=(q:string)=>q==='span.cursor-interaction[data-state][tabindex="0"]'?pill:
    q===composerSelector?f.composer:null;
  const touch={target:label,isTrusted:true,isPrimary:true,button:0,pointerType:"touch",pointerId:14,
    clientX:180,clientY:290,detail:1};
  return {f,pill,ring,label,hover,touch};
}

test("tap the native todo pill with the keyboard open, close and re-open from the ring",()=>{
  const {f,pill,ring,hover,touch}=todoPillFixture();
  for(const [target,wasOpen] of [[touch.target,false],[touch.target,true],[ring,false]] as const){
    pill.dataset.state=wasOpen?"delayed-open":"closed";
    const tap={...touch,target};
    f.document.emit("pointerdown",tap);
    // Native Radix may already have dismissed the tooltip by click time.
    pill.dataset.state="closed";
    let prevented=false;
    f.document.emit("mousedown",{...tap,preventDefault(){prevented=true}});
    expect(prevented).toBe(true);
    f.document.emit("click",tap);
    expect(hover).toEqual([]);
    f.flush();
    expect(hover.splice(0)).toEqual(wasOpen?[]:[["pointerout","mouse",180,290],["pointermove","mouse",180,290]]);
  }
  expect(f.document.activeElement).toBe(f.editor);
  expect(f.messages.some(m=>m.type==="composer-focus" || m.type==="send")).toBe(false);
});

test("todo tap adapter skips mouse, keyboard, synthetic, cancelled and stale interactions",()=>{
  for(const scenario of ["mouse","keyboard","script","cancel","replaced","opened","ordinary tooltip"]){
    const {f,pill,hover,touch}=todoPillFixture();
    if(scenario==="mouse")touch.pointerType="mouse";
    if(scenario==="keyboard")touch.detail=0;
    if(scenario==="script")touch.isTrusted=false;
    if(scenario==="ordinary tooltip")pill.querySelector=()=>null;
    f.document.emit("pointerdown",touch);
    if(scenario==="cancel")f.document.emit("pointercancel",touch);
    f.document.emit("click",touch);
    if(scenario==="replaced")pill.isConnected=false;
    if(scenario==="opened")pill.dataset.state="instant-open";
    f.flush();
    expect(hover).toEqual([]);
  }
});

test("the first touch binds the chat editor before asking Android for its IME, even at startup",()=>{
  const f=fixture({setTimeout,clearTimeout,now:()=>4});
  f.document.activeElement=f.document.body;
  const focus=f.editor.focus;
  let focused=0;
  f.editor.focus=()=>{
    expect(f.messages.some(m=>m.type==="composer-focus")).toBe(false);
    focused++;focus();
    f.document.emit("focusin",{target:f.editor});
  };
  const line={closest:(s:string)=>s.includes("contenteditable")?f.editor:s===composerSelector?f.composer:null};
  const touch={target:line,isTrusted:true,pointerType:"touch",isPrimary:true,button:0};
  f.document.emit("pointerdown",{...touch,isTrusted:false});
  expect(focused).toBe(0);
  f.document.emit("pointerdown",touch);
  expect(f.document.activeElement).toBe(f.editor);
  f.document.emit("click",touch);
  expect(focused).toBe(1);
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(1);
});

test("while a task runs, a touch on empty composer padding binds the field before opening the IME",()=>{
  const f=fixture({setTimeout,clearTimeout,now:()=>4});
  f.state({running:true});
  f.document.activeElement=f.document.body;
  const target={closest:(s:string)=>s===composerSelector?f.composer:null};
  const touch={target,isTrusted:true,pointerType:"touch",isPrimary:true,button:0};
  const focus=f.editor.focus;
  f.editor.focus=()=>{
    expect(f.messages.some(m=>m.type==="composer-focus")).toBe(false);
    focus();
  };
  f.document.emit("pointerdown",touch);
  expect(f.document.activeElement).toBe(f.editor);
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(1);
  f.editor.closest=(s:string)=>s.includes("contenteditable")?f.editor:null;
  for (const isTrusted of [false,true,true])f.document.emit("input",{target:f.editor,isTrusted});
  expect(f.messages.filter(m=>m.type==="composer-typing")).toHaveLength(1);
  expect(f.messages.some(m=>m.type==="send")).toBe(false);
});

test("a tapped composer gets one focus repair for a replaced editor but never steals another gesture",()=>{
  for(const scenario of ["replace","route","gesture","other","hidden","dialog"]){
    const f=fixture();
    f.state({running:true});
    f.editor.closest=(s:string)=>s===composerSelector?f.composer:s.includes("contenteditable")?f.editor:null;
    f.editor.matches=(s:string)=>s.includes("data-codex-composer]");
    const touch={target:f.editor,isTrusted:true,pointerType:"touch",isPrimary:true,button:0,detail:1};
    f.document.emit("pointerdown",touch);
    f.document.emit("click",touch);
    const replacement=f.document.createElement();
    let focused=0;
    replacement.focus=()=>{focused++;f.document.activeElement=replacement};
    f.editor.isConnected=false;
    f.document.activeElement=f.document.body;
    f.composer.querySelector=(s:string)=>s.includes("contenteditable")?replacement:null;
    if(scenario==="route")f.location.pathname="/thread/b";
    if(scenario==="gesture")f.document.emit("pointerdown",{...touch,target:f.document.body});
    if(scenario==="other")f.document.activeElement=f.document.createElement();
    if(scenario==="hidden")f.document.hidden=true;
    if(scenario==="dialog")f.dialogInTurn(f.document.body,true);
    f.flush();
    expect(focused).toBe(scenario==="replace"?1:0);
    expect(f.messages.some(m=>m.type==="send")).toBe(false);
  }
});

test("a delayed task acknowledgement cannot blur the active field or steal focus from a new input",()=>{
  for(const other of [false,true]){
    const f=fixture();
    f.state({task:true,running:true});
    f.editor.innerText=f.editor.innerHTML="记录这条";
    keyEnter(f);
    const sent=f.messages.find(m=>m.type==="send");
    f.editor.blur=()=>{throw Error("must not dismiss an active keyboard")};
    if(other)f.document.activeElement={closest:(s:string)=>s.includes("textarea")?{}:null};
    const current=f.document.activeElement;
    f.receive({type:"resolved",id:sent.id,accepted:true});
    expect(f.document.activeElement).toBe(current);
    expect(f.deleted).toEqual(other?[]:["delete"]);
  }
});

test("physical and IME Enter go through the editor once, Shift inserts a line, candidates never submit",()=>{
  const f=fixture();
  f.editor.innerText="中文";
  const events=runInNewContext("("+androidComposerKeys+")",{
    KeyboardEvent:class {constructor(type:string,fields:any){Object.assign(this,{type},fields)}},
  })(()=>false,()=>false);
  const commands:string[]=[];
  let focused=true, editor=true;
  const view={
    editable:true, composing:false, dom:{hasAttribute:(name:string)=>editor&&name==="data-codex-composer"},
    hasFocus:()=>focused,
    someProp(name:string,fn:Function) {
      expect(name).toBe("handleKeyDown");
      return fn((_:any,e:any)=>{
        if(!e.repeat)commands.push(e.shiftKey?"newline":e.key);
        return true;
      });
    },
  };
  function fire(type:string,timeStamp:number,overrides:object={}){
    let stopped=false;
    const e={isTrusted:true,target:f.editor,key:"Enter",keyCode:13,cancelable:true,
      inputType:"insertParagraph",timeStamp,defaultPrevented:false,
      stopImmediatePropagation(){stopped=true},stopPropagation(){stopped=true},
      preventDefault(){this.defaultPrevented=true},...overrides};
    f.window.emit(type,e);
    if(!stopped)events[type](view,e);
    return [stopped,e.defaultPrevented];
  }
  expect(fire("keydown",100)).toEqual([true,true]);
  expect(fire("beforeinput",102)).toEqual([true,true]);
  expect(commands).toEqual(["Enter"]);
  expect(fire("keydown",220,{shiftKey:true})).toEqual([true,true]);
  fire("beforeinput",221,{inputType:"insertLineBreak"});
  expect(fire("keydown",250,{repeat:true})).toEqual([true,true]);
  expect(commands).toEqual(["Enter","newline"]);
  f.document.emit("compositionstart",{target:f.editor});
  expect(fire("keydown",400,{keyCode:229})).toEqual([true,false]);
  expect(fire("beforeinput",401,{isComposing:true})).toEqual([true,false]);
  f.document.emit("compositionend",{target:f.editor,timeStamp:411});
  expect(fire("beforeinput",420)).toEqual([true,true]);
  expect(commands).toEqual(["Enter","newline"]);
  for(const inputType of ["insertParagraph","insertLineBreak","insertText"])
    expect(fire("beforeinput",501,{inputType,data:"\n"})).toEqual([true,true]);
  expect(commands).toEqual(["Enter","newline","Enter","Enter","Enter"]);
  for(const props of [{isTrusted:false},{cancelable:false},{inputType:"insertFromPaste",data:"\n"}])
    expect(fire("beforeinput",600,props)).toEqual([false,false]);
  view.composing=true;fire("beforeinput",700);view.composing=false;
  focused=false;fire("keydown",800);focused=true;
  editor=false;fire("keydown",900);
  expect(commands).toHaveLength(5);
  expect(f.messages.some(m=>m.type==="send")).toBe(false);
});

test("a soft Enter in task mode cannot leak to chat or resend via a following form submit",()=>{
  const f=fixture();
  f.state({task:true});
  f.editor.innerText="打开日历";
  let stopped=0;
  const event={target:f.editor,isTrusted:true,cancelable:true,timeStamp:400,inputType:"insertParagraph",
    preventDefault(){},stopImmediatePropagation(){stopped++}};
  f.window.emit("beforeinput",event);
  f.window.emit("submit",event);
  expect(stopped).toBe(2);
  expect(f.messages.filter(m=>m.type==="send").map(m=>m.text)).toEqual(["打开日历"]);
});

test("restoring WebView focus before an iframe drag does not summon the keyboard",()=>{
  const f=fixture({setTimeout,clearTimeout,now:()=>1000});
  f.editor.closest=(s:string)=>s.includes("contenteditable")||s.includes("data-codex-composer-root")?f.editor:null;
  f.editor.matches=(s:string)=>s.includes("contenteditable");
  f.editor.focus();
  f.window.emit("focus",{target:f.window});
  f.document.emit("focusin",{target:f.editor});
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(0);
  f.document.emit("pointerdown",{isTrusted:true,target:f.editor});
  expect(f.messages.filter(m=>m.type==="composer-focus")).toHaveLength(1);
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
    return {item,answer,row};
  }
  return {f,send,event,render,advance,stop,button,clicks:()=>clicks,results:()=>f.messages.filter(m=>m.type==="chat-voice-result")};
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

test("voice Send suppresses synchronous and late desktop refocus, including a replacement editor",()=>{
  const a=voiceTurn("/"),{editor,composer,document,location}=a.f;
  editor.setAttribute("inputmode","text");
  const send=composer.querySelectorAll("trailing-controls")[0],click=send.click;
  const prepare=(el:any)=>{
    el.matches=(s:string)=>s.includes("data-codex-composer]");
    el.blur=()=>{document.activeElement=document.body};
    el.focus=()=>{document.activeElement=el;document.emit("focus",{target:el})};
  };
  prepare(editor);
  send.click=()=>{
    expect(editor.getAttribute("inputmode")).toBe("none");
    click();editor.focus();
  };
  a.send("v1");
  expect(a.clicks()).toBe(1);
  expect(editor.getAttribute("inputmode")).toBe("text");
  expect(document.activeElement).toBe(document.body);
  editor.focus();
  expect(document.activeElement).toBe(document.body);
  location.pathname="/thread/alpha";
  const next=document.createElement();
  prepare(next);
  next.focus();
  expect(document.activeElement).toBe(document.body);
  next.innerText="草稿";
  next.focus();
  expect(document.activeElement).toBe(next);
  expect(next.innerText).toBe("草稿");
  next.innerText="";
  a.f.state({chatVoice:false});
  next.focus();
  expect(document.activeElement).toBe(next);
});

test("voice re-focus protection yields to manual editing, Tab and IME composition",()=>{
  for(const gesture of ["pointerdown","click","Tab","compositionstart"]){
    const a=voiceTurn(),{document,editor,window}=a.f;
    editor.closest=(s:string)=>s.includes("contenteditable")?editor:null;
    editor.matches=(s:string)=>s.includes("data-codex-composer]");
    editor.blur=()=>{document.activeElement=document.body};
    a.send("v1");
    if(gesture==="Tab")window.emit("keydown",{key:"Tab",isTrusted:true,target:document.body});
    else document.emit(gesture,{target:editor,isTrusted:true});
    editor.focus();document.emit("focus",{target:editor});
    expect(document.activeElement).toBe(editor);
    expect(a.clicks()).toBe(1);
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

test("voice ignores streaming deltas and checks the matched final DOM promptly without lowering the stability guard",()=>{
  const a=voiceTurn();
  a.send("fast");
  a.event("turn/started","one","inProgress");
  const {row,answer}=a.render("one","处理中");
  let origins=0,answers=0,users=0;
  const query=row.querySelectorAll,all=a.f.document.querySelectorAll;
  row.querySelectorAll=(q:string)=>{answers++;return query(q)};
  a.f.document.querySelectorAll=(q:string)=>{if(q==="[data-user-message-bubble]")users++;return all(q)};
  Object.defineProperty(a.f.location,"origin",{get(){origins++;return "https://local.test"}});
  for(let i=0;i<1200;i++){
    a.event("item/agentMessage/delta","one");
    a.advance(10);
  }
  expect(origins).toBe(0);
  expect(users).toBeLessThanOrEqual(12);
  expect(answers).toBe(0);
  expect(a.results()).toEqual([]);
  answer.textContent="这一轮确认的结果";
  a.event("turn/completed","one");
  a.advance(200);
  a.event("turn/completed","one");
  a.advance(50);
  expect(a.results()).toEqual([]);
  a.advance(35);
  expect(a.results().map(r=>r.text)).toEqual(["这一轮确认的结果"]);
  a.event("turn/completed","one");
  a.advance(3000);
  expect(a.results()).toHaveLength(1);
  expect(a.clicks()).toBe(1);
});

test("voice waits after generation ends, a late final marker, a remount, or a last edit",()=>{
  for(const kind of ["busy","late","marker","remount","edit","cancel"]){
    const a=voiceTurn();a.send("v1");
    a.event("turn/started","one","inProgress");
    let view=kind==="late"?null:a.render("one","占位");
    if(kind==="busy")a.stop.isConnected=true;
    if(kind==="marker")view!.item.dataset.finalResponse="false";
    a.event("turn/completed","one");
    a.advance(kind==="busy"||kind==="marker"?400:220);
    expect(a.results()).toEqual([]);
    if(kind==="cancel"){a.f.state({chatVoice:false});a.advance(1200);expect(a.results()).toEqual([]);continue}
    if(kind==="busy"){
      a.stop.isConnected=false;
      a.advance(100);
      expect(a.results()).toEqual([]);
    }
    if(kind==="late" || kind==="remount")view=a.render("one",kind==="remount"?"占位":"定稿");
    if(kind==="marker")view!.item.dataset.finalResponse="true";
    if(kind!=="remount")view!.answer.textContent="定稿";
    a.advance(250);
    expect(a.results()).toEqual([]);
    a.advance(350);
    expect(a.results().map(r=>r.text)).toEqual([kind==="remount"?"占位":"定稿"]);
  }
});

test("voice retains the longer final-only fallback and a synchronous completion cannot be delayed by Send",()=>{
  const fallback=voiceTurn();fallback.send("fallback");
  const {item}=fallback.render("one","only final");
  fallback.advance(1500);
  expect(fallback.results()).toEqual([]);
  item.dataset.finalResponse="true";
  fallback.advance(1200);
  expect(fallback.results()).toEqual([]);
  fallback.advance(400);
  expect(fallback.results().map(r=>r.text)).toEqual(["only final"]);
  const a=voiceTurn(),click=a.button.click;
  a.button.click=()=>{
    click();
    a.event("turn/started","one","inProgress");
    a.render("one","答复");
    a.event("turn/completed","one");
  };
  a.send("sync");
  a.advance(285);
  expect(a.results().map(r=>r.text)).toEqual(["答复"]);
  a.advance(1800);
  expect(a.results()).toHaveLength(1);
  expect(a.clicks()).toBe(1);
});

test("voice never substitutes an earlier answer for a later visible progress item and still excludes hidden controls",()=>{
  const a=voiceTurn();a.send("v1");a.event("turn/started","one","inProgress");
  const {item,row,answer}=a.render("one","旧答");
  const later=a.f.document.createElement(),meta=a.f.document.createElement();
  meta.dataset={...item.dataset,completedResponseItem:"second-message",finalResponse:"false"};
  later.textContent="朗读部分隐藏代码";
  later.closest=(s:string)=>s==="[data-completed-response-item]"?meta:null;
  later.querySelector=()=>({nodeName:"PRE"});
  let copies=0;
  later.cloneNode=()=>{
    copies++;
    const copy={textContent:later.textContent,querySelectorAll:()=>[{remove(){copy.textContent="朗读部分"}}]};
    return copy;
  };
  const user=a.f.document.querySelectorAll("[data-user-message-bubble]")[0];
  user.compareDocumentPosition=(node:any)=>node===answer||node===later?4:2;
  row.querySelectorAll=()=>[answer,later];
  a.event("turn/completed","one");
  a.advance(890);
  expect(a.results()).toHaveLength(0);
  expect(copies).toBe(0);
  meta.dataset.finalResponse="true";
  a.advance(910);
  expect(copies).toBe(1);
  expect(a.results().map(r=>r.text)).toEqual(["朗读部分"]);
});

test("voice avoids duplicating a long plain response tree and keeps the original spoken text limit",()=>{
  const a=voiceTurn();a.send("v1");
  a.event("turn/started","one","inProgress");
  const {answer}=a.render("one","  "+"长".repeat(18000)+"  ");
  answer.cloneNode=()=>{throw Error("a plain response does not require a cloned tree")};
  a.event("turn/completed","one");
  a.advance(400);
  expect(a.results().map(r=>r.text)).toEqual(["长".repeat(3500)]);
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

test("capture route refresh reads only a visible final thread and ignores any supplied path",()=>{
  const f=fixture();
  const query=()=>f.receive({type:"refresh-chat-path",path:"/thread/untrusted"});
  const routes=()=>f.messages.filter(m=>m.type==="chat-path");
  f.location.pathname="/thread/client-new-thread%3A00000000-0000-0000-0000-000000000000";
  query();
  f.location.pathname="/thread/real";
  f.document.hidden=true;query();
  expect(routes()).toHaveLength(0);
  f.document.hidden=false;query();
  expect(routes()).toEqual([{type:"chat-path",path:"/thread/real"}]);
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
  f.state({chatVoice:true,chatVoiceId:"old-call"});
  f.state({chatVoice:false});
  f.state({chatVoice:true,chatVoiceId:"new-call"});
  f.editor.innerText="new draft";
  tap();
  expect(events().at(-1)).toEqual({type:"chat-voice-end",id:"new-call"});
  expect(f.editor.innerText).toBe("new draft");
});

test("mobile composer footer fits leading and trailing controls in both chat and task modes across 320-680px viewports with translations and RTL (R3-P2-08)",()=>{
  const phoneCss=readFileSync(new URL("../android/phone.css",import.meta.url),"utf8");
  const mobileCss=readFileSync(new URL("../android/mobile.css",import.meta.url),"utf8");
  const i18n=require(new URL("../android/i18n.js",import.meta.url).pathname);

  // mobile.css must not bloat composer footer controls to 44px horizontal min-width.
  const mobileBlock44=mobileCss.match(/#app-shell-sidebar\s+\[data-sidebar-primary-navigation\]\s+button[\s\S]*?\{[^}]*\}/)?.[0]??"";
  expect(mobileBlock44).toContain("min-width: 44px");
  expect(mobileBlock44).not.toContain('data-composer-navigation-target="permissions"');
  expect(mobileBlock44).not.toContain('data-composer-navigation-target="reasoning"');
  expect(mobileBlock44).not.toContain('data-composer-navigation-target="add-context"');
  expect(mobileBlock44).not.toContain("data-composer-trailing-controls");

  // phone.css must drop the overflowing viewport-minus-constant calc() formulas and use true flex shrinking.
  expect(phoneCss).not.toContain("calc(100vw - 216px)");
  expect(phoneCss).not.toContain("calc(100vw - 280px)");
  expect(phoneCss).not.toContain("calc(100vw - 196px)");
  expect(phoneCss).not.toContain("calc(100vw - 252px)");

  const media768=phoneCss.match(/@media\s*\(max-width:\s*768px\)\s*\{([\s\S]*?)\n\}/)?.[1]??"";
  const media431To560=phoneCss.match(/@media\s*\(min-width:\s*431px\)\s*and\s*\(max-width:\s*560px\)\s*\{([\s\S]*?)\n\}/)?.[1]??"";
  const media430=phoneCss.match(/@media\s*\(max-width:\s*430px\)\s*\{([\s\S]*?)\n\}/)?.[1]??"";
  const media365=phoneCss.match(/@media\s*\(max-width:\s*365px\)\s*\{([\s\S]*?)\n\}/)?.[1]??"";
  expect(media768.length).toBeGreaterThan(200);
  expect(media431To560.length).toBeGreaterThan(40);
  expect(media430.length).toBeGreaterThan(120);
  expect(media365.length).toBeGreaterThan(80);

  // 1. Fitted .contents wrappers MUST stay display: contents !important and NEVER be turned into width: 100% flex boxes or inline-flex bricks.
  expect(media768).toMatch(/\[data-composer-leading-controls\]\.contents,\s*\[data-phone-client\]\s*\[data-composer-leading-controls\]\.contents\s*>\s*div\.contents,\s*\[data-phone-client\]\s*\[data-composer-trailing-controls\]\.contents,\s*\[data-phone-client\]\s*\[data-composer-trailing-controls\]\.contents\s*>\s*div\.contents\s*\{\s*display:\s*contents\s*!important;\s*\}/s);
  expect(media768).not.toMatch(/\[data-composer-leading-controls\]\s*\{/);
  expect(media768).not.toMatch(/\[data-composer-leading-controls\]\s*>\s*div\s*\{/);
  expect(media768).not.toMatch(/\[data-composer-trailing-controls\]\s*[,{]/);
  expect(media768).not.toMatch(/\[data-composer-trailing-controls\]\s*>\s*div\s*\{/);
  expect(media768).toMatch(/\[data-composer-leading-controls\]:not\(\.contents\)\s*\{[^}]*flex:\s*1\s+1\s+0%\s*!important[^}]*min-width:\s*0\s*!important[^}]*overflow:\s*hidden\s*!important/s);
  expect(media768).toMatch(/\[data-composer-leading-controls\]:not\(\.contents\)\s*>\s*div:not\(\.contents\)\s*\{[^}]*display:\s*flex\s*!important[^}]*width:\s*100%\s*!important/s);
  expect(media768).toMatch(/\[data-composer-trailing-controls\]:not\(\.contents\)\s*\{[^}]*margin-inline-start:\s*4px\s*!important/s);

  // Toolbar row itself is a single-line flex row with 2px gap, while NEVER flattening non-fitted CSS Grid containers that hold FooterInput.
  expect(media768).toMatch(/:has\(>\s*\[data-composer-leading-controls\]\):has\(>\s*\[data-composer-trailing-controls\]\):not\(:has\(>\s*\[class\*="FooterInput"\]\)\)\s*\{[^}]*display:\s*flex\s*!important[^}]*flex-wrap:\s*nowrap\s*!important[^}]*align-items:\s*center\s*!important[^}]*gap:\s*2px\s*!important[^}]*overflow-x:\s*hidden\s*!important/s);

  // 2. Permissions wrapper overrides grow-2 to flex: 0 0 auto and min-width: 34px so unfolded foldable (520-768px)
  // never strands 完全访问 in the middle and folded (320-520px) never clips the shield button below 34px.
  expect(media768).toMatch(/\[data-composer-leading-controls\]\.contents\s+div:has\(\[data-composer-navigation-target="permissions"\]\):not\(\.contents\)[\s\S]*?\[data-composer-leading-controls\]\s*>\s*div\s*>\s*div:has\(\[data-composer-navigation-target="permissions"\]\):not\(\.contents\)[\s\S]*?\[data-composer-leading-controls\]\s*:has\(>\s*\[data-composer-navigation-target="permissions"\]\):not\(\.contents\)[^\{]*\{[^}]*flex:\s*0\s+0\s+auto\s*!important[^}]*width:\s*auto\s*!important[^}]*min-width:\s*34px\s*!important[^}]*max-width:\s*max-content\s*!important[^}]*overflow:\s*visible\s*!important/s);
  expect(media768).toMatch(/\[data-composer-leading-controls\]\s*:has\(>\s*\[data-composer-navigation-target="add-context"\]\):not\(\.contents\)[^\{]*\{[^}]*flex:\s*0\s+0\s+auto\s*!important[^}]*min-width:\s*34px\s*!important[^}]*overflow:\s*visible\s*!important/s);
  expect(media768).toMatch(/\[data-composer-navigation-target="add-context"\],\s*\[data-phone-client\]\s*\[data-composer-navigation-target="permissions"\]\s*\{[^}]*flex:\s*0\s+0\s+auto\s*!important[^}]*min-width:\s*34px\s*!important[^}]*min-height:\s*36px\s*!important[^}]*margin:\s*0\s*!important[^}]*padding-inline:\s*5px\s*!important/s);

  // 3. Model + Reasoning picker: outer wrapper takes remaining flex space, invisible sizer is hidden so @container/composer-control
  // never collapses <1px, exact class token [class~="@container/composer-control"] avoids colliding with @container/composer-control-slot
  // (keeping optional hidden context-usage indicator untouched!), destructive broad span / max-width: 45% rules are GONE,
  // and targeted ModelPickerTrigger* rules keep model name cleanly ellipsized while effort label stays flex: 0 0 auto.
  expect(phoneCss).not.toContain('[class*="composer-control"]');
  expect(media768).toMatch(/\[data-composer-trailing-controls\]\s+span:has\(>\s*\[class~="@container\/composer-control"\]\s+\[data-composer-navigation-target="reasoning"\]\):not\(\.contents\)\s*\{[^}]*flex:\s*1\s+1\s+0%\s*!important[^}]*min-width:\s*0\s*!important[^}]*max-width:\s*100%\s*!important[^}]*overflow:\s*hidden\s*!important/s);
  expect(media768).toMatch(/\[data-composer-trailing-controls\]\s+span:has\(>\s*\[class~="@container\/composer-control"\]\s+\[data-composer-navigation-target="reasoning"\]\):not\(\.contents\)\s*>\s*span\[aria-hidden="true"\]\.invisible\s*\{\s*display:\s*none\s*!important;\s*\}/s);
  expect(media768).toMatch(/\[class~="@container\/composer-control"\]:has\(\[data-composer-navigation-target="reasoning"\]\)\s*\{[^}]*flex:\s*1\s+1\s+0%\s*!important[^}]*width:\s*100%\s*!important[^}]*min-width:\s*0\s*!important/s);
  expect(media768).toMatch(/\[class~="@container\/composer-control"\]:has\(\[data-composer-navigation-target="reasoning"\]\)\s*>\s*span\s*\{[^}]*display:\s*flex\s*!important[^}]*justify-content:\s*flex-end\s*!important[^}]*min-width:\s*0\s*!important/s);
  // Token-match verification: "@container/composer-control-slot" MUST NOT match [class~="@container/composer-control"]!
  const tokenMatches=(classList:string,token:string)=>classList.trim().split(/\s+/).includes(token);
  expect(tokenMatches("@container/composer-control h-token-button-composer w-px min-w-0 grow","@container/composer-control")).toBe(true);
  expect(tokenMatches("pointer-events-none absolute inset-0 flex items-center justify-end @container/composer-control-slot","@container/composer-control")).toBe(false);
  expect(media768).toMatch(/\[data-composer-navigation-target="reasoning"\]\s*\{[^}]*display:\s*inline-flex\s*!important[^}]*flex:\s*0\s+1\s+auto\s*!important[^}]*width:\s*auto\s*!important[^}]*min-width:\s*0\s*!important[^}]*max-width:\s*100%\s*!important[^}]*height:\s*36px\s*!important[^}]*overflow:\s*hidden\s*!important/s);
  expect(media768).not.toMatch(/\[data-composer-navigation-target="reasoning"\]\s+span\s*\{/);
  expect(media768).not.toMatch(/\[data-composer-navigation-target="reasoning"\]\s*>\s*span:not\(:first-of-type\)/);
  expect(media768).not.toContain("max-width: 45%");
  expect(media768).not.toMatch(/EffortViewport|EffortLayers|EffortText|FittedEffortLayers|FittedEffort-/);
  expect(media768).toMatch(/ComposerDropdownLabelText[\s\S]*?ComposerDropdownLabelValue"\]\s*\{[^}]*flex:\s*0\s+1\s+auto\s*!important[^}]*min-width:\s*0\s*!important[^}]*max-width:\s*100%\s*!important/s);
  expect(media768).toMatch(/ComposerDropdownLabelValueContent[\s\S]*?ModelPickerTriggerContent[\s\S]*?ModelPickerTriggerLabel"\]\s*\{[^}]*display:\s*inline-flex\s*!important[^}]*flex:\s*0\s+1\s+auto\s*!important[^}]*min-width:\s*0\s*!important/s);
  expect(media768).toMatch(/ModelPickerTriggerModelGroup[\s\S]*?ModelPickerTriggerModelLabel[\s\S]*?ModelPickerTriggerModelText[\s\S]*?ModelPickerTriggerPlaceholder[\s\S]*?data-model-selection-label\]\s*\{[^}]*flex:\s*0\s+1\s+auto\s*!important[^}]*min-width:\s*0\s*!important[^}]*overflow:\s*hidden\s*!important[^}]*text-overflow:\s*ellipsis\s*!important[^}]*white-space:\s*nowrap\s*!important/s);
  expect(media768).toMatch(/ModelPickerTriggerEffortLabel[\s\S]*?FittedEffortLabel"\]\s*\{[^}]*flex:\s*0\s+0\s+auto\s*!important[^}]*flex-shrink:\s*0\s*!important[^}]*white-space:\s*nowrap\s*!important/s);

  // 4. FooterActions stays unshrinkable at inline-end AND [data-composer-navigation-target="reasoning"]
  // is explicitly excluded from the 36px fixed-width trailing button rule!
  expect(media768).toMatch(/\[data-composer-trailing-controls\]\s+\[class\*="FooterActions"\]\s*\{[^}]*flex:\s*0\s+0\s+auto\s*!important[^}]*flex-shrink:\s*0\s*!important[^}]*display:\s*inline-flex\s*!important[^}]*gap:\s*4px\s*!important[^}]*margin-inline-start:\s*4px\s*!important/s);
  expect(media768).toMatch(/\[data-composer-trailing-controls\]\.contents:not\(:has\(\[data-composer-navigation-target="reasoning"\]:not\(\[hidden\]\):not\(\[hidden\]\s+\*\)\)\)\s+\[class\*="FooterActions"\]\s*\{\s*margin-inline-start:\s*auto\s*!important;\s*\}/s);
  expect(media768).toMatch(/\[data-composer-trailing-controls\]\s+\[class\*="FooterActions"\]\s*>\s*div:not\(:empty\)\s*\{[^}]*display:\s*inline-flex\s*!important[^}]*gap:\s*4px\s*!important[^}]*margin-inline-start:\s*0\s*!important/s);
  expect(media768).toMatch(/\[data-composer-trailing-controls\]\s+button:not\(#codex-phone-voice\):not\(#codex-chat-voice\):not\(#codex-phone-send\):not\(\[data-composer-navigation-target="reasoning"\]\)\s*\{[^}]*min-width:\s*36px\s*!important[^}]*width:\s*36px;/s);

  // R3-P2-08: On <= 430px in task mode, #codex-phone-toggle collapses to a 34px compact icon-only pill
  // (hiding <span>, preserving <svg> and aria-label) so German/Russian/French/Tamil labels never overflow!
  expect(media430).toMatch(/\[data-phone-client\]\[data-codex-task\]\s+#codex-phone-toggle\s*\{[^}]*width:\s*34px\s*!important[^}]*min-width:\s*34px\s*!important/s);
  expect(media430).toMatch(/\[data-phone-client\]\[data-codex-task\]\s+#codex-phone-toggle\s*>\s*span\s*\{[^}]*display:\s*none\s*!important/s);
  expect(media430).toMatch(/\[data-phone-client\]\[data-codex-task\]\s+#codex-phone-toggle\s*>\s*svg\s*\{[^}]*display:\s*block\s*!important/s);
  expect(media365).not.toMatch(/#codex-phone-toggle\s+svg\s*\{[^}]*display:\s*none/s);

  // RTL safety: use logical inline properties on toggle & indicators instead of physical left/right.
  expect(phoneCss).toContain("inset-inline-end:1px");
  expect(phoneCss).toContain("inset-inline-end:5px");
  expect(phoneCss).toContain("padding-inline:7px 10px");
  expect(media768).toContain("margin-inline-start: 4px !important");

  // Translated long labels & RTL locales (German, Russian, French, Tamil, Arabic, Hebrew):
  const testLocales=["de-DE","ru-RU","fr-FR","ta-IN","ar","he"];
  for(const locale of testLocales){
    const translatedToggle=i18n.t("虚拟屏",locale);
    const translatedAria=i18n.t("虚拟屏任务",locale);
    expect(translatedToggle.length).toBeGreaterThan(0);
    expect(translatedAria.length).toBeGreaterThan(0);
  }

  // Real CSS cascade evaluator across top-level + @media rules in stylesheet order (P3-1):
  // parses declarations with !important, CSS specificity, and matching media queries (min-width / max-width).
  type CssRuleEntry={selector:string;decls:Array<{prop:string;val:string;important:boolean}>;order:number};
  const parseStylesheetRules=(css:string,viewport:number):CssRuleEntry[]=>{
    const clean=css.replace(/\/\*[\s\S]*?\*\//g,"");
    const out:CssRuleEntry[]=[];
    let order=0;
    const mediaMatches=(cond:string)=>{
      const parts=cond.split(/\band\b/i).map(p=>p.trim());
      for(const part of parts){
        const maxM=part.match(/\(\s*max-width:\s*(\d+(?:\.\d+)?)px\s*\)/i);
        if(maxM && !(viewport<=Number(maxM[1])))return false;
        const minM=part.match(/\(\s*min-width:\s*(\d+(?:\.\d+)?)px\s*\)/i);
        if(minM && !(viewport>=Number(minM[1])))return false;
        if(!maxM && !minM && /prefers-reduced-motion/i.test(part))return false;
      }
      return true;
    };
    const parseBody=(src:string)=>{
      let i=0;
      while(i<src.length){
        while(i<src.length && /\s/.test(src[i]))i++;
        if(i>=src.length)break;
        const brace=src.indexOf("{",i);
        if(brace<0)break;
        const header=src.slice(i,brace).trim();
        let depth=1, j=brace+1;
        while(j<src.length && depth>0){
          if(src[j]==="{")depth++;
          else if(src[j]==="}")depth--;
          j++;
        }
        const body=src.slice(brace+1,j-1);
        if(header.startsWith("@media")){
          if(mediaMatches(header.slice(6).trim()))parseBody(body);
        }else if(!header.startsWith("@")){
          const decls:Array<{prop:string;val:string;important:boolean}>=[];
          for(const item of body.split(";")){
            const colon=item.indexOf(":");
            if(colon<0)continue;
            const prop=item.slice(0,colon).trim().toLowerCase();
            let raw=item.slice(colon+1).trim();
            const important=/!important$/i.test(raw);
            if(important)raw=raw.replace(/!important$/i,"").trim();
            if(prop && raw)decls.push({prop,val:raw,important});
          }
          // Split selector list at top-level commas (outside parentheses/brackets)
          const selectors:string[]=[];
          let start=0, pDepth=0, bDepth=0;
          for(let k=0;k<header.length;k++){
            const ch=header[k];
            if(ch==="(")pDepth++;else if(ch===")")pDepth--;
            else if(ch==="[")bDepth++;else if(ch==="]")bDepth--;
            else if(ch==="," && pDepth===0 && bDepth===0){
              selectors.push(header.slice(start,k).trim());
              start=k+1;
            }
          }
          selectors.push(header.slice(start).trim());
          for(const selector of selectors){
            if(selector)out.push({selector,decls,order:order++});
          }
        }
        i=j;
      }
    };
    parseBody(clean);
    return out;
  };
  const splitSelectorList=(str:string):string[]=>{
    const out:string[]=[];
    let start=0,p=0,b=0;
    for(let i=0;i<str.length;i++){
      const ch=str[i];
      if(ch==="(")p++;else if(ch===")")p--;
      else if(ch==="[")b++;else if(ch==="]")b--;
      else if(ch===","&&p===0&&b===0){out.push(str.slice(start,i).trim());start=i+1;}
    }
    const tail=str.slice(start).trim();
    if(tail)out.push(tail);
    return out;
  };
  const cmpSpec=(a:[number,number,number],b:[number,number,number])=>
    (a[0]-b[0])||(a[1]-b[1])||(a[2]-b[2]);
  // Full CSS Selectors Level 4 specificity: recursively adds max specificity of :has()/:not()/:is(), 0 for :where().
  const specificityOf=(sel:string):[number,number,number]=>{
    let a=0,b=0,c=0;
    const trimmed=sel.trim().replace(/^[>+~]\s*/,"");
    let stripped="";
    for(let i=0;i<trimmed.length;){
      const fnMatch=trimmed.slice(i).match(/^:(is|not|has|where)\(/i);
      if(fnMatch){
        const fnName=fnMatch[1].toLowerCase();
        let j=i+fnMatch[0].length, depth=1;
        while(j<trimmed.length && depth>0){
          if(trimmed[j]==="(")depth++;
          else if(trimmed[j]===")")depth--;
          j++;
        }
        const inner=trimmed.slice(i+fnMatch[0].length,j-1);
        if(fnName!=="where"){
          let max:[number,number,number]=[0,0,0];
          for(const branch of splitSelectorList(inner)){
            const sp=specificityOf(branch);
            if(cmpSpec(sp,max)>0)max=sp;
          }
          a+=max[0];b+=max[1];c+=max[2];
        }
        i=j;
        continue;
      }
      stripped+=trimmed[i++];
    }
    const withoutAttrs=stripped.replace(/\[[^\]]*\]/g,()=>{b++;return "";});
    const withoutPseudoEls=withoutAttrs.replace(/::[a-z-]+/gi,()=>{c++;return "";});
    const withoutIdClass=withoutPseudoEls
      .replace(/#[A-Za-z_-][\w-]*/g,()=>{a++;return "";})
      .replace(/\.[A-Za-z_-][\w-]*/g,()=>{b++;return "";})
      .replace(/:[a-z-]+(?:\([^)]*\))?/gi,()=>{b++;return "";});
    const tagMatches=withoutIdClass.match(/(?:^|[\s>+~])([a-z][a-z0-9-]*)/gi)||[];
    c+=tagMatches.length;
    return [a,b,c];
  };
  const rightmostCompound=(sel:string)=>{
    let lastSep=-1,p=0,b=0;
    for(let i=0;i<sel.length;i++){
      const ch=sel[i];
      if(ch==="(")p++;else if(ch===")")p--;
      else if(ch==="[")b++;else if(ch==="]")b--;
      else if(p===0&&b===0&&/[\s>+~]/.test(ch))lastSep=i;
    }
    return sel.slice(lastSep+1).trim();
  };
  const matchesIdTarget=(sel:string,id:string,allowedStates:Set<string>=new Set())=>{
    const compound=rightmostCompound(sel);
    if(!new RegExp(`#${id}(?![\\w-])`).test(compound))return false;
    if(/::/.test(compound))return false;
    const attrs=compound.match(/\[[^\]]+\]/g)||[];
    for(const attr of attrs){
      const name=attr.slice(1,-1).split(/[=~|^$*]/)[0].trim();
      if(!allowedStates.has(name))return false;
    }
    return true;
  };
  // Sanity-check Level-4 specificity computation
  expect(specificityOf('[data-phone-client]:has([data-composer-navigation-target="reasoning"]) #codex-phone-send')).toEqual([1,2,0]);
  expect(specificityOf('[data-phone-client] #codex-phone-send')).toEqual([1,1,0]);
  expect(specificityOf(':where(#ignored) .cls')).toEqual([0,1,0]);
  expect(specificityOf('[data-phone-client][data-codex-task] #codex-phone-toggle[data-running]')).toEqual([1,3,0]);

  const resolveDecl=(rules:CssRuleEntry[],match:(sel:string)=>boolean,prop:string):string|undefined=>{
    let winner:{val:string;important:boolean;spec:[number,number,number];order:number}|undefined;
    for(const r of rules){
      if(!match(r.selector))continue;
      const spec=specificityOf(r.selector);
      for(const d of r.decls){
        if(d.prop!==prop)continue;
        if(!winner || (d.important!==winner.important ? d.important : (cmpSpec(spec,winner.spec)>0 || (cmpSpec(spec,winner.spec)===0 && r.order>=winner.order)))){
          winner={val:d.val,important:d.important,spec,order:r.order};
        }
      }
    }
    return winner?.val;
  };
  const parsePxOrThrow=(raw:string|undefined,label:string):number=>{
    if(raw===undefined)throw new Error(`Missing CSS declaration for ${label}`);
    const m=raw.match(/^(\d+(?:\.\d+)?)px$/);
    if(!m)throw new Error(`Non-px CSS value "${raw}" for ${label}`);
    const px=Number(m[1]);
    if(!Number.isFinite(px))throw new Error(`Non-finite CSS value "${raw}" for ${label}`);
    return px;
  };
  const resolveRequiredPx=(rules:CssRuleEntry[],match:(sel:string)=>boolean,prop:string,label:string)=>
    parsePxOrThrow(resolveDecl(rules,match,prop),label);
  const resolveEffectiveWidthPx=(
    rules:CssRuleEntry[],
    match:(sel:string)=>boolean,
    label:string,
    allowAutoWithMax=false,
  ):number=>{
    const rawW=resolveDecl(rules,match,"width");
    const rawMaxW=resolveDecl(rules,match,"max-width");
    const rawMinW=resolveDecl(rules,match,"min-width");
    const maxW=rawMaxW!==undefined ? parsePxOrThrow(rawMaxW,`${label} max-width`) : undefined;
    const minW=rawMinW!==undefined ? parsePxOrThrow(rawMinW,`${label} min-width`) : undefined;
    let widthPx:number|undefined;
    if(rawW!==undefined){
      if(allowAutoWithMax && rawW.toLowerCase()==="auto" && maxW!==undefined){
        widthPx=undefined;
      }else{
        widthPx=parsePxOrThrow(rawW,`${label} width`);
      }
    }
    if(widthPx===undefined && maxW===undefined){
      throw new Error(`Missing bounded width/max-width for ${label}`);
    }
    const baseW=widthPx!==undefined && maxW!==undefined ? Math.min(widthPx,maxW) : (widthPx ?? maxW)!;
    // CSS box-sizing precedence: min-width overrides max-width and width.
    return Math.max(minW ?? 0, baseW);
  };
  const expectedToggleW:Record<number,number>={
    320:34, 360:34, 390:34, 412:34, 430:34,
    431:100, 520:100, 521:100, 560:100,
    561:120, 680:120, 768:120,
  };
  const expectedTaskSendW:Record<number,number>={
    320:36, 360:36,
    390:38, 412:38, 430:38, 431:38, 520:38, 521:38, 560:38, 561:38, 680:38, 768:38,
  };
  const evaluateComposerBudgets=(css:string)=>{
    for(const viewport of [320,360,390,412,430,431,520,521,560,561,680,768]){
      const rules=parseStylesheetRules(css,viewport);
      const innerCard=viewport-48;
      const iconLeadW=resolveRequiredPx(rules,s=>s.endsWith('[data-composer-navigation-target="permissions"]'),"min-width",`permissions min-width @ ${viewport}px`);
      const rowGap=resolveRequiredPx(rules,s=>s.includes(':has(> [data-composer-leading-controls]):has(> [data-composer-trailing-controls])'),"gap",`row gap @ ${viewport}px`);
      const trailGap=resolveRequiredPx(rules,s=>s.includes('[class*="FooterActions"] > div:not(:empty)'),"gap",`trailing gap @ ${viewport}px`);
      const trailStart=resolveRequiredPx(rules,s=>s.endsWith('[data-composer-trailing-controls] [class*="FooterActions"]'),"margin-inline-start",`FooterActions margin-inline-start @ ${viewport}px`);
      const voiceW=resolveEffectiveWidthPx(rules,s=>matchesIdTarget(s,"codex-chat-voice"),`voice @ ${viewport}px`);
      const chatSendW=resolveEffectiveWidthPx(rules,s=>s.includes('button:not(#codex-phone-voice):not(#codex-chat-voice):not(#codex-phone-send):not([data-composer-navigation-target="reasoning"])'),`chat send @ ${viewport}px`);
      const taskSendW=resolveEffectiveWidthPx(rules,s=>matchesIdTarget(s,"codex-phone-send",new Set(["data-pending"])),`task send @ ${viewport}px`);

      expect(taskSendW,`task send width @ ${viewport}px`).toBe(expectedTaskSendW[viewport]);
      expect(chatSendW,`chat send width @ ${viewport}px`).toBe(36);

      const permissionsW=viewport>520?100:iconLeadW; // <=520px shield icon (34px); >520px expanded label (完全访问 / Full access)

      // 1. Chat mode (4 direct flex items via display:contents -> 3 row gaps + FooterActions margin-inline-start):
      const chatTrailing=trailStart+voiceW+trailGap+voiceW+trailGap+chatSendW;
      const chatFixedLeading=iconLeadW+rowGap+permissionsW+rowGap+rowGap;
      const chatRemainingForReasoning=innerCard-chatTrailing-chatFixedLeading;
      expect(chatFixedLeading+chatTrailing,`chat fit @ ${viewport}px`).toBeLessThan(innerCard);
      expect(chatRemainingForReasoning,`chat reasoning budget @ ${viewport}px`).toBeGreaterThanOrEqual(viewport<=320?80:viewport>=680?300:120);

      // 2. Task mode in BOTH idle state and running state ([data-running]):
      for(const [stateName,allowedStates] of [
        ["idle",new Set(["aria-pressed"])],
        ["running",new Set(["aria-pressed","data-running"])],
      ] as const){
        const toggleW=resolveEffectiveWidthPx(
          rules,
          s=>matchesIdTarget(s,"codex-phone-toggle",allowedStates),
          `toggle (${stateName}) @ ${viewport}px`,
          true,
        );
        expect(toggleW,`toggle width (${stateName}) @ ${viewport}px`).toBe(expectedToggleW[viewport]);

        const taskTrailing=trailStart+voiceW+trailGap+voiceW+trailGap+taskSendW;
        const taskFixedLeading=iconLeadW+rowGap+toggleW+rowGap+permissionsW+rowGap+rowGap;
        const taskRemainingForReasoning=innerCard-taskTrailing-taskFixedLeading;
        expect(taskFixedLeading+taskTrailing,`task fit (${stateName}) @ ${viewport}px`).toBeLessThan(innerCard);
        expect(taskRemainingForReasoning,`task reasoning budget (${stateName}) @ ${viewport}px`).toBeGreaterThanOrEqual(
          viewport<=320?50:viewport===431?85:viewport===521?110:viewport===560?150:viewport===561?130:viewport>=680?220:90,
        );
      }
    }
  };
  evaluateComposerBudgets(phoneCss);

  // Negative mutation self-tests: conflicting cascade overrides (including [data-running], Level-4 :has() specificity,
  // non-px percentages/keywords, and min-width overriding max-width) MUST fail!
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (min-width: 561px) { [data-phone-client][data-codex-task] #codex-phone-toggle { max-width: 999px !important; } }\n",
  )).toThrow();
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (min-width: 561px) { [data-phone-client][data-codex-task] #codex-phone-toggle[data-running] { max-width: 999px !important; } }\n",
  )).toThrow();
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (min-width: 561px) { [data-phone-client][data-codex-task] #codex-phone-toggle { max-width: none !important; } }\n",
  )).toThrow();
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (min-width: 561px) { [data-phone-client][data-codex-task] #codex-phone-toggle { width: 50% !important; } }\n",
  )).toThrow();
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (min-width: 561px) { [data-phone-client][data-codex-task] #codex-phone-toggle { min-width: 200px !important; } }\n",
  )).toThrow();
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (max-width: 768px) { [data-phone-client] #codex-phone-send { width: 999px !important; } }\n",
  )).toThrow();
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (max-width: 768px) { [data-phone-client] #codex-phone-send { width: 50% !important; } }\n",
  )).toThrow();
  expect(()=>evaluateComposerBudgets(
    phoneCss+"\n@media (max-width: 768px) { [data-phone-client]:has([data-composer-navigation-target=\"reasoning\"]) #codex-phone-send { width: 999px !important; } }\n",
  )).toThrow();

  // Verify phone.js keeps localized aria-label & title intact on #codex-phone-toggle across translated & RTL locales.
  const f=fixture();
  f.window.__codexMobileI18n=i18n;
  const toggleBtn=f.created.find((el:any)=>el.id==="codex-phone-toggle");
  expect(toggleBtn).toBeDefined();
  for(const locale of testLocales){
    f.document.documentElement.lang=locale;
    f.state({task:true});
    expect(toggleBtn.getAttribute("aria-label")).toBe(i18n.t("虚拟屏任务",locale));
    expect(toggleBtn.title).toBe(i18n.t("虚拟屏任务",locale));
  }
});

test("dialog autofocus does not strand a desktop phone at 500% zoom or block pinch",()=>{
  const f=fixture(undefined,{screen:{width:915,height:412}});
  f.receive({type:"desktop-action",name:"desktop"});
  const meta=f.document.querySelector('meta[name="viewport"]'),original=meta.content;
  const target={closest:(q:string)=>q.includes("contenteditable")||q.includes('role="dialog"')?target:null};
  Object.assign(f.window.visualViewport,{width:1180,scale:.73});
  f.document.emit("focusin",{target});
  expect(meta.content).toContain("maximum-scale=0.73000");
  f.document.emit("touchstart",{touches:[{},{}]});
  expect(meta.content).toBe(original);
  f.document.emit("pointerdown",{isTrusted:true,isPrimary:true,target});
  expect(meta.content).toContain("maximum-scale=0.73000");
  f.document.emit("touchstart",{touches:[{},{}]});
  f.document.emit("pointerdown",{isTrusted:true,isPrimary:false,target});
  expect(meta.content).toBe(original);
  Object.assign(f.window.visualViewport,{width:172.28,scale:5});
  f.document.emit("focusin",{target});
  expect(meta.content).toContain("maximum-scale=0.73000");
  f.receive({type:"desktop-action",name:"phone"});
  expect(meta.content).toBe("width=device-width, initial-scale=1.0");
});

test("split composer protects the share gesture even when the editor already has focus",()=>{
  const f=fixture(undefined,{screen:{width:915,height:412}});
  f.receive({type:"desktop-action",name:"desktop"});
  const meta=f.document.querySelector('meta[name="viewport"]'),original=meta.content;
  f.editor.closest=(q:string)=>q.includes("data-codex-composer-root")?f.composer:q.includes("contenteditable")?f.editor:null;
  Object.assign(f.window.visualViewport,{width:1180,scale:.73156});
  f.document.emit("focusin",{target:f.editor});
  expect(f.messages.some(m=>m.type==="composer-focus")).toBe(false);
  f.document.emit("pointerdown",{isTrusted:true,isPrimary:true,target:f.editor});
  expect(f.messages.some(m=>m.type==="composer-focus")).toBe(true);
  expect(meta.content).toContain("maximum-scale=0.73156");
  f.document.emit("touchstart",{touches:[{},{}]});
  expect(meta.content).toBe(original);
  let during="";
  f.window.codexAppendDraft=()=>{during=meta.content;return true};
  f.receive({type:"quote",id:"from_share",text:"检查阅读记录"});
  f.flush();
  expect(during).toContain("maximum-scale=0.73156");
  f.document.emit("touchstart",{touches:[{},{}]});
  expect(meta.content).toBe(original);
  f.receive({type:"desktop-action",name:"phone"});
  expect(meta.content).toBe("width=device-width, initial-scale=1.0");
});

test("Android split screen follows the WebView width independently of panel size and pinch",()=>{
  const f=fixture(undefined,{screen:{width:915,height:412},outerWidth:863});
  f.receive({type:"desktop-action",name:"desktop"});
  const meta=f.document.querySelector('meta[name="viewport"]');
  f.window.outerWidth=427;
  Object.assign(f.viewport,{width:583.75,scale:.73156});
  f.viewport.emit("resize");
  expect(meta.content).toContain("initial-scale=1");
  expect(meta.content).toContain("width=device-width");
  expect(f.attrs.has("data-phone-compact")).toBe(true);
  const fit=meta.content;
  Object.assign(f.viewport,{width:213.5,scale:2});
  f.viewport.emit("resize");
  expect(meta.content).toBe(fit);
  f.window.outerWidth=863;
  Object.assign(f.viewport,{width:431.5,scale:2});
  f.window.emit("resize");
  expect(meta.content).toContain("initial-scale="+(863/1180).toFixed(5));
});

test("late IME zoom after a file picker can recover while manual pinch stays put",()=>{
  const f=fixture(undefined,{screen:{width:915,height:412}});
  f.receive({type:"desktop-action",name:"desktop"});
  const meta=f.document.querySelector('meta[name="viewport"]'), original=meta.content;
  f.editor.closest=(q:string)=>q.includes("data-codex-composer-root")?f.composer:null;
  Object.assign(f.viewport,{width:172.28,scale:5});
  f.viewport.emit("resize",{});
  expect(meta.content).toContain("maximum-scale=0.73000");
  f.document.emit("touchstart",{touches:[{},{}]});
  f.viewport.emit("resize",{});
  expect(meta.content).toBe(original);
  f.document.emit("touchend",{touches:[]});
  f.viewport.emit("resize",{});
  expect(meta.content).toBe(original);
  Object.assign(f.viewport,{width:430.7,scale:2});
  f.receive({type:"desktop-action",name:"fit"});
  expect(meta.content).toContain("maximum-scale=0.73000");
  f.receive({type:"desktop-action",name:"phone"});
  expect(meta.content).toBe("width=device-width, initial-scale=1.0");
});

test("an Android image batch goes to the current composer once without replacing a draft or submitting",async()=>{
  const pasted:File[][]=[];
  const f=fixture(undefined,{
    atob,File,
    DataTransfer:class{
      files:File[]=[];
      items={add:(file:File)=>this.files.push(file)};
    },
    ClipboardEvent:class{constructor(type:string,payload:any){Object.assign(this,{type},payload)}},
    getSelection:()=>({collapse:(target:any,offset:number)=>{
      expect(target).toBe(f.editor);
      expect(offset).toBe(1);
    }}),
  });
  f.editor.innerText="existing";
  f.editor.childNodes=[{}];
  f.editor.dispatchEvent=(ev:any)=>{
    expect(ev.type).toBe("paste");
    pasted.push(ev.clipboardData.files);
    return false;
  };
  f.window.codexAppendDraft=(text:string)=>{f.editor.innerText+="\n"+text;return true};
  f.receive({type:"draft-state",path:"/",present:false});
  const id="share_1", path="/";
  const packet={type:"quote-image",id,path};
  f.receive({...packet,sequence:0,data:btoa("pa")});
  f.receive({...packet,sequence:1,data:btoa("ge")});
  f.receive({...packet,sequence:2,data:btoa("two")});
  const payload={type:"quote",id,path,text:"all paths",caption:"note\n$SOL_WORKSPACE/shared/3-log.txt",
    images:[{name:"1-图.png",mime:"image/png",parts:2},{name:"2-photo.jpg",mime:"image/jpeg",parts:1}]};
  f.receive(payload);
  f.receive(payload);
  expect(pasted.length).toBe(1);
  expect(pasted[0].map(file=>[file.name,file.type])).toEqual([["1-图.png","image/png"],["2-photo.jpg","image/jpeg"]]);
  expect(await Promise.all(pasted[0].map(file=>file.text()))).toEqual(["page","two"]);
  expect(f.editor.innerText).toBe("existing\nnote\n$SOL_WORKSPACE/shared/3-log.txt");
  expect(f.messages.filter(v=>v.type==="quote-ack")).toHaveLength(2);
  expect(f.messages.some(v=>v.type==="submit")).toBe(false);
  expect(f.deleted).toEqual([]);
});

test("an Android image waits for its editor receipt and preserves file references on failure",async()=>{
  for(const result of ["sync-failure","failure","success","different-thread","different-channel"]){
    let finish!:(ok:boolean)=>void;
    const receipt=new Promise<boolean>(resolve=>finish=resolve);
    let pastes=0,writable=false;
    const writes:string[]=[];
    const f=fixture(undefined,{
      atob,File,
      DataTransfer:class{files:File[]=[];items={add:(file:File)=>this.files.push(file)}},
      ClipboardEvent:class{constructor(type:string,payload:any){Object.assign(this,{type},payload)}},
      getSelection:()=>({collapse(){}}),
    });
    f.editor.childNodes=[];
    f.editor.dispatchEvent=(event:any)=>{
      pastes++;
      if(result==="sync-failure")return true;
      event[Symbol.for("codex.mobile.file-transfer")]=receipt;
      return false;
    };
    f.window.codexAppendDraft=(text:string)=>{writes.push(text);return writable};
    const ack=()=>f.messages.filter(v=>v.type==="quote-ack");
    const path="/",id="sample";
    f.receive({type:"draft-state",path,present:false});
    f.receive({type:"quote-image",id,path,sequence:0,data:btoa("image")});
    const payload={type:"quote",id,path,text:"original file reference",caption:"image caption",
      images:[{name:"1-a.png",mime:"image/png",parts:1}]};
    f.receive(payload);
    expect(ack()).toHaveLength(0);
    if(result!=="sync-failure"){
      f.receive(payload);
      f.state({});
      expect(writes).toEqual([]);
      if(result==="different-thread"){
        f.location.pathname="/thread/other";
        f.window.emit("popstate");f.flush();
        f.receive({type:"draft-state",path:f.location.pathname,present:false});
      }else if(result==="different-channel"){
        f.window.emit("message",{data:"codex.mobile/1",source:null,ports:[{
          postMessage(s:string){f.messages.push(JSON.parse(s))},close(){},
        }]});
        f.flush();
      }
      finish(result!=="failure");
      await Promise.resolve();
      f.flush();
    }
    expect(pastes).toBe(1);
    expect(ack()).toHaveLength(0);
    if(result.startsWith("different-")){
      expect(writes).toEqual([]);
      continue;
    }
    const expected=result==="success"?"image caption":"original file reference";
    expect(writes).toEqual([expected]);
    writable=true;
    f.state({});
    expect(writes).toEqual([expected,expected]);
    expect(ack()).toEqual([{type:"quote-ack",id,path}]);
    expect(pastes).toBe(1);
  }
});

test("invalid or incomplete image transfers preserve the workspace references and never paste",()=>{
  for(const reason of ["wrongPath","missing","gap","tooLarge","badName","badType","tooMany","badBase64"]){
    let attempts=0;
    const f=fixture(undefined,{atob,File,DataTransfer:class{constructor(){attempts++}}});
    const added:string[]=[];
    f.window.codexAppendDraft=(text:string)=>{added.push(text);return true};
    f.receive({type:"draft-state",path:"/",present:false});
    let packet={type:"quote-image",path:"/",id:"x",sequence:0,data:btoa("png")};
    if(reason==="wrongPath")packet.path="/thread/not-here";
    if(reason==="tooLarge")packet.data="A".repeat(262148);
    if(reason==="badBase64")packet.data="????";
    if(reason!=="missing")f.receive(packet);
    if(reason==="gap")f.receive({...packet,sequence:2});
    const image={name:reason==="badName"?"../img.png":"1-img.png",mime:reason==="badType"?"text/html":"image/png",parts:1};
    f.receive({type:"quote",id:"x",path:"/",text:"saved original",caption:"",
      images:Array(reason==="tooMany"?9:1).fill(image)});
    expect(attempts).toBe(0);
    expect(added).toEqual(["saved original"]);
    expect(f.messages.some(v=>v.type==="quote-ack")).toBe(true);
  }
});

test("an Android import ends the skill query without editing ordinary dollar mentions",()=>{
  const f=fixture();
  const added:string[]=[];
  f.window.codexAppendDraft=(text:string)=>{added.push(text);return true};
  f.receive({type:"draft-state",path:"/",present:false});
  const value="notes\n$SOL_WORKSPACE/shared-745d604b-64c/1-weekly notes.txt";
  f.receive({type:"quote",id:"shared",path:"/",text:value});
  f.receive({type:"quote",id:"skill",path:"/",text:"$android-cli"});
  expect(added).toEqual([value+" ","$android-cli"]);
  expect(f.messages.filter(v=>v.type==="quote-ack")).toHaveLength(2);
});

test("the phone reserves only the actual trailing slot when the main bar also references its anchor",()=>{
  const f=fixture();
  const normal=f.document.querySelector;
  const root=f.document.documentElement;
  const styles=new Map<string,string>();
  root.style={setProperty:(k:string,v:string)=>styles.set(k,v),removeProperty:(k:string)=>styles.delete(k)};
  const main=f.document.createElement();
  let slot:any;
  f.document.querySelector=(selector:string)=>selector.includes("titlebar-end-controls")?main:
    selector.includes('[data-app-shell-header-slot="end"]')?slot:normal(selector);
  for(const width of [360,399,400,412]){
    main.offsetWidth=width;
    slot=f.document.createElement();
    slot.offsetWidth=54;
    f.replaceSidebar();
    expect(styles.get("--phone-header-end")).toBe("54px");
  }
  slot=f.document.createElement();
  slot.offsetWidth=104;
  f.replaceSidebar();
  expect(styles.get("--phone-header-end")).toBe("104px");
  slot=null;
  f.replaceSidebar();
  expect(styles.has("--phone-header-end")).toBe(false);
});

test("desktop keeps the renderer title controls intact and the phone layout switch accessible",()=>{
  const f=fixture();
  const normal=f.document.querySelector;
  const host=f.document.createElement();
  const native=f.document.createElement();
  host.append(native);
  f.document.querySelector=(selector:string)=>selector.includes('[data-app-shell-header-slot="end"]')?host:normal(selector);
  const scroller=f.replaceSidebar();
  f.receive({type:"desktop-action",name:"desktop"});
  f.resize();f.resize();
  expect(host.children).toHaveLength(1);
  expect(host.children[0]).toBe(native);
  expect(f.attrs.has("data-phone-title-menu")).toBe(false);
  for(const group of [scroller.children[0],f.replaceSidebar().children[0]]){
    const ids=group.children.map((item:any)=>item.dataset.phoneDestination);
    expect(ids).not.toContain("desktop-menu");
    expect(ids).not.toContain("commands");
    expect(ids).toEqual([
      "phone","mobileTerminal","desktopVoice","dragFile","globe","system","floating","browser","calls",
      "mydot","computer","models","permissions","diagnostics","community","reconnect",
    ]);
    expect(group.children.every((item:any)=>item.getAttribute("aria-expanded")===null)).toBe(true);
    expect(group.children.some((item:any)=>item.getAttribute("aria-haspopup")==="menu")).toBe(false);
  }
  const phone=f.replaceSidebar().children[0].children.find((item:any)=>item.dataset.phoneDestination==="phone");
  phone.emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  f.flush();
  expect(f.attrs.has("data-phone-wide")).toBe(false);
  expect(host.children).toHaveLength(1);
  expect(host.children[0]).toBe(native);
  expect(f.messages.some(m=>m.type==="desktop-menu")).toBe(false);
  const css=readFileSync(new URL("../android/phone.css",import.meta.url),"utf8");
  expect(css).not.toContain("data-phone-title-menu");
  expect(css).not.toContain("desktop-menu");
  expect(source).not.toContain("desktop-menu");
});

test("desktop phone tools require a visible trusted click and retain the current route until delivery",()=>{
  const f=fixture();
  f.location.pathname="/thread/one";
  f.window.emit("popstate");f.flush();
  f.receive({type:"desktop-action",name:"desktop"});
  const group=f.replaceSidebar().children[0];
  const tap=(name:string,isTrusted=true)=>group.children.find((b:any)=>b.dataset.phoneDestination===name)
    .emit("click",{isTrusted,preventDefault(){},stopPropagation(){}});
  const sent=()=>f.messages.filter(m=>m.type==="open");
  tap("dragFile",false);tap("desktopVoice",false);
  f.document.hidden=true;tap("dragFile");f.document.hidden=false;
  tap("desktopVoice");f.location.pathname="/thread/two";f.flush();
  expect(sent()).toHaveLength(0);
  f.window.emit("popstate");f.flush();
  tap("desktopVoice");f.flush();tap("dragFile");f.flush();
  expect(sent()).toEqual([
    {type:"open",page:"desktopVoice",path:"/thread/two"},
    {type:"open",page:"dragFile",path:"/thread/two"},
  ]);
  tap("dragFile");
  f.receive({type:"desktop-action",name:"phone"});
  tap("desktopVoice");f.flush();
  expect(sent()).toHaveLength(2);
});

test("phone tools explain blocked screen modes and wait for a closing drawer without reopening it",()=>{
  let time=0,closes=0;
  const timers:Function[]=[];
  const f=fixture({now:()=>time,clearTimeout(){},setTimeout(fn:Function,ms:number){if(ms<300)timers.push(fn);return 1}});
  f.receive({type:"desktop-action",name:"desktop"});
  const group=f.replaceSidebar().children[0];
  const tap=(name:string)=>group.children.find((b:any)=>b.dataset.phoneDestination===name)
    .emit("click",{isTrusted:true,preventDefault(){},stopPropagation(){}});
  const notices=()=>f.created.filter((n:any)=>n.id==="codex-phone-notice");
  f.state({preview:true});tap("desktopVoice");f.flush();
  f.state({task:true});tap("dragFile");f.flush();
  f.state({});f.browser("layout","one",true);tap("dragFile");f.flush();
  expect(notices()).toHaveLength(3);
  f.browser("close","one");
  f.document.documentElement.hasAttribute=(name:string)=>f.attrs.has(name);
  f.attrs.add("data-codex-drawer-open");
  f.window.__codexMobile={closeIfOpen:()=>{closes++;return true}};
  tap("dragFile");f.flush();
  expect(f.messages.some(m=>m.type==="open")).toBe(false);
  time+=80;f.attrs.delete("data-codex-drawer-open");
  for(const fn of timers.splice(0))fn();
  expect(f.messages.filter(m=>m.type==="open")).toEqual([{type:"open",page:"dragFile",path:"/"}]);
  expect(closes).toBe(1);
});

test("portrait desktop stays readable through the keyboard, rotation and manual zoom",()=>{
  for (const width of [320,360,412,480,600,768]){
    const screen={width,height:915};
    const f=fixture(undefined,{screen,outerWidth:width});
    const meta=f.document.querySelector('meta[name="viewport"]');
    const mobile=meta.content;
    f.receive({type:"desktop-action",name:"desktop"});
    expect(f.attrs.has("data-phone-compact")).toBe(true);
    const fitted=meta.content;
    expect(fitted).toContain("initial-scale=1");
    Object.assign(f.viewport,{width:width/2,scale:2,height:190});
    f.viewport.emit("resize");
    expect(meta.content).toBe(fitted);
    screen.width=f.window.outerWidth=915;screen.height=412;
    f.window.emit("resize");
    expect(meta.content).toContain("width=1180");
    expect(f.attrs.has("data-phone-compact")).toBe(false);
    screen.width=f.window.outerWidth=width;screen.height=915;
    f.window.emit("resize");
    expect(meta.content).toBe(fitted);
    f.receive({type:"desktop-action",name:"phone"});
    expect(meta.content).toBe(mobile);
  }
});

function voiceCorrections(){
  const a=voiceTurn(),calls:any[]=[];
  a.f.window.dispatchEvent=(e:any)=>{
    calls.push({command:e.data.id,text:a.f.editor.innerText,focused:a.f.document.activeElement===a.f.editor});
    a.f.editor.innerText="";
  };
  a.stop.click=()=>{calls.push({command:"stop"})};
  function steer(n:number,halt=false,text="改成红蓝色"){
    const request="54ca1139-1289-1234-a9df-00000000000"+n;
    a.f.receive({type:"chat-voice-steer",id:"speak",path:"/thread/alpha",text,request,halt});
    return request;
  }
  function ack(id:string,turnId="one",hostId="local",text="改成红蓝色"){
    a.f.window.emit("message",{origin:"https://local.test",source:a.f.window,
      data:{type:"mcp-notification",hostId,method:"item/completed",params:{threadId:"alpha",turnId,
        item:{type:"userMessage",id,content:[{type:"text",text}]}}}});
    a.f.flush();
  }
  a.send("speak");
  a.stop.isConnected=true;
  return {a,calls,steer,ack};
}
test("continuous voice waits for the exact visible turn, orders corrections and never clicks twice",()=>{
  const {a,calls,steer,ack}=voiceCorrections();
  const first=steer(1);steer(1);const second=steer(2,false,"现在改成四个");
  expect(calls).toHaveLength(0);
  a.event("turn/started","one","inProgress");a.render("one","已处理");a.advance(360);
  expect(calls).toHaveLength(1);
  expect(calls[0]).toEqual({command:"composer.steer",text:"改成红蓝色",focused:true});
  ack(first,"one","remote");ack("mismatch","another");expect(calls).toHaveLength(1);
  ack(first);expect(calls).toHaveLength(2);
  ack(first,"one","local","现在改成四个");
  ack(second,"one","local","现在改成四个");
  expect(calls[1].text).toBe("现在改成四个");
  a.stop.isConnected=false;
  a.event("turn/completed","one");a.advance(1600);
  expect(a.results()[0].text).toBe("已处理");expect(a.clicks()).toBe(1);
});
test("stop voice directive preempts pending corrections without cancelling a different thread",()=>{
  const {a,calls,steer,ack}=voiceCorrections();
  a.event("turn/started","one","inProgress");a.render("one","处理中");a.advance(310);
  const first=steer(1);steer(2);steer(3,true,"停");ack(first);
  expect(calls).toHaveLength(2);
  expect(calls[1]).toEqual({command:"stop"});
  a.event("turn/completed","one","interrupted");a.advance(420);
  expect(a.f.messages.filter(m=>m.type==="chat-voice-steered" && m.halt && m.accepted)).toHaveLength(1);
  expect(a.results()).toHaveLength(0);
});
test("busy voice never steers a different turn, steals a draft or replays on unknown delivery",()=>{
  for(const mode of ["wrong","draft","timeout","end","hidden"]){
    const {a,calls,steer}=voiceCorrections();
    a.event("turn/started","one","inProgress");a.render(mode==="wrong"?"other":"one","处理中");a.advance(350);
    if(mode==="draft")a.f.editor.innerText="我的草稿";
    if(mode==="end")a.f.state({chatVoice:false});
    if(mode==="hidden")a.f.document.hidden=true;
    steer(1);a.advance(9000);steer(1);
    expect(calls).toHaveLength(mode==="timeout"?1:0);
    expect(a.clicks()).toBe(1);
    if(mode==="draft")expect(a.f.editor.innerText).toBe("我的草稿");
  }
});

test("recycling history coalesces recovery checks without remounting the composer or missing dialogs",()=>{
  const f=fixture();
  expect(f.state({preview:true}).available).toBe(true);
  const doc=f.document,all=doc.querySelectorAll;
  let mounts=0;
  doc.querySelectorAll=(s:string)=>{
    if(s==="[data-codex-composer-root]")mounts++;
    return all(s);
  };
  const turn={nodeType:1,childElementCount:1,
    matches:(s:string)=>s.split(",").includes("[data-turn-key]"),querySelector:()=>null};
  const change={type:"childList",target:doc.body,addedNodes:[turn],removedNodes:[turn]};
  for(let i=0;i<100;i++)f.mutate([change]);
  expect(f.frames).toHaveLength(1);
  f.flush();
  expect(mounts).toBe(0);
  f.mutate([{type:"attributes",attributeName:"data-codex-phone-status",target:turn}]);
  f.flush();
  expect(mounts).toBe(0);
  const controls={...turn,matches:(s:string)=>s.split(",").includes("[data-composer-leading-controls]")};
  f.mutate([change,{...change,addedNodes:[controls]}]);
  f.flush();
  expect(mounts).toBe(1);
  f.mutate([change]);
  expect(f.dialogInTurn(doc.body,true).available).toBe(false);
  expect(f.dialogInTurn(doc.body,false).available).toBe(true);
});

test("desktop call prefers native mic echo processing, preserves constraints and releases the track",async()=>{
  for(const input of [true,{deviceId:{exact:"paired"},noiseSuppression:{exact:false}}]){
    const f=fixture();
    let requested:any,stopped=0;
    const original=async(options:any)=>{
      requested=options;
      return {getAudioTracks:()=>[{readyState:"live",stop(){stopped++}}]};
    };
    const media={getUserMedia:original};
    f.window.navigator={mediaDevices:media};
    f.window.dispatchEvent=()=>true;
    Object.assign(f.location,{origin:"https://local.test",pathname:"/thread/test123"});
    f.flush();
    try{
      f.receive({type:"official-voice-open",path:f.location.pathname,id:"desktop"});
      await media.getUserMedia({audio:input,video:false});
      expect(requested.audio.echoCancellation).toEqual({ideal:true});
      expect(requested.audio.noiseSuppression).toEqual(input===true?{ideal:true}:{exact:false});
      expect(requested.video).toBe(false);
      if(input!==true)expect(requested.audio.deviceId).toEqual({exact:"paired"});
      expect(f.messages.at(-1)).toEqual({type:"official-voice-mic",id:"desktop"});
    }finally{f.receive({type:"official-voice-close",id:"desktop"})}
    expect(media.getUserMedia).toBe(original);
    expect(stopped).toBe(1);
  }
});
