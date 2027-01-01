// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { closeSync, openSync, readFileSync, readSync } from "node:fs";
import { join } from "node:path";
import { brotliDecompressSync, gunzipSync } from "node:zlib";
import { currentDesktop, desktopForPackage } from "../desktop-builds.mjs";
import { androidComposerKeys, compactTextSource, mobileStaleTool, mobileSystemError, patchReplyAnimation } from "../renderer-patches.mjs";
const compactSettledText = Function("return (" + compactTextSource + ")")();

const stock = "p=t.isStreaming&&(t.animate??!0)&&!d,h=null==n";
test("an unrelated renderer with a similar or ambiguous adaptive queue fails closed", () => {
  for (const input of ["", stock, stock + stock, stock.replace("!d", "!r"), "async " + stock]) {
    expect(() => patchReplyAnimation(input)).toThrow("Unexpected chat renderer");
  }
});

test("only the final stream closure renders a localized progress check, without the original endpoint",()=>{
  const i18n=require("../android/i18n.js");
  const error="stream disconnected before completion: stream closed before response.completed";
  for(const [tag,part] of [["zh-CN","部分操作可能已执行"],["zh-TW","部分操作可能已執行"],["en-US","Some actions may have run"],["ja-JP","一部の操作"]]){
    const ctx={__codexMobileI18n:{t:(key:string)=>i18n.t(key,tag)}};
    const render=Function("globalThis","return ("+mobileSystemError+")")(ctx);
    const gateway=[
      "本次回复已中断，请核对当前进度后继续。",
      "模型未返回有效的结束标记。请核对任务进度，未自动重发。",
      "模型连接在结束标记前中断。请核对任务进度，未自动重发。",
      "模型回复在结束标记前中断。请核对已收到的内容后继续，未自动重发。",
      "模型服务连接中断。请先核对任务进度，本次请求未自动重发。",
      "模型响应未完成，请先核对任务状态。",
      "内置模型服务未能完成本次回复。请核对已完成的操作，稍后从上次进度继续，未自动重发。",
    ];
    for(const message of [error,error+", url: http://127.0.0.1:9876/private","stream closed before response.completed.",
      ...gateway,...gateway.map(message=>"stream disconnected before completion: "+message)]){
      const view=render((_name:string,props:any)=>props,"wrap-anywhere",[message],message);
      expect(view["data-codex-phone-interrupted"]).toBe("");
      expect(view.children[0]).toContain(part);
      expect(view.children[0]).not.toMatch(/127\.0|response\.completed|private|已重试|已完成/);
    }
    for(const message of ["Reconnecting 1/5", "quoted: "+error,
      "stream closed before responseXcompleted", gateway[0]+" More information",
      "stream disconnected before completion: 工具调用在结束标记前中断，本批工具未交给 CLI 执行。请核对之前的任务进度后继续。 详情"]){
      const parts=[message,{href:"https://example.invalid"}];
      const view=render((_name:string,props:any)=>props,"wrap-anywhere",parts,message);
      expect(view.children).toBe(parts);
      expect(view["data-codex-phone-interrupted"]).toBeUndefined();
    }
  }
});

test("tool receipt, timeout, limit and usage failures retain specific guidance",()=>{
  const i18n=require("../android/i18n.js");
  const cases=[["工具调用在结束标记前中断，本批工具未交给 CLI 执行。请核对之前的任务进度后继续。", "模型返回的工具名称、顺序或参数不完整，本批工具未交给 CLI 执行。请核对之前的进度后继续。"], ["等待模型超时。请先核对进度，再从上次完成处继续。", "等待模型回复超时。请核对任务进度，未自动重发。", "等待模型继续返回内容超时。已保留收到的文字，请核对任务进度。未自动重发。"], ["已达到本次输出上限。请核对已写入的内容，再分段继续。", "模型达到输出上限，回复尚未完成。请核对当前进度后分段继续。"], ["内置模型未返回完整用量信息，无法确认本轮结束。请核对任务进度，未自动重发。"]];
  for(const [lang,expected] of [["zh-CN",["这批操作未执行","超时","长度上限","用量信息"]],["en-US",["No actions in this batch ran","timed out","length limit","Usage details"]]] as const){
    const render=Function("globalThis","return ("+mobileSystemError+")")({__codexMobileI18n:{t:(s:string)=>i18n.t(s,lang)}});
    for(const [i,group] of cases.entries())for(const reason of group){
      const message="stream disconnected before completion: "+reason;
      const view=render((_name:string,props:any)=>props,"wrap-anywhere",[message],message);
      expect(view["data-codex-phone-interrupted"]).toBe("");
      expect(view.children[0]).toContain(expected[i]);
      expect(view.children[0]).not.toContain("stream disconnected");
    }
  }
});

test("system errors keep the raw report behind an explicit local disclosure and only mark recoverable work",()=>{
  const i18n=require("../android/i18n.js");
  const samples:[string,string,string,boolean,number][]=[
    ["unexpected status 401 Unauthorized: invalid_api_key","auth","身份验证",false,401],
    ["stream disconnected before completion: unexpected status 403 Forbidden: access denied","access","无权",false,403],
    ["unexpected status 403 Forbidden: 模型服务拒绝授权（HTTP 403），请检查模型设置中的账号和密钥。, url: http://127.0.0.1:40279/v1/responses","forbidden","访问限制",false,403],
    ["unexpected status 401 Unauthorized: 模型服务拒绝授权（HTTP 401），请检查模型设置中的账号和密钥。","auth","身份验证",false,401],
    ["HTTP 403 Forbidden","forbidden","中转服务",false,403],
    ["unexpected status 403 Forbidden: request blocked at relay","forbidden","访问限制",false,403],
    ["unexpected status 403 Upstream Error: 模型服务拒绝了本次请求（HTTP 403）。请检查模型或中转服务的访问限制。","forbidden","中转服务",false,403],
    ["unexpected status 403 Forbidden: 当前地区不可用（HTTP 403）。请查看模型服务的开放地区或切换模型。, url: http://127.0.0.1:37289/v1/responses","region","当前地区",false,403],
    ["unexpected status 403 Forbidden: 模型服务的访问或内容策略拒绝了本次请求（HTTP 403）。请检查服务规则。, url: http://127.0.0.1:37289/v1/responses","policy","模型服务",false,403],
    ["unexpected status 403 Forbidden: 当前模型暂无可用通道（HTTP 403）。请稍后再试或切换模型。, url: http://127.0.0.1:37289/v1/responses","channel","当前模型",false,403],
    ["unexpected status 403 Forbidden: 上游拒绝了请求（HTTP 403），未说明具体访问限制。请在模型设置里对当前模型点「测试并同步」。, url: http://127.0.0.1:37289/v1/responses","unexplained","上游拒绝",false,403],
    ["unexpected status 403 Forbidden: 模型服务可用额度不足（HTTP 403），请检查服务余额或切换模型。","quota","额度不足",false,403],
    ["unexpected status 403 Forbidden: 模型服务已限流（HTTP 403），请稍后再试。","limit","请求过于频繁",false,403],
    ["unexpected status 403 Forbidden: 身份验证失败（HTTP 403），请检查模型设置中的账号和密钥。","auth","身份验证",false,403],
    ["unexpected status 403 Forbidden: 模型服务未开放当前模型（HTTP 403），请检查所选模型。","model","未开放当前模型",false,403],
    ["unexpected status 403 Forbidden: 本次输入过长（HTTP 403），请缩小附件或分段发送。","size","输入过长",false,403],
    ["unexpected status 403 Forbidden: 模型授权或服务条件已变化，请在模型服务中重新确认。","access","重新确认",false,403],
    ["stream disconnected before completion: 模型服务已限流（HTTP 403），请稍后再试。","limit","请求过于频繁",false,403],
    ["unexpected status 403 Forbidden: rate_limit_exceeded","limit","请求过于频繁",false,403],
    ["unexpected status 403 Forbidden: invalid_api_key","auth","身份验证",false,403],
    ["unexpected status 403 Forbidden: model_not_found","model","模型名称",false,403],
    ["HTTP 402 Payment Required","quota","额度",false,402],
    ["stream disconnected before completion: insufficient balance","quota","额度",false,0],
    ['unexpected status 429 Too Many Requests: {"error":{"code":"insufficient_quota"}}',"quota","额度",false,429],
    ["HTTP 429 Too Many Requests","limit","请求过于频繁",false,429],
    ["request timed out","timeout","超时",true,0],
    ["unexpected status 524 Upstream Error: 模型服务暂不可用（上游 HTTP 524）。请检查服务状态并核对任务回执后再继续，本次请求未自动重发。","timeout","超时",true,524],
    ["HTTP 524 Upstream Error","timeout","超时",true,524],
    ["HTTP 504 Gateway Timeout","timeout","超时",true,504],
    ["unexpected status 502 Bad Gateway: 模型服务返回 HTTP 502。请核对任务进度后继续。, url: http://127.0.0.1:1234/v1/responses","service","模型服务",true,502],
    ["HTTP 503 Service Unavailable","service","模型服务",true,503],
    ["unexpected status 502 Bad Gateway: 模型服务返回的数据无法解析。请核对接口协议，本次请求未自动重发。","format","接口协议",false,502],
    ["unexpected status 502 Bad Gateway: 无法解析模型服务地址，请检查网络或模型设置。","network","无法解析",false,502],
    ["unexpected status 502 Bad Gateway: 无法与模型服务建立安全连接，请检查网络与证书。","network","证书",false,502],
    ["unexpected status 502 Bad Gateway: 模型授权暂时未能完成，本条尚未发送。请检查网络和模型服务状态。","service","尚未发送",false,502],
    ["unexpected status 400 Bad Request: 模型未接受本次输入，请核对当前附件和工具格式。","request","工具格式",false,400],
    ["unexpected status 400 Bad Request: 当前模型不符合所选服务的要求，请在模型设置中重新选择。","model","重新选择",false,400],
    ["unexpected status 503 Service Unavailable: 模型服务暂不可用（上游 HTTP 503）。请检查服务状态并核对任务回执后再继续，本次请求未自动重发。, url: https://private.invalid, request id: x1","service","未自动重发",true,503],
    ["unexpected status 429 Too Many Requests: 手机上的模型请求正在排队，本条尚未发出。请等待其他任务结束。","limit","尚未发出",false,429],
    ["unexpected status 502 Bad Gateway: 未能建立模型连接，本条尚未发出。请检查网络后继续。","service","尚未发出",false,502],
    ["unexpected status 503 Service Unavailable: 内置模型服务暂时不可用，无需个人充值。请核对任务进度，稍后继续或切换模型。","service","无需个人充值",false,503],
    ["HTTP 404 Not Found","model","模型名称",false,404],
    ["HTTP 413 Payload Too Large","size","附件",false,413],
    ["HTTP 400 Bad Request","request","输入",false,400],
    ["stream disconnected before completion: error sending request for url (https://private.invalid)","network","网络",true,0],
    ["Error: connect ECONNRESET","network","网络",true,0],
    ["spawn failed: ENOSPC","storage","存储空间",false,0],
    ["Permission denied (os error 13)","permission","权限",false,0],
    ["app-server exited: ENOENT","local","手机",false,0],
    ["TypeError: <img src=x onerror=bad()>","unknown","展开原文",false,0],
    ['{"error":{"message":"sensitive diagnostic"}}',"unknown","展开原文",false,0],
    ["stream disconnected before completion: stream closed before response.completed (!)","unknown","展开原文",false,0],
  ];
  const jsx=(type:unknown,props:any)=>({type,props});
  const api={...i18n,errorLabel:(kind:string)=>i18n.errorLabel(kind,"zh-CN"),t:(key:string)=>i18n.t(key,"zh-CN")};
  const render=Function("globalThis","return ("+mobileSystemError+")")({__codexMobileI18n:api});
  for(const [message,kind,part,resumable,status] of samples){
    let open=false;
    const view=render(jsx,"wrap-anywhere",Object.freeze([message]),message,()=>[open,(v:boolean)=>open=v]);
    expect(view.props["data-codex-phone-problem"]).toBe(kind);
    expect(view.props["data-codex-phone-status"]??0).toBe(status);
    expect(view.props["data-codex-phone-interrupted"]==="").toBe(resumable);
    const [summary,original]=view.props.children;
    expect(summary).toContain(part);
    if(status===403 || status>=500)expect(summary).toContain("HTTP "+status);
    expect(JSON.stringify(view)).not.toContain(message);
    const inspect=()=>original.type().props.children;
    const [button,raw]=inspect();
    expect(button.props["aria-expanded"]).toBeFalse();
    expect(button.props.type).toBe("button");
    expect(button.props.children).toBe("查看错误原文");
    expect(raw).toBeNull();
    button.props.onClick({stopPropagation(){}});
    const [hide,details]=inspect();
    expect(hide.props["aria-expanded"]).toBeTrue();
    expect(details.type).toBe("span");
    expect(details.props.children).toBe(message);
    hide.props.onClick({stopPropagation(){}});
    expect(inspect()[1]).toBeNull();
  }
  for (const message of ["Reconnecting 1/5","本次请求已停止。","unexpected status 409 Conflict: 本次请求已停止。",
    "stream disconnected before completion: tool invocation failed: permission denied","Command failed: timeout",
    "请先在设置中配置模型。","Visit https://example.invalid to manage your access."]) {
    const parts=[message,{href:"https://example.invalid"}];
    const {props}=render(jsx,"wrap-anywhere",parts,message);
    expect(props.children).toBe(parts);
    expect(props["data-codex-phone-interrupted"]).toBeUndefined();
  }
});

test("generic 403 copy is distinct from an account denial and never echoes provider hints",()=>{
  const i18n=require("../android/i18n.js");
  const jsx=(type:unknown,props:any)=>({type,props});
  for (const [lang,part] of [["zh-CN","中转服务"],["en-US","relay service"],["zh-TW","中轉服務"],["ja-JP","中継サービス"]]){
    const api={errorLabel:(kind:string)=>i18n.errorLabel(kind,lang)};
    const render=Function("globalThis","return ("+mobileSystemError+")")({__codexMobileI18n:api});
    for(const suffix of ["","请重新登录 PRIVATE_TEXT","工具 PRIVATE_TEXT","尚未发送 PRIVATE_TEXT"]){
      const raw="unexpected status 403 Forbidden: "+suffix;
      const {props}=render(jsx,"wrap-anywhere",[raw],raw);
      expect(props["data-codex-phone-problem"]).toBe("forbidden");
      expect(props["data-codex-phone-interrupted"]).toBeUndefined();
      const label=props.children[0];
      expect(label).toContain(part);
      if(lang==="zh-CN")expect(label).toBe("模型服务拒绝了本次请求（HTTP 403）。请检查模型或中转服务的访问限制。");
      expect(JSON.stringify(props)).not.toContain("PRIVATE_TEXT");
    }
    for(const hint of ["尚未发出","尚未发送","无需个人充值","请重新登录","在模型服务中重新确认"]){
      const raw="unexpected status 502 Bad Gateway: "+hint+" PRIVATE_TEXT";
      const {props}=render(jsx,"wrap-anywhere",[raw],raw);
      expect(props["data-codex-phone-problem"]).toBe("service");
      expect(props.children[0]).toBe("HTTP 502 · "+api.errorLabel("service"));
      expect(JSON.stringify(props)).not.toContain("PRIVATE_TEXT");
    }
  }
});

// The private renderer must never be committed as a text fixture.
const runtime = process.env.CODEX_WEB_TEST_RUNTIME;

// Execute the pinned reader with observable stores. A silent subscribe alone
// is insufficient: React also checks getSnapshot directly after layout.
function checkReaderSubscriptions(source: string) {
  const start=source.indexOf("s4Bx:(function(e,t,n)"), end=source.indexOf("),GFOV:",start);
  expect(start).toBeGreaterThan(0);
  expect(end).toBeGreaterThan(start);
  let reduced=false, shown=true, subscribed=0, snapshot={source:"",streamId:"",text:""};
  const subscribe=()=>{subscribed++;return ()=>{}};
  const buffer={subscribe,getSnapshot:()=>snapshot,update:(text:string,streamId:string)=>{
    snapshot={source:text,streamId,text};
  }};
  const stores:Function[]=[];
  const deps:any={
    tB0X:{c:(n:number)=>Array(n).fill(Symbol.for("react.memo_cache_sentinel"))},
    PsLZ:{useState:()=>[buffer],useLayoutEffect:(f:Function)=>f(),
      useSyncExternalStore:(sub:Function,get:Function)=>{sub(()=>{})();stores.push(get);return get()}},
    S2BD:{I:()=>reduced}, WSBH:{A:()=>null,X:()=>({get:()=>false})},
    a9sD:{$:subscribe,Z:()=>shown}, DYLt:{F(){}},
  };
  const mod:any={};
  Function("return "+source.slice(start+5,end+1))()(null,mod,
    Object.assign((id:string)=>deps[id],{d:Object.assign}));
  const read=(text:string,enabled:boolean,external=false,id="a")=>{
    subscribed=stores.length=0;
    const out=mod.r({text,enabled,streamId:id,children:(value:string)=>value,buffer:external?buffer:undefined});
    expect(subscribed).toBe(external||enabled&&!reduced?2:0);
    return out;
  };
  const long="中🙂\n\n```js\n"+"let x = 1;\n".repeat(5000);
  expect(read(long,false)).toBe(long);
  const last=stores[1]();
  expect(read(long+"```\n尾",false)).toBe(long+"```\n尾");
  expect(stores[1]()).toBe(last);
  expect(snapshot.text).toBe(long+"```\n尾");
  expect(read(snapshot.text+"追加",true)).toBe(long+"```\n尾");
  expect(read("new",true,false,"b")).toBe("new");
  shown=false;
  expect(read("new hidden",true,false,"b")).toBe("new hidden");
  shown=true;
  reduced=true;
  expect(read("reduced",true)).toBe("reduced");
  expect(read("external",false,true)).toBe("external");
}

test.skipIf(!runtime)("pinned chat applies both streaming stages, migrates the old patch and supports repacks", () => {
  const desktop = desktopForPackage(JSON.parse(readFileSync(join(runtime!, "scratch/asar/package.json"), "utf8")));
  const patch = (source: string) => patchReplyAnimation(source, desktop);
  const index = JSON.parse(readFileSync(join(runtime!, "web.index.json"), "utf8"));
  const [start, size, codec] = index["/assets/async/" + desktop.chat];
  const fd = openSync(join(runtime!, "web.pack"), "r");
  const bytes = Buffer.alloc(size);
  try { expect(readSync(fd, bytes, 0, size, start)).toBe(size) } finally { closeSync(fd) }
  const original = (codec === 2 ? brotliDecompressSync(bytes) : codec === 1 ? gunzipSync(bytes) : bytes).toString();
  const patched = patch(original);
  expect(patch(patched)).toBe(patched);
  if (desktop === currentDesktop) {
    checkReaderSubscriptions(patched);
    // Check the shipped banner and inline activity branch, including restored
    // conversations. Only its presentation changes, not native diagnostics.
    expect(mobileSystemError).toContain("本次回复已中断，请核对当前进度后继续。");
    const pos=patched.indexOf(mobileSystemError);
    expect(pos).toBeGreaterThan(0);
    const start=patched.lastIndexOf("function eI(e){",pos);
    const end=patched.indexOf("function eE(e){",pos);
    expect(start).toBeGreaterThan(0);
    expect(end).toBeGreaterThan(pos);
    // Run the real pinned component. Only replace its React/store adapters,
    // keeping both render paths, the selected copy and diagnostic props.
    const i18n=require("../android/i18n.js");
    const jsx=(type:string,props:object)=>({type,props});
    const content="stream disconnected before completion: stream closed before response.completed";
    for(const inline of [true,false]){
      const adapters={
        r:{jsx,jsxs:jsx},i:{c:(n:number)=>Array(n).fill(Symbol.for("react.memo_cache_sentinel"))},
        a:{g:()=>({}),W:()=>null},G:{},ev:new Set(),c:{L:()=>({kind:"none"})},eb:{},ee:{},
        h:{useContext:()=>inline?"activity":"history",useEffectEvent:(f:Function)=>f,useEffect(){},useState:()=>[null,null]},
        A:{T:()=>null,D:()=>null},u:{J:{lexInline:(raw:string)=>[{type:"text",raw}]}},
        J:{o:"inline"},N:{l:"banner"},W:{},K:{F:"diagnostics"},v:"observer",
        globalThis:{__codexMobileI18n:{t:(key:string)=>i18n.t(key,"zh-CN")}},
      };
      const component=Function(...Object.keys(adapters),"return ("+patched.slice(start,end)+")")(...Object.values(adapters));
      const item=Object.freeze({type:"system-error",id:"item",content,guidedDiagnostics:{additionalDetails:"origin"}});
      const tree=component({item,conversationId:"test",hostId:"local",icon:"test"});
      const [view,diagnostics]=tree.props.children.props.children;
      expect(view.type).toBe(inline?"inline":"banner");
      const span=inline?view.props.summary:view.props.content;
      expect(span.props.children[0]).toContain("请先核对进度");
      expect(span.props["data-codex-phone-interrupted"]).toBe("");
      expect(diagnostics.props.errorMessage).toBe(content);
      expect(diagnostics.props.additionalDetails).toBe("origin");
    }
    expect(patched.includes('if(t.willRetry)return i.push({type:"stream-error"')).toBeTrue();
    const toolPos=patched.indexOf(mobileStaleTool);
    const toolStart=patched.lastIndexOf("function eR(e){",toolPos),toolEnd=patched.indexOf("function eN(e){",toolPos);
    expect(toolStart).toBeGreaterThan(0);
    expect(toolEnd).toBeGreaterThan(toolPos);
    const toolAdapters={
      r:{jsx},i:{c:(n:number)=>Array(n).fill(Symbol.for("react.memo_cache_sentinel"))},
      a:{g:()=>({}),W:()=>null},et:{},ec:{},c:{L:()=>null},X:{F:"alert"},eD:"action",eN:"success",
      globalThis:{__codexMobileI18n:{errorLabel:(k:string)=>i18n.errorLabel(k,"zh-CN")}},
    };
    const toolComponent=Function(...Object.keys(toolAdapters),"return ("+patched.slice(toolStart,toolEnd)+")")(...Object.values(toolAdapters));
    const invocation={server:"sol_bridge",tool:"sol_vscreen_skydive"};
    const receipt="STALE_SCREEN: no input sent. Recheck the current send control and draft.";
    const batch="do_steps stopped at step 1/1:\n1. [tap] FAIL: "+receipt;
    const treeOutput="\n\n--- UI Tree (state=s9, pkg=test, 720x1680, total=1) ---\n[1] Send";
    const frame="\n\nVIRTUAL_SCREEN frame=8 age_ms=22 image=attached";
    const renderTool=(error:string,options:any={})=>{
      const row={item:Object.freeze({type:"mcp-tool-call",invocation,result:{type:"error",kind:"tool",error},...options})};
      const alert=toolComponent({row});
      if(options.result?.type==="success"){expect(alert.type).toBe("success");return null}
      expect(alert.type).toBe("alert");
      expect(alert.props.level).toBe("danger");
      expect(alert.props.actions.type).toBe("action");
      expect(alert.props.actions.props.row).toBe(row);
      return alert.props.children.props.children;
    };
    for(const error of [receipt,batch+treeOutput,batch+frame+treeOutput,receipt+frame,receipt+treeOutput]){
      const details=renderTool(error);
      expect(details.type).toEqual("details");
      expect(details.props.open).toBeUndefined();
      const [summary,raw]=details.props.children;
      expect(summary.type).toEqual("summary");
      expect(summary.props.children).toContain("本步操作");
      expect(raw.props.children).toBe(error);
    }
    for(const error of [batch.replace("1/1","2/2")+treeOutput,batch.replace("no input sent","pending")+treeOutput,treeOutput+"\n"+receipt,receipt+" Check first!",batch+"\nOther failure"])
      expect(renderTool(error)).toBe(error);
    for(const options of [{invocation:{...invocation,server:"other"}},{invocation:{...invocation,tool:"other"}},
      {type:"exec"},{result:{type:"error",kind:"protocol",error:batch}}])expect(renderTool(batch,options)).toBe(batch);
    expect(renderTool(batch,{result:{type:"success",error:batch}})).toBeNull();
    // A self-build may start with the Android 1120 renderer (all earlier
    // patches present). Exercise its actual keymap without copying its code.
    const legacy = patched
      .replace('r=!1===tn||eQ()&&!tj.dom.hasAttribute("data-codex-composer");', 'r=!1===tn||eQ();')
      .replace('return/*mobile-pending-enter*/(', 'return(navigator.platform.startsWith("Win")||!window.matchMedia("(pointer: coarse)").matches)&&(')
      .replace('...('+androidComposerKeys+')(eL.f,t=>tS.handleKeyEvent(t)),mousedown:',
               'beforeinput:eL.f,keydown:(e,t)=>tS.handleKeyEvent(t),mousedown:');
    expect(legacy.includes(androidComposerKeys)).toBe(false);
    expect(patch(legacy)===patched).toBe(true);
    const rule=patched.match(/,Enter:(\(e,t\)=>\{if\(V\.v\(V\.G\.getState\(e\)\).*?\}),"Mod-Enter":/)![1];
    const press=Function("tk","multiline","chat","tn","code","popup",`
      const V={v:x=>x,G:{getState:()=>popup}}, eQ=()=>true;
      const tj={dom:{hasAttribute:()=>chat}},X={f:()=>multiline},E={p:()=>"code"};
      const tI=()=>"submit",tg=()=>"line",t_=()=>"line";
      return (${rule})({selection:{$from:{parent:{type:code?"code":"text"}}},schema:{nodes:{code_block:"code"}}});
    `);
    expect(press("enter",false,true)).toBe("submit");
    expect(press("enter",true,true)).toBe("submit");
    expect(press("cmdIfMultiline",false,true)).toBe("submit");
    expect(press("cmdIfMultiline",true,true)).toBe("line");
    expect(press("cmdAlways",false,true)).toBe("line");
    expect(press("enter",false,true,false)).toBe("line");
    expect(press("enter",false,false)).toBe("line");
    expect(press("cmdIfMultiline",false,true,undefined,true)).toBe("code");
    expect(press("enter",false,true,undefined,false,true)).toBe(true);
  }
  expect(() => patch(patched + " ")).toThrow();
  expect(() => patch(original + stock)).toThrow();
  const expression = patched.match(/p=(t\.isStreaming[^,]+),h=null==n/)![1];
  const queue = Function("t", "d", "globalThis", "return " + expression);
  const fade = patched.match(/receivedCodeCloser:"`"===t\.children\[e\.length\]&&\/\[ \\t\\r\\n\]\/\.test\(t\.children\.charAt\(e\.length\+1\)\),animate:([^,]+),fadeSegmentDelayMs/)![1];
  const animateText = Function("t", "d", "p", "return " + fade);
  const queueOnly = patched.replace(",animate:" + fade + ",fadeSegmentDelayMs", ",animate:!d&&t.animate,fadeSegmentDelayMs");
  expect(queueOnly).not.toBe(patched);
  const unmodified = queueOnly.replace("p=" + expression + ",h=null==n", stock);
  expect(unmodified).not.toBe(queueOnly);
  expect(patch(unmodified)).toBe(patched);
  expect(patch(queueOnly)).toBe(patched);
  expect(() => patch(unmodified.replace(",animate:!d&&t.animate,fadeSegmentDelayMs",
    ",animate:" + fade + ",fadeSegmentDelayMs"))).toThrow();
  for (const kind of [undefined, "assistant-message", "user-message", "other"]) {
    for (const isStreaming of [false, true]) for (const animate of [undefined, false, true]) {
      for (const reduce of [false, true]) for (const pref of [false, true, undefined, "true"]) {
        const active = isStreaming && animate !== false && !reduce;
        const props = { isStreaming, animate, textStyle: kind ? {kind} : undefined };
        const queued = queue(props, reduce, {__mobileReplyAnimation:pref});
        expect(queued).toBe(active && (kind !== "assistant-message" || pref === true));
        const original = !reduce && animate;
        const value = animateText(props, reduce, queued);
        const assistantStream = kind === "assistant-message" && isStreaming;
        expect(value).toBe(assistantStream && !queued ? false : original);
        // The renderer interprets an absent animate prop as isStreaming.
        if (assistantStream) expect(value ?? isStreaming).toBe(queued);
      }
    }
  }
});

function textToken() {
  return {
    segmentKeys: [1,2,3,4,5,6],
    parts: [{kind: "text", segments: ["👩🏽‍💻","中"," A","\n","é","！"]}],
    startIndex: 35,
  };
}

test("only already animated plain text is joined, without changing the pending tail or its keys", () => {
  const token = textToken();
  const timeline = {settledKeys: new Set([1,2,3,4,6])};
  const joined = compactSettledText(token, timeline);
  expect(joined.segmentKeys).toEqual([1,5,6]);
  expect(joined.parts[0].segments).toEqual(["👩🏽‍💻中 A\n","é","！"]);
  expect(joined.startIndex).toBe(35);
  expect(token).toEqual(textToken());
  timeline.settledKeys.add(5);
  const done = compactSettledText(token, timeline);
  expect(done.parts[0].segments).toEqual([token.parts[0].segments.join("")]);
  expect(done.segmentKeys).toEqual([1]);
});

test("a selection freezes the existing fade boundary until released", () => {
  const before = Object.getOwnPropertyDescriptor(globalThis, "getSelection");
  let selecting = true;
  Object.defineProperty(globalThis, "getSelection", {configurable:true, value:() => ({isCollapsed:!selecting})});
  try {
    const token = textToken(), timeline = {settledKeys: new Set([1,2,3,4])};
    expect(compactSettledText(token,timeline)).toBe(token);
    selecting = false;
    const first = compactSettledText(token,timeline);
    expect(first.segmentKeys).toEqual([1,5,6]);
    selecting = true;
    timeline.settledKeys.add(5).add(6);
    expect(compactSettledText(token,timeline)).toEqual(first);
    selecting = false;
    expect(compactSettledText(token,timeline).segmentKeys).toEqual([1]);
  } finally {
    if (before) Object.defineProperty(globalThis, "getSelection", before);
    else Reflect.deleteProperty(globalThis, "getSelection");
  }
});

test("non-text decoration, gaps, unrelated timelines and short tokens cannot be folded", () => {
  const done = {settledKeys: new Set([1,2,3,4,5,6])};
  const token = textToken();
  for (const unchanged of [
    {...token,parts:[...token.parts,{kind:"link"}]},
    {...token,parts:[{...token.parts[0],kind:"code"}]},
    {...token,segmentKeys:[1,2,3]},
    {...token,segmentKeys:[1,2,3,7,5,6]},
    {...token,parts:[]},
  ]) expect(compactSettledText(unchanged,done)).toBe(unchanged);
  expect(compactSettledText(token,{})).toBe(token);
  expect(compactSettledText(undefined,done)).toBeUndefined();
});
