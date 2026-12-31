// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { existsSync, mkdtempSync, readFileSync, realpathSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { runInNewContext } from "node:vm";
import { BrowserWindow } from "../codex-web/src/server/electron";

const source = readFileSync(new URL("../codex-web/src/browser/shim.ts", import.meta.url), "utf8");
const start = source.indexOf("const isAvatarOverlayFrame =");
const end = source.indexOf("function handleIncomingMessage(", start);
if (start < 0 || end < start) throw Error("Missing Mini browser adapter");
const code = new Bun.Transpiler({loader:"ts"}).transformSync(
  source.slice(start, end) + "\nglobalThis.control = handleAvatarOverlayControl;",
);

function fixture(pathname = "/", extras: Record<string,unknown> = {}) {
  const frames: any[] = [], attached: any[] = [];
  const handlers = new Map<string, Function>();
  const scope: any = {
    ...extras,
    isRecord: (x: unknown) => !!x && typeof x === "object",
    window: { location:{pathname}, innerWidth:414, innerHeight:844,
      addEventListener:(key:string, fn:Function) => handlers.set(key,fn) },
    document: {
      activeElement: null, documentElement: {dataset:{}}, querySelectorAll:()=>[],
      addEventListener:(key:string, fn:Function) => handlers.set(key,fn),
      createElement: (tag: string) => ({
        tag, style:{}, attrs:{} as Record<string,string>,
        setAttribute(key:string, value:string) { this.attrs[key] = value; },
        removeAttribute(key:string) { delete this.attrs[key]; },
        blur() { scope.document.activeElement = null; },
        remove() { frames.splice(frames.indexOf(this),1); },
      }),
      body: { append(frame:any) {
        attached.push({...frame.style,inert:frame.inert,tabIndex:frame.tabIndex});
        frames.push(frame);
      }},
    },
  };
  runInNewContext(code,scope);
  return {frames, attached, handlers, ...scope};
}

test("Mini has a measurable transparent layout before attach and waits for Electron show", () => {
  const f = fixture();
  f.control({action:"mount",bounds:{width:356,height:320}});
  expect(f.attached).toHaveLength(1);
  expect(f.attached[0]).toMatchObject({
    display:"block", width:"356px",height:"320px",opacity:"0",pointerEvents:"none",inert:true,tabIndex:-1,
  });
  const frame = f.frames[0];
  expect(frame.src).toBe("/avatar-overlay");
  expect(frame.attrs["aria-hidden"]).toBe("true");
  f.control({action:"pointer",ignore:false});
  f.control({action:"bounds",bounds:{width:811,height:330}});
  expect(frame.style).toMatchObject({width:"398px",height:"330px",opacity:"0",pointerEvents:"none"});
  f.control({action:"show"});
  // The transparent frame cannot intercept input before its clipped scene mounts.
  expect(frame.style).toMatchObject({opacity:"1",pointerEvents:"none"});
  expect(frame.inert).toBe(false);
  expect(frame.tabIndex).toBe(0);
  expect(frame.attrs["aria-hidden"]).toBeUndefined();
  expect(f.frames).toHaveLength(1);
});

test("Mini hides without stealing focus or accepting pointer updates, then reopens and closes", () => {
  const f = fixture();
  f.control({action:"show",bounds:{width:420,height:320}});
  const frame = f.frames[0];
  f.document.activeElement = frame;
  f.control({action:"hide"});
  expect(f.document.activeElement).toBeNull();
  f.control({action:"pointer",ignore:false});
  f.window.innerWidth = 324;
  f.handlers.get("resize")!();
  expect(frame.style).toMatchObject({display:"block",width:"308px",opacity:"0",pointerEvents:"none"});
  expect(frame.inert).toBe(true);
  expect(frame.tabIndex).toBe(-1);
  f.control({action:"show",ignore:true,forward:true});
  expect(frame.style).toMatchObject({opacity:"1",pointerEvents:"none"});
  expect(f.attached).toHaveLength(1);
  const composer = f.document.activeElement = {};
  f.control({action:"close"});
  expect(f.document.activeElement).toBe(composer);
  expect(f.frames).toHaveLength(0);
  f.control({action:"mount"});
  expect(f.frames[0].style).toMatchObject({width:"220px",opacity:"0"});
});

test("Mini cannot mount a nested overlay inside itself", () => {
  const f = fixture("/avatar-overlay");
  f.control({action:"mount"});
  f.control({action:"show"});
  expect(f.frames).toHaveLength(0);
});

test("Mini fits a desktop scene through display:contents, clips gaps for touch, and stops watching on close", () => {
  let pending: (() => void) | null = null;
  let disconnected = 0;
  class Observer {
    observe() {}
    disconnect() { disconnected++; }
  }
  const f = fixture("/", {
    requestAnimationFrame: (cb: () => void) => { pending = cb; return 1; },
    cancelAnimationFrame: () => { pending = null; },
    MutationObserver: Observer, ResizeObserver: Observer,
  });
  const paint = () => {
    const cb = pending;
    pending = null;
    if (!cb) throw Error("Mini did not request layout");
    cb();
  };
  f.window.innerWidth = 1180;
  f.window.innerHeight = 426;
  f.control({action:"mount",bounds:{width:811, height:330}});
  const frame = f.frames[0];
  // Real landscape values from Android's compact-window. A 330px-high
  // iframe was showing a tray and a sprite with y positions over 600px.
  const boxes = [[465,602,330,141], [675,755,113,123]];
  const transformed = ([x,y,w,h]: number[]) => {
    const [dx,dy,k] = scene.style.transform?.match(/-?[\d.]+/g)?.map(Number) ?? [0,0,1];
    return {left:dx+x*k, top:dy+y*k, width:w*k, height:h*k};
  };
  const items = boxes.map(box => ({
    getBoundingClientRect: () => transformed(box), textContent: "Dewey", children: [],
  }));
  const scene = {
    style:{} as Record<string,string>,
    children: [] as unknown[],
    querySelectorAll: () => [],
  };
  const contents = {
    parentElement:scene, children:items, style:{} as Record<string,string>,
    getBoundingClientRect: () => ({left:0, top:0, width:0, height:0}),
  };
  scene.children.push(contents);
  frame.contentDocument = {
    body:{}, querySelector: () => ({closest: () => ({parentElement:contents})}),
    defaultView: { getComputedStyle: (node: unknown) => ({
      display:node === contents ? "contents" : "block",
      pointerEvents:node === items[0] ? "none" : "auto",
      transform:node === scene ? scene.style.transform || "none" : "none",
    }) },
    addEventListener(){}, removeEventListener(){},
  };
  frame.clientWidth = 811;
  frame.clientHeight = 330;
  frame.onload();
  expect(pending).toBeNull();
  f.control({action:"show",ignore:true,forward:true});
  paint();
  expect(frame.style.pointerEvents).toBe("auto");
  expect(contents.style.transform).toBeUndefined();
  expect(scene.style.transform).toBe("translate(0px,-556px) scale(1)");
  // The clip path alone is not proof that WebView moved the actual sprite.
  expect(transformed(boxes[1]).top).toBe(199);
  for (let i = 0; i < 10; i++) {
    if (i === 5) delete scene.style.transform;
    f.handlers.get("resize")!();
    paint();
    expect(transformed(boxes[1]).top).toBe(199);
  }
  // Two distinct outlines leave the lower left of the tray tappable in chat.
  expect(frame.style.clipPath).toBe('path("M461 42H799V191H461ZM671 195H792V326H671Z")');
  for (const [width, height] of [[320,600],[390,844],[1180,426]]) {
    f.window.innerWidth = width;
    f.window.innerHeight = height;
    f.handlers.get("resize")!();
    frame.clientWidth = parseFloat(frame.style.width);
    frame.clientHeight = parseFloat(frame.style.height);
    paint();
    for (const box of boxes) {
      const {left,top,width:w,height:h} = transformed(box);
      expect(left).toBeGreaterThan(0);
      expect(top).toBeGreaterThan(0);
      expect(left + w).toBeLessThan(frame.clientWidth);
      expect(top + h).toBeLessThan(frame.clientHeight);
    }
  }
  items[0].textContent = "";
  f.handlers.get("resize")!();
  paint();
  expect(frame.style.clipPath).toBe('path("M671 195H792V326H671Z")');
  f.control({action:"pointer",ignore:true,forward:false});
  expect(frame.style.pointerEvents).toBe("none");
  f.control({action:"hide"});
  f.control({action:"pointer",ignore:true,forward:true});
  expect(frame.style.pointerEvents).toBe("none");
  f.control({action:"show"});
  expect(pending).not.toBeNull();
  f.control({action:"close"});
  expect(pending).toBeNull();
  expect(disconnected).toBe(2);
});

function touchMini() {
  const frames = new Set<Function>();
  const handlers = new Map<string, Function>();
  const watched = new Set<unknown>();
  let resize!:Function, mutation!:Function;
  class Observer {
    observe(target:unknown){watched.add(target)}
    unobserve(target:unknown){watched.delete(target)}
    disconnect(){watched.clear()}
  }
  const f = fixture("/", {
    MutationObserver: class extends Observer { constructor(cb:Function){ super(); mutation=cb; } },
    ResizeObserver: class extends Observer { constructor(cb:Function){ super(); resize=cb; } },
    requestAnimationFrame(cb: Function) { frames.add(cb); return 1; },
    cancelAnimationFrame() { frames.clear(); },
  });
  f.control({action:"show", bounds:{width:811, height:330}});
  const frame = f.frames[0];
  frame.getBoundingClientRect = () => ({left:parseFloat(frame.style.left),top:parseFloat(frame.style.top)});
  const scene = {style:{} as Record<string,string>, children:[] as any[], querySelectorAll:()=>[]};
  const sprite = {closest:()=>null};
  const handle = {
    style:{} as Record<string,string>, parentElement:scene, children:[sprite],
    contains:(target:unknown)=>target===sprite,
    getBoundingClientRect(){
      const [x,y,k] = scene.style.transform?.match(/-?[\d.]+/g)?.map(Number) ?? [0,0,1];
      return {left:x+675*k, top:y+755*k, width:113*k, height:123*k};
    },
  };
  scene.children.push(handle);
  frame.contentDocument = {
    body:{}, querySelector:()=>({closest:()=>handle}),
    defaultView:{getComputedStyle:(el:any)=>({display:"block",transform:el.style.transform||"none"})},
    addEventListener:(name:string,cb:Function)=>handlers.set(name,cb),
    removeEventListener:(name:string,cb:Function)=>{if(handlers.get(name)===cb)handlers.delete(name)},
  };
  function paint(){
    frame.clientWidth=parseFloat(frame.style.width);
    frame.clientHeight=parseFloat(frame.style.height);
    for (const cb of frames) { frames.delete(cb); cb() }
  }
  function center(){
    const o=frame.getBoundingClientRect(),r=handle.getBoundingClientRect();
    return [o.left+r.left+r.width/2,o.top+r.top+r.height/2];
  }
  function pointer(type:string,x:number,y:number,extra:object={}){
    const o=frame.getBoundingClientRect();
    handlers.get(type)?.({type,clientX:x-o.left,clientY:y-o.top,target:sprite,
      isTrusted:true,isPrimary:true,pointerId:4,button:0,...extra});
  }
  frame.onload();paint();
  function hits(x:number,y:number) {
    const origin=frame.getBoundingClientRect();
    return frame.style.pointerEvents==="auto" &&
      [...frame.style.clipPath.matchAll(/M(-?\d+) (-?\d+)H(-?\d+)V(-?\d+)H/g)].some((match:any)=>{
        const [l,t,r,b]=match.slice(1).map(Number);
        return x>=l+origin.left && x<r+origin.left && y>=t+origin.top && y<b+origin.top;
      });
  }
  return {f,frame,paint,center,pointer,handlers,handle,hits,resize,mutation,watched};
}

test("Mini parks its transparent drag corners clear of send, even after a chat replacement or IME resize",()=>{
  const {f,paint,center,pointer,hits,resize,mutation,watched}=touchMini();
  f.window.innerWidth=360;
  f.window.innerHeight=683;
  f.handlers.get("resize")!();paint();
  const [x,y]=center();
  pointer("pointerdown",x,y);
  // check9.png, Android screenshot (954,1822), 3 device pixels per CSS pixel.
  pointer("pointermove",270,568);paint();
  expect(hits(318,514)).toBe(true);
  const composer=(top:number,bottom:number)=>({
    isConnected:true, getClientRects:()=>[{}], closest:()=>null,
    getBoundingClientRect:()=>({top,bottom,left:16,right:344,width:328,height:bottom-top}),
  });
  let current=composer(432,541);
  f.document.querySelectorAll=()=>[current];
  const mount=()=>{mutation([{type:"childList",target:{ownerDocument:f.document}}]);paint()};
  mount();
  expect(Math.abs(center()[1]-568)).toBeLessThan(1);
  pointer("pointerup",270,568);paint();
  expect(watched.has(current)).toBe(true);
  expect(hits(318,514)).toBe(false);
  expect(hits(279,530)).toBe(false);
  expect(hits(center()[0],center()[1])).toBe(true);
  const previous=current;
  previous.isConnected=false;
  current=composer(557,665);
  mount();
  expect(watched.has(previous)).toBe(false);
  expect(watched.has(current)).toBe(true);
  expect(hits(318,617)).toBe(false);
  expect(center()[1]).toBeLessThan(557);
  f.window.innerHeight=404;
  current.getBoundingClientRect=composer(258,394).getBoundingClientRect;
  f.handlers.get("resize")!();paint();
  expect(hits(318,352)).toBe(false);
  expect(hits(center()[0],center()[1])).toBe(true);
  current.getBoundingClientRect=composer(192,394).getBoundingClientRect;
  resize();paint();
  expect(hits(265,205)).toBe(false);
  // Clearing the obstruction restores the user's last requested placement.
  current.isConnected=false;
  f.document.querySelectorAll=()=>[];
  f.window.innerHeight=683;
  f.handlers.get("resize")!();paint();
  expect(Math.abs(center()[1]-568)).toBeLessThan(1);
});

test("Mini keeps the composer tappable in a short viewport with no free parking spot",()=>{
  const {f,paint,hits,center}=touchMini();
  f.window.innerHeight=240;
  f.document.querySelectorAll=()=>[{
    isConnected:true, getClientRects:()=>[{}], closest:()=>null,
    getBoundingClientRect:()=>({top:114,bottom:212,left:16,right:398,width:382,height:98}),
  }];
  f.handlers.get("resize")!();paint();
  expect(hits(center()[0],145)).toBe(false);
  expect(hits(center()[0],224)).toBe(true);
});

test("Mini follows the finger even when its transparent frame fills the phone width",()=>{
  const {f,paint,center,pointer,handle}=touchMini();
  expect(handle.style.touchAction).toBe("none");
  const [x,y]=center();
  pointer("pointerdown",x,y);
  pointer("pointermove",x-90,y-160);paint();
  expect(center()).toEqual([x-90,y-160]);
  pointer("pointermove",x-190,y-220);paint();
  expect(center()).toEqual([x-190,y-220]);
  pointer("pointerup",x-220,y-245);paint();
  const chosen=[x-220,y-245];
  expect(center()).toEqual(chosen);
  f.control({action:"bounds",bounds:{x:1400,y:960,width:356,height:320}});paint();
  expect(center()).toEqual(chosen);
  f.control({action:"hide"});f.control({action:"show"});paint();
  expect(center()).toEqual(chosen);
  f.window.innerWidth=844;f.window.innerHeight=414;f.handlers.get("resize")!();paint();
  expect(Math.abs(center()[0]-chosen[0]*844/414)).toBeLessThan(1);
  expect(Math.abs(center()[1]-chosen[1]*414/844)).toBeLessThan(1);
  pointer("pointerdown",center()[0],center()[1]);pointer("pointerup",-500,780);paint();
  expect(center()).toEqual([8+113/2,414-8-123/2]);
});

test("Mini keeps a captured drag through IME height changes and uses the latest viewport",()=>{
  for (const [from,to] of [[683,404],[404,683]]) {
    const {f,paint,center,pointer}=touchMini();
    const resize=(height:number)=>{f.window.innerHeight=height;f.handlers.get("resize")!();paint()};
    resize(from);
    const [x,y]=center();
    pointer("pointerdown",x+5,y-5);
    pointer("pointermove",x-20,y-48);paint();
    resize(to);
    pointer("pointerup",105,174);paint();
    expect(Math.abs(center()[0]-100)).toBeLessThan(1);
    expect(Math.abs(center()[1]-179)).toBeLessThan(1);
  }
});

test("Mini rejects stale drag events after rotation or a width change",()=>{
  for (const rotate of [false,true]) {
    const {f,paint,center,pointer}=touchMini();
    f.window.screen={orientation:{angle:0}};
    const [x,y]=center();
    pointer("pointerdown",x,y);
    pointer("pointermove",x-60,y-40);paint();
    if (rotate) f.window.screen.orientation.angle=180;
    else f.window.innerWidth=360;
    f.handlers.get("resize")!();paint();
    pointer("pointerup",120,180);paint();
    f.window.innerWidth=414;f.window.screen.orientation.angle=0;
    f.handlers.get("resize")!();paint();
    expect(center()).toEqual([x,y]);
  }
});

test("Mini leaves taps and tray controls alone and rolls back interrupted drags",()=>{
  for (const action of ["tap","tray","untrusted","pointercancel","lostpointercapture","multitouch","hide"]) {
    const {f,paint,center,pointer,handlers}=touchMini();
    const [x,y]=center();
    pointer("pointerdown",x,y,action==="tray"?{target:{}}:action==="untrusted"?{isTrusted:false}:{});
    if(action==="tap")pointer("pointerup",x+2,y+3);
    pointer("pointermove",x-230,y-390);paint();
    if(action==="multitouch")pointer("pointerdown",x,y,{pointerId:5,isPrimary:false});
    if(action==="hide"){f.control({action:"hide"});f.control({action:"show"})}
    if(action==="pointercancel"||action==="lostpointercapture")pointer(action,x,y);
    pointer("pointerup",x-230,y-390);paint();
    expect(center()).toEqual([x,y]);
    f.control({action:"close"});
    expect(handlers.size).toBe(0);
  }
});

test("Mini restored before the first phone IPC preserves focus until the real view connects", async () => {
  const bridge = (globalThis as any).__codexElectronIpcBridge;
  const previousSend = bridge.sendToRenderer;
  const previousMode = process.env.SOL_MOBILE;
  const bootstrap = new BrowserWindow({show:false});
  const phone = new BrowserWindow({show:false});
  const mini = new BrowserWindow({show:false});
  try {
    process.env.SOL_MOBILE = "1";
    bridge.sendToRenderer = () => {};
    await mini.loadURL("file:///avatar-overlay");
    expect(BrowserWindow.avatarOverlayOwnerView).toBeNull();
    expect(phone.isFocused()).toBe(true);
    bridge.handleRendererSend("ready", [], phone.id);
    expect(BrowserWindow.avatarOverlayOwnerView).toBe(phone);
    expect(BrowserWindow.getFocusedWindow()).toBe(phone);
    expect(await bridge.handleRendererInvoke("solnext:create-project", [{}], bootstrap.id)).toEqual({error:"connection"});
    expect(await bridge.handleRendererInvoke("solnext:create-project", [{}], phone.id)).toEqual({error:"workspace"});
  } finally {
    for (const win of [mini,phone,bootstrap]) win.destroy();
    bridge.sendToRenderer = previousSend;
    if (previousMode == null) delete process.env.SOL_MOBILE;
    else process.env.SOL_MOBILE = previousMode;
  }
});

for (const route of ["window", "webContents"]) {
  test(`Mini ${route}.loadURL preserves project creation in the focused phone view only`, async () => {
    const bridge = (globalThis as any).__codexElectronIpcBridge;
    const previousSend = bridge.sendToRenderer;
    const env = ["SOL_MOBILE", "CODEX_WEB_WORKSPACE", "SOL_TERMUX_PREFIX"].map(key => [key, process.env[key]] as const);
    const directory = realpathSync(mkdtempSync(join(tmpdir(), "mini-project-")));
    const bootstrap = new BrowserWindow({show:false});
    const phone = new BrowserWindow({show:false});
    const background = new BrowserWindow({show:false});
    let mini: BrowserWindow | undefined;
    try {
      process.env.SOL_MOBILE = "1";
      process.env.CODEX_WEB_WORKSPACE = directory;
      if (!process.env.ANDROID_ROOT) delete process.env.SOL_TERMUX_PREFIX;
      bridge.sendToRenderer = () => {};
      for (const view of [phone, background]) bridge.handleRendererSend("ready", [], view.id);
      phone.focus();
      mini = new BrowserWindow({show:false});
      if (route === "window") await mini.loadURL("file:///avatar-overlay");
      else await (mini.webContents.loadURL as (url:string) => Promise<void>)("file:///avatar-overlay");
      expect(BrowserWindow.avatarOverlayWindow).toBe(mini);
      expect(BrowserWindow.avatarOverlayOwnerView).toBe(phone);
      expect(BrowserWindow.getFocusedWindow()).toBe(phone);
      mini.showInactive();
      mini.focus();
      const create = (view: BrowserWindow) =>
        bridge.handleRendererInvoke("solnext:create-project", [{kind:"git", directory, name:"LogBox"}], view.id);
      expect(await create(mini)).toEqual({error:"connection"});
      expect(await create(background)).toEqual({error:"connection"});
      mini.hide();
      expect(await create(phone)).toEqual({path:join(directory,"LogBox")});
      expect(existsSync(join(directory,"LogBox",".git","HEAD"))).toBe(true);
      mini.close();
      expect(BrowserWindow.avatarOverlayWindow).toBeNull();
      expect(BrowserWindow.avatarOverlayOwnerView).toBeNull();
      expect(phone.isFocused()).toBe(true);
    } finally {
      mini?.destroy();
      for (const win of [background,phone,bootstrap]) win.destroy();
      bridge.sendToRenderer = previousSend;
      for (const [key, value] of env) {
        if (value === undefined) delete process.env[key];
        else process.env[key] = value;
      }
      rmSync(directory, {recursive:true,force:true});
    }
  });
}
