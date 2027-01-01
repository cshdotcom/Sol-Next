// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import {expect, test} from "bun:test";
import {join} from "node:path";
import {readFileSync} from "node:fs";
import {Script} from "node:vm";
import {burstProcessorSource, mobileBootstraps, patchMobileBootstrap} from "../startup-patches.mjs";
import {patchWebviewHtml} from "../prepare.mjs";

test("desktop module preload is local, early and idempotent on fresh and imported shells", () => {
  const runtime = "/assets/async/509236.6d399853fc.js";
  const html = '<html><head><!-- PROD_BASE_TAG_HERE -->' +
    `<meta name="codex-primary-runtime-preload" content="${runtime}">` +
    '</head><body><div id="root"></div></body></html>';
  const fresh = patchWebviewHtml(html);
  const link = `<link rel="modulepreload" href="${runtime}">`;
  expect(fresh).toContain(link);
  expect(fresh.indexOf(link)).toBeLessThan(fresh.indexOf('src="/session.js"'));
  expect(fresh).not.toContain(`src="${runtime}"`);
  expect(patchWebviewHtml(fresh, {fromApk: true})).toBe(fresh);
  expect(patchWebviewHtml(fresh.replace(link, ""), {fromApk: true})).toBe(fresh);
  const repeated = fresh.replace(link, link + link);
  expect(patchWebviewHtml(repeated, {fromApk: true})).toBe(fresh);
  const detached = patchWebviewHtml(html, {detached: true});
  expect(detached).toBe(fresh.replace(link, ""));
  for (const source of [fresh, repeated, detached]) {
    expect(patchWebviewHtml(source, {fromApk: true, detached: true})).toBe(detached);
  }
  for (const path of ["", "//outside.com/entry.js", "/assets/async/../entry.js", "/__backend/ipc"]) {
    expect(patchWebviewHtml(html.replace(runtime, path))).not.toContain('rel="modulepreload"');
  }
});

const processor = Function("return (" + burstProcessorSource + ")")();
const delta = (delta: string, extra = {}) => ({
  method: "item/agentMessage/delta",
  params: {threadId: "t", turnId: "u", itemId: "m", delta, ...extra},
});
function harness(kind = "stdio") {
  const owner = {connection: {}, initialized: true, options: {transport: {kind}}};
  const delivered: any[] = [];
  class Lines {
    constructor(readonly options: any) {}
    drainLineQueue(rows: any[]) {
      for (const row of rows) {
        if (typeof row === "function") { row(); continue; }
        const result = this.options.onMessage(row, Buffer.byteLength(JSON.stringify(row)), {});
        expect(result.method).toBe(row.method);
      }
    }
    reset() {}
    setPaused(_: boolean) {}
  }
  const lines = processor(Lines, owner, {onMessage: (message: any) => {
    delivered.push(message);
    return {method: message.method, routeKind: "notification"};
  }});
  return {owner, lines, delivered};
}

test("first text delivered immediately, other deltas coalesced only within one drain", () => {
  const {lines, delivered} = harness();
  const chunks = Array.from({length: 80}, (_, i) => delta("段" + i));
  const text = chunks.map(c => c.params.delta).join("");
  lines.drainLineQueue([delta("首"), () => expect(delivered).toEqual([delta("首")]), ...chunks]);
  expect(delivered).toEqual([delta("首"), delta(text)]);
  expect(chunks[0]).toEqual(delta("段0"));
  lines.drainLineQueue([delta("下")]);
  expect(delivered[2]).toEqual(delta("下"));
});

test("requests, control, approval, command and lifecycle messages keep their order", () => {
  const {lines, delivered} = harness();
  for (const boundary of [
    {method: "turn/completed", params: {status:"interrupted"}},
    {method: "item/commandExecution/requestApproval", id: 5},
    {method: "item/commandExecution/outputDelta"},
    {method: "item/tool/call", id: 9}, {id: 21, result: {}},
    {method: "item/completed"}, {method: "error"},
    {...delta("special"), id: 0}, delta("metadata", {extra: true}),
    delta(""), delta("missing", {itemId: undefined}),
    delta("else", {threadId: "other"}), delta("else", {turnId: "other"}), delta("else", {itemId: "other"}),
  ]) {
    lines.drainLineQueue([delta("a"), delta("b"), delta("c"), boundary, delta("d"), delta("e"), delta("f")]);
    expect(delivered.splice(0)).toEqual([delta("a"), delta("bc"), boundary, delta("d"), delta("ef")]);
  }
});

test("discard unsent stale text on reset and reconnection, drain before pause", () => {
  const {owner, lines, delivered} = harness();
  lines.drainLineQueue([delta("1"), delta("2"), () => lines.reset(), delta("3"), delta("4"),
    () => {owner.connection = {};}, delta("5"), delta("6"), () => lines.setPaused(true)]);
  expect(delivered).toEqual([delta("1"), delta("3"), delta("5"), delta("6")]);
  lines.drainLineQueue([]);
  expect(delivered).toHaveLength(4);
});

test("oversized and non-stdio or pre-initialization traffic retains original messages", () => {
  const normal = [delta("a"), delta("b"), delta("c")];
  const large = [delta("a"), delta("b".repeat(9000)), delta("c".repeat(9000)), delta("d".repeat(20000))];
  for (const [kind, ready, list] of [["ws", true, normal], ["stdio", false, normal], ["stdio", true, large]] as const) {
    const {owner, lines, delivered} = harness(kind);
    owner.initialized = ready;
    lines.drainLineQueue(list);
    expect(delivered).toEqual(list);
  }
});

test("unexpected bootstrap names and partial input fail closed", () => {
  for (const name of [...mobileBootstraps, "unrelated.js"])
    expect(() => patchMobileBootstrap(name, "i=S??g;try{let f=w.flatMap")).toThrow();
});

const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("pinned mobile bootstraps parse, repack identically and reject source drift", () => {
  for (const name of mobileBootstraps) {
    const input = readFileSync(join(runtime!, "scratch/asar/.vite/build", name), "utf8");
    const patched = patchMobileBootstrap(name, input);
    new Script(patched);
    expect(patchMobileBootstrap(name, patched)).toBe(patched);
    expect(() => patchMobileBootstrap(name, patched + " ")).toThrow();
    expect(() => patchMobileBootstrap(name, input + " ")).toThrow();
    if (name.includes("816")) {
      expect(patched).toContain('turnId:I.turn.id}}finally{Promise.resolve()');
      expect(() => patchMobileBootstrap(name, patched.replace("i=S??g;try{let f=w.flatMap", ""))).toThrow();
    } else expect(patched).toContain(burstProcessorSource);
  }
});

import {patchMobileModelPicker, useMobileModelPicker} from "../renderer-patches.mjs";

test("native model selection needs a single local composer and a matching committed render",async()=>{
  const ctx:any={location:{pathname:"/thread/one"}};
  const hook=new Script("("+useMobileModelPicker.toString()+")").runInNewContext(ctx);
  let calls=0,alive=true, saved="";
  function mount(host:string,locked=false,home=false) {
    let remove:any;
    const react={useRef:()=>({current:null}),useLayoutEffect:(fn:Function)=>{remove=fn()}};
    const model={model:"from",reasoningEffort:"high"};
    const picker={selectedModelId:"from",isModelLocked:locked};
    const selection={setDefaultModelAndReasoningEffort:async(id:string)=>{saved=id;return true},
      selectComposerModelAndReasoningEffort:async(id:string,effort:string,_cb:Function,opts:any)=>{
      calls++;
      if(!opts.current())return false;
      model.model=picker.selectedModelId=id;
      model.reasoningEffort=effort;
      return true;
    }};
    hook(react,{kind:home?"new":"local"},host,home?null:"one",null,model,selection,picker);
    return remove;
  }
  expect(mount("remote")).toBeUndefined();
  const call=()=>ctx.__codexApplyMobileModel("next","low","/thread/one",()=>alive);
  const locked=mount("local",true);
  expect(await call()).toBe(false);
  locked();
  const dispose=mount("local"), second=mount("local");
  expect(await call()).toBe(false);
  second();
  alive=false;
  expect(await call()).toBe(false);
  alive=true;
  expect(calls).toBe(0);
  expect(await call()).toBe(true);
  expect(await call()).toBe(true);
  expect(calls).toBe(1);
  expect(saved).toBe("next");
  dispose();
  expect(await call()).toBe(false);
  ctx.location.pathname="/";
  expect(mount("remote",false,true)).toBeUndefined();
  expect(calls).toBe(1);
  const firstHome=mount("local",false,true);
  expect(calls).toBe(2);
  expect([...ctx.__codexMobilePickers][0].current.settings).toEqual({model:"next",reasoningEffort:"low"});
  firstHome();
  const unmountHome=mount("local",false,true);
  expect(calls).toBe(3);
  expect([...ctx.__codexMobilePickers][0].current.settings).toEqual({model:"next",reasoningEffort:"low"});
  expect(await ctx.__codexApplyMobileModel("home","medium","/",()=>alive)).toBe(true);
  expect(saved).toBe("home");
  unmountHome();
  const anotherHome=mount("local",false,true);
  expect(calls).toBe(5);
  expect([...ctx.__codexMobilePickers][0].current.settings).toEqual({model:"home",reasoningEffort:"medium"});
  for (const blocked of ["fast", "priority", "ultrafast", "ultra", "persistent", "smart", "MAX"]) {
    expect(await ctx.__codexApplyMobileModel("astra",blocked,"/",()=>alive)).toBe(false);
  }
  expect(calls).toBe(5);
  expect(await ctx.__codexApplyMobileModel("astra","max","/",()=>alive)).toBe(true);
  expect([...ctx.__codexMobilePickers][0].current.settings).toEqual({model:"astra",reasoningEffort:"max"});
  expect(saved).toBe("astra");
  anotherHome();
});

test("a new settings choice follows local drafts until the user's own picker wins", async () => {
  const ctx:any = {location:{pathname:"/"}, __solredTransport:{socket:{}}};
  const hook = new Script("("+useMobileModelPicker.toString()+")").runInNewContext(ctx);
  const refs:any[] = [];
  let remove:any, slot=0, manual:any, calls=0, writes=0;
  let pause:Promise<unknown> | undefined;
  const settings={model:"B",reasoningEffort:"high",profile:"account",isLoading:false};
  const picker={selectedModelId:"B",isModelLocked:false};
  const select=(id:string)=>{ settings.model=picker.selectedModelId=id; };
  const selection={
    setDefaultModelAndReasoningEffort:async()=>{ writes++; return true; },
    selectComposerModelAndReasoningEffort:async(id:string,_effort:string,_cb:any,opts:any)=>{
      calls++;
      expect(opts.persistAsDefault).toBe(false);
      if(pause) await pause;
      if(!opts.current())return false;
      select(id);
      return true;
    }
  };
  function render(key:string, extra:object={}, host="local", queued:any=null) {
    remove?.();
    slot=0;
    const react={
      useRef:()=>refs[slot++]??={current:null},
      useLayoutEffect:(fn:Function)=>{remove=fn()}
    };
    manual=hook(react,{kind:"new",entrypoint:"home",homeDraftKey:key,...extra},
      host,null,queued,settings,selection,picker);
  }
  render("original");
  expect(await ctx.__codexApplyMobileModel("A","high","/",()=>true)).toBe(true);
  for(const draft of ["first","second","third"]) {
    select("B");
    render(draft);
    expect(settings.model).toBe("A");
    render(draft);
  }
  expect(calls).toBe(4);
  expect(writes).toBe(1);
  select("B");
  render("fourth",{entrypoint:"preview"});
  render("fourth",{placement:"side"});
  render("fourth",{},"remote");
  render("fourth",{remoteExecutionHostId:"ssh"});
  render("fourth",{},"local",{model:"other"});
  settings.profile="other";
  render("fourth");
  settings.profile="account";
  picker.isModelLocked=true;
  render("fourth");
  picker.isModelLocked=false;
  settings.isLoading=true;
  render("fourth");
  expect(calls).toBe(4);
  settings.isLoading=false;
  const pending=Promise.withResolvers<void>();
  pause=pending.promise;
  render("fourth");
  expect(calls).toBe(5);
  manual();
  select("manual");
  pending.resolve();
  await pending.promise;
  pause=undefined;
  render("fourth");
  render("fifth");
  expect(settings.model).toBe("manual");
  expect(calls).toBe(5);
  expect(writes).toBe(1);

  // Any outstanding automatic selection must also yield to a manual one.
  const blocked=Promise.withResolvers<void>();
  pause=blocked.promise;
  const request=ctx.__codexApplyMobileModel("B","high","/",()=>true);
  manual();
  blocked.resolve();
  expect(await request).toBe(false);
  expect(writes).toBe(1);
  pause=undefined;
  expect(await ctx.__codexApplyMobileModel("A","high","/",()=>true)).toBe(true);
  ctx.__solredTransport.socket={};
  select("different-account");
  render("next-account");
  expect(settings.model).toBe("different-account");
  remove();
});

test("the mobile picker replaces the old APK hook once and intercepts manual picks only", () => {
  const call='nd=(0,e$.O)({conversationId:t,executionHostId:tV,modelSelection:ni}),';
  const desktop=call+'other=1;function oa(){return blocked?false:na(os(e),n,i,o)}';
  const prior=desktop.replace(call,()=>call+'__mobilePicker=(function useMobileModelPicker(){})(y,tL,tV,t,no,nr,ni,nd),');
  const patched=patchMobileModelPicker(desktop);
  expect(patchMobileModelPicker(prior)).toBe(patched);
  expect(patchMobileModelPicker(patched)).toBe(patched);
  expect(patched.match(/__mobilePicker=/g)).toHaveLength(1);
  expect(patched).toContain(":(__mobilePicker(),na(os(e),n,i,o))");
  expect(()=>patchMobileModelPicker(desktop.replace("na(os", "other(os"))).toThrow();
});

import {mobileAccessNotice,patchMobileAccessNotice} from "../renderer-patches.mjs";

test("only the pinned full-access warning gains a disclosure, with original actions intact", () => {
  const banner='(0,o.jsx)(d.w,{variant:"beacon",ariaLive:"polite",role:"status",leadingVisual:t,title:n,description:h,primaryAction:v,dismissAction:b})';
  const input='function c(){let title={id:"composer.fullAccessWarning.title"};return '+banner+'}';
  const result=patchMobileAccessNotice(input);
  expect(patchMobileAccessNotice(result)).toBe(result);
  expect(result.split(banner)).toHaveLength(2);
  expect(()=>new Script(result)).not.toThrow();
  expect(()=>patchMobileAccessNotice(input+banner)).toThrow();
  expect(()=>patchMobileAccessNotice(input.replace("dismissAction:b","dismissAction:x"))).toThrow();
  expect(()=>patchMobileAccessNotice(input.replace(".title",".other"))).toThrow();
});

test("short screen access summary keeps the live warning, never accepts it, and restores on resize", () => {
  let notify:Function=()=>{},disconnects=0,actions=0;
  const view=new Script("("+mobileAccessNotice.toString()+")").runInNewContext({
    MutationObserver:class {
      constructor(fn:Function){notify=fn}
      observe(){}
      disconnect(){disconnects++}
    },
  });
  const notice={onDismiss(){actions++}};
  const ownerDocument={documentElement:{hasAttribute:(key:string)=>attrs.has(key)},activeElement:null as any};
  const attrs=new Set<string>();
  const node={ownerDocument,open:false,contains:(v:unknown)=>!!v,
    toggleAttribute:(name:string,on:boolean)=>on?attrs.add(name):attrs.delete(name)};
  const tree=view((tag:string,props:unknown)=>({tag,props}), {},{props:{children:"完整访问权限已开启"}},notice,"zh-CN");
  expect(tree.tag).toBe("details");
  expect(tree.props.children[0].tag).toBe("summary");
  expect(JSON.stringify(tree.props.children[0])).toContain("数据丢失风险");
  expect(tree.props.children[1]).toBe(notice);
  tree.props.ref(node);
  expect(node.open).toBe(true);
  attrs.add("data-codex-short-screen");notify();
  expect(node.open).toBe(false);
  expect(attrs.has("data-compact")).toBe(true);
  node.open=true;notify();
  expect(node.open).toBe(true);
  attrs.delete("data-codex-short-screen");notify();
  expect(node.open).toBe(true);
  expect(attrs.has("data-compact")).toBe(false);
  ownerDocument.activeElement={};
  attrs.add("data-codex-short-screen");notify();
  expect(node.open).toBe(true);
  attrs.add("data-phone-wide");notify();
  expect(attrs.has("data-compact")).toBe(false);
  tree.props.ref(null);
  expect(disconnects).toBe(1);
  expect(actions).toBe(0);
});
