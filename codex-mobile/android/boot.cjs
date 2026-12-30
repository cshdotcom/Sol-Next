"use strict";
const cp = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const env = process.env;
const args = JSON.parse(env.SOL_WEB_ARGS);
delete env.SOL_WEB_ARGS;
const actionGuard=env.SOL_WEB_ACTION_GUARD;
delete env.SOL_WEB_ACTION_GUARD;
// Only the isolated app-server login RPC receives the key, never the desktop renderer or shell.
const openaiKey = env.SOL_WEB_OPENAI_KEY;
delete env.SOL_WEB_OPENAI_KEY;
const bearer = env.SOL_RT_PROXY_TOKEN;
delete env.SOL_RT_PROXY_TOKEN;
env.SOL_MOBILE="1";
env.XDG_CONFIG_HOME = path.join(env.HOME,".config");
const cwd=env.CODEX_WEB_WORKSPACE;
const cli=env.CODEX_CLI_PATH;
if(!cwd || !env.CODEX_HOME || !cli || !fs.existsSync(cli)) throw Error("Missing Codex environment");
for(const dir of [cwd,env.CODEX_HOME,env.CODEX_WEB_USER_DATA,env.XDG_CONFIG_HOME])fs.mkdirSync(dir,{recursive:true,mode:0o700});
if (env.SOL_WEB_PARENT) {
  const key=require("node:crypto").createHash("sha256").update(env.CODEX_HOME).digest("hex").slice(0,20);
  env.SOL_WEB_IPC_DIR=path.join(path.dirname(path.dirname(env.HOME)), "ipc-"+key);
  if (Buffer.byteLength(path.join(env.SOL_WEB_IPC_DIR, "ipc.sock")) > 103) throw Error("IPC path too long");
}
require("./access.cjs").seedAccess(env.CODEX_HOME);
const {mobileAppServerArgs,seedMobileBrowserPreference}=require("./src/server/mobile-config.ts");
seedMobileBrowserPreference();
function loadMobileI18n() {
  try {
    const i18nPath = path.join(__dirname, "scratch/asar/webview/i18n.js");
    if (fs.existsSync(i18nPath)) {
      const api = require(i18nPath);
      if (api && typeof api.t === "function") return api;
    }
  } catch {}
  return null;
}
function readConfiguredLocaleOverride(codexHome) {
  try {
    if (typeof fs.readFileSync !== "function") return null;
    const cfgPath = path.join(codexHome, "config.toml");
    if (!fs.existsSync(cfgPath)) return null;
    const text = fs.readFileSync(cfgPath, "utf8");
    if (!text || !text.trim()) return null;
    const parser = globalThis.Bun && globalThis.Bun.TOML;
    if (parser && typeof parser.parse === "function") {
      const parsed = parser.parse(text);
      const raw = parsed && parsed.desktop && parsed.desktop.localeOverride;
      if (typeof raw === "string" && raw.trim()) return raw.trim();
      return null;
    }
  } catch {}
  return null;
}
function resolveActiveBootLocale(api) {
  const override = readConfiguredLocaleOverride(env.CODEX_HOME);
  if (override) return override;
  const candidates = [];
  if (env.CODEX_WEB_LOCALE) candidates.push(env.CODEX_WEB_LOCALE);
  if (env.CODEX_WEB_PREFERRED_LANGUAGES) {
    for (const part of String(env.CODEX_WEB_PREFERRED_LANGUAGES).split(",")) {
      const tag = part.trim();
      if (tag && !candidates.includes(tag)) candidates.push(tag);
    }
  }
  if (api && typeof api.resolveSupported === "function") {
    for (const candidate of candidates) {
      const supported = api.resolveSupported(candidate);
      if (supported) return supported;
    }
  }
  return candidates[0] || "en-US";
}
function initialWorkspaceLabels(rawLocale, api) {
  if (api && typeof api.t === "function") {
    return {
      workspace: api.t("手机工作区", rawLocale),
      storage: api.t("手机存储", rawLocale),
    };
  }
  const tag = String(rawLocale || "en-US").replace(/_/g, "-").toLowerCase();
  if (/^zh-(?:hans)(?:-|$)/.test(tag)) return { workspace: "手机工作区", storage: "手机存储" };
  if (/^zh-(?:hant|tw|hk|mo)(?:-|$)/.test(tag)) return { workspace: "手機工作區", storage: "手機儲存空間" };
  if (/^zh(?:-|$)/.test(tag)) return { workspace: "手机工作区", storage: "手机存储" };
  if (/^ja(?:-|$)/.test(tag)) return { workspace: "モバイルワークスペース", storage: "端末ストレージ" };
  return { workspace: "Phone workspace", storage: "Phone storage" };
}
function knownDefaultWorkspaceLabels(api) {
  const workspace = new Set(["手机工作区", "手機工作區", "Phone workspace", "モバイルワークスペース", "端末ワークスペース"]);
  const storage = new Set(["手机存储", "手機儲存空間", "Phone storage", "端末ストレージ"]);
  if (api && Array.isArray(api.supportedLocales) && typeof api.t === "function") {
    for (const loc of api.supportedLocales) {
      workspace.add(api.t("手机工作区", loc));
      storage.add(api.t("手机存储", loc));
    }
  }
  return { workspace, storage };
}
const mobileI18n = loadMobileI18n();
const activeBootLocale = resolveActiveBootLocale(mobileI18n);
const wsLabels = initialWorkspaceLabels(activeBootLocale, mobileI18n);
const statePath=path.join(env.CODEX_HOME,".codex-global-state.json");
if (!fs.existsSync(statePath)) {
  const initialRoots=[cwd];
  const rootLabels={[cwd]:wsLabels.workspace};
  try {
    if (fs.existsSync("/storage/emulated/0")) {
      initialRoots.push("/storage/emulated/0");
      rootLabels["/storage/emulated/0"]=wsLabels.storage;
    }
  } catch {}
  fs.writeFileSync(statePath, JSON.stringify({
    "electron-persisted-atom-state":{
      "home-composer-mode-v1":"work",
      "agent-mode-by-host-id":{"local":"full-access"},
      "chatgpt-migration-announcement-completed-v1":true,
      "electron:onboarding-projectless-completed":true,
      "electron:onboarding-welcome-v2-role-state":{roles:["something_else"],personalizedSuggestionsEnabled:false,workMode:"coding"}
    },
    "active-workspace-roots":initialRoots,
    "electron-saved-workspace-roots":initialRoots,
    "electron-workspace-root-labels":rootLabels
  }),{flag:"wx",mode:0o600});
} else if (typeof fs.readFileSync === "function" && typeof fs.writeFileSync === "function") {
  // Refresh generated default labels on language changes while leaving custom user-renamed labels untouched.
  try {
    const rawState = fs.readFileSync(statePath, "utf8");
    const parsedState = JSON.parse(rawState);
    const rootLabels = parsedState && typeof parsedState === "object" ? parsedState["electron-workspace-root-labels"] : null;
    if (rootLabels && typeof rootLabels === "object" && !Array.isArray(rootLabels)) {
      const defaults = knownDefaultWorkspaceLabels(mobileI18n);
      let changed = false;
      if (typeof rootLabels[cwd] === "string" && defaults.workspace.has(rootLabels[cwd]) && rootLabels[cwd] !== wsLabels.workspace) {
        rootLabels[cwd] = wsLabels.workspace;
        changed = true;
      }
      if (typeof rootLabels["/storage/emulated/0"] === "string" && defaults.storage.has(rootLabels["/storage/emulated/0"]) && rootLabels["/storage/emulated/0"] !== wsLabels.storage) {
        rootLabels["/storage/emulated/0"] = wsLabels.storage;
        changed = true;
      }
      if (changed) {
        const tmpState = statePath + ".tmp-" + process.pid + "-" + Date.now();
        fs.writeFileSync(tmpState, JSON.stringify(parsedState), { mode: 0o600 });
        if (typeof fs.renameSync === "function") fs.renameSync(tmpState, statePath);
        else fs.writeFileSync(statePath, JSON.stringify(parsedState), { mode: 0o600 });
      }
    }
  } catch {}
}
const nativeFetch=globalThis.fetch;
globalThis.fetch=async(input,init)=>{
  const url=new URL(typeof input==="string"||input instanceof URL?input:input.url);
  if(!["127.0.0.1","localhost"].includes(url.hostname))return new Response("",{status:503});
  return nativeFetch(input,init);
};
const spawn = cp.spawn;
const children = new Set();
const busyServers = new Set();
const observers = new Set();
const MAX_TURN_OBSERVERS = 32;
// Android owns this process's stdin. This is not an RPC passthrough: only two
// opaque identifiers can cross the pipe. The model proxy checks the current
// display grant again before attaching any screen content.
const uuid=/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/;
const isUUID=value=>typeof value==="string" && value.length===36 && uuid.test(value);
const screenServers=new Set(), seenSignals=new Set();
const abortSignal=signal=>originalLog("SOL_SCREEN_ABORT "+signal);
function screenCommand(line){
  let msg;
  try{msg=JSON.parse(line)}catch{return}
  if(!msg || typeof msg!=="object" || Array.isArray(msg))return;
  const keys=Object.keys(msg).length;
  // Disallow duplicate keys, escapes, nested objects and extra properties.
  if(line.includes("\\") || line.split(":").length!==keys+1)return;
  if(keys===1 && isUUID(msg.cancel)){
    for(const server of screenServers)server.cancel(msg.cancel);
    return;
  }
  const {threadId,signal}=msg;
  if(keys!==2 || !isUUID(threadId) || !isUUID(signal) || seenSignals.has(signal))return;
  seenSignals.add(signal);
  if(seenSignals.size>1024)seenSignals.delete(seenSignals.values().next().value);
  const targets=[...screenServers].filter(server=>server.has(threadId));
  if(targets.length!==1)return abortSignal(signal);
  targets[0].offer(threadId,signal);
}

// Retain only a bounded prefix of fragmented records. Discard an oversized
// command to the next LF, never treating its suffix as a fresh command.
function lines(limit,consume){
  // Decode after reassembly so a UTF-8 split inside a spoken correction
  // cannot strand a task on the wrong user-message digest.
  let pending=null,used=0,overflow=false;
  return chunk=>{
    const bytes=Buffer.isBuffer(chunk)?chunk:Buffer.from(chunk);
    for(let i=0;i<bytes.length;){
      const lf=bytes.indexOf(10,i),end=lf===-1?bytes.length:lf;
      if(used+end-i>limit)overflow=true;
      if(!overflow){
        if(!used && lf!==-1){
          consume(bytes.toString("utf8",i,end));
          i=lf+1;
          continue;
        }
        pending??=Buffer.allocUnsafe(limit);
        bytes.copy(pending,used,i,end);
        used+=end-i;
      }
      if(lf<0)break;
      consume(overflow?null:pending.toString("utf8",0,used));
      pending?.fill(0,0,used);
      used=0;overflow=false;i=end+1;
    }
    return overflow || used>0;
  };
}

// Swallow our own JSON-RPC replies only. Preserve all ordinary app-server
// bytes and streaming backpressure, including partial and large data lines.
function filterScreenReplies(child,waiting,receive){
  const {Transform}=require("node:stream");
  const source=child.stdout;
  let held=[],size=0,streaming=false,connected=false;
  const output=new Transform({
    read(size){
      // Attach to the child pipe only when the desktop starts reading it.
      if(!connected){connected=true;source.pipe(this)}
      Transform.prototype._read.call(this,size);
    },
    transform(chunk,_,done){
      // No interception cost for the common case (no outstanding RPC).
      if(!held.length && !streaming && !waiting()){
        streaming=chunk.length>0 && chunk[chunk.length-1]!==10;
        return done(null,chunk);
      }
      for(let i=0;i<chunk.length;){
        const lf=chunk.indexOf(10,i);
        const piece=chunk.subarray(i,lf===-1?chunk.length:lf+1);
        if(streaming || size+piece.length>65536){
          for(const part of held)this.push(part);
          this.push(piece);
          streaming=lf===-1;
        }else if(lf<0){
          held.push(piece);size+=piece.length;break;
        }else{
          const line=size?Buffer.concat([...held,piece]):piece;
          if(!line.includes("sol-screen-") || !receive(line))this.push(line);
        }
        held=[];size=0;i+=piece.length;
      }
      done();
    },
    flush(done){for(const part of held)this.push(part);done()}
  });
  Object.defineProperty(child,"stdout",{value:output,configurable:true});
  source.on("error",error=>output.destroy(error));
  source.once("close",()=>{if(!source.readableEnded)output.destroy()});
}

function screenServer(child){
  const input=child.stdin, write=input.write;
  const routes=new Map(), requests=new Map(), expired=new Set();
  // Per-host opaque identifiers. Never log messages or expose this key to the CLI.
  const pendingSteers=new Map();
  const digest=s=>require("node:crypto").createHash("sha256").update(s).digest("hex");
  function actionKey(thread,turn){
    if(!isUUID(actionGuard) || !isUUID(thread) || typeof turn!=="string" ||
       !/^[a-zA-Z0-9_-]{1,128}$/.test(turn))return;
    return digest(actionGuard+":"+thread+":"+turn);
  }
  function userText(items){
    if(!Array.isArray(items))return "";
    const text=items.filter(i=>i?.type==="text" && typeof i.text==="string").map(i=>i.text.trim()).join("\n").trim();
    return text?digest(text):"";
  }
  function revoke(route,rpc){
    if(!Object.hasOwn(rpc,"id") || rpc.id==null)return;
    const steer=rpc.method==="turn/steer";
    const turn=steer?rpc.params.expectedTurnId:rpc.params.turnId;
    if(!route.busy.has(turn))return;
    const key=actionKey(route.threadId,turn);
    if(!key)return;
    if(steer){
      const mark=userText(rpc.params.input);
      if(!mark)return;
      pendingSteers.set(key,mark);
    }else pendingSteers.delete(key);
    originalLog("SOL_ACTION "+(steer?"steer ":"interrupt ")+key);
  }
  let partial=false,closed=false;
  function cancelPending(route){
    if(route.pending)abortSignal(route.pending);
    route.pending=null;
  }
  function finish(route,success){
    const job=route.job;
    if(!job)return;
    clearTimeout(job.timer);
    if(requests.delete(job.id)){
      expired.add(job.id);
      if(expired.size>64)expired.delete(expired.values().next().value);
    }
    route.job=null;
    if(!success){
      route.blocked=true;
      cancelPending(route);
      abortSignal(job.signal);
    }else originalLog("SOL_SCREEN_DONE "+job.signal);
  }
  function dispatch(threadId,route){
    if(!route.pending || route.busy.size || route.job || partial)return;
    if(closed || route.blocked || input.destroyed || input.writableEnded)return cancelPending(route);
    const signal=route.pending;
    route.pending=null;
    const id="sol-screen-"+require("node:crypto").randomUUID();
    const job=route.job={id,signal};
    requests.set(id,route);
    job.timer=setTimeout(()=>finish(route,false),10000);
    job.timer.unref?.();
    try{
      write.call(input,JSON.stringify({id,method:"turn/start",params:{
        threadId,input:[],turnTrigger:"virtual_screen",
        toolOutput:{name:"live_virtual_screen",output:signal}
      }})+"\n");
    }catch{finish(route,false)}
  }
  filterScreenReplies(child,()=>requests.size || expired.size,line=>{
    let rpc;
    try{rpc=JSON.parse(line.toString("utf8"))}catch{return false}
    if(typeof rpc?.id!=="string" || !rpc.id.startsWith("sol-screen-") || rpc.method)return false;
    const route=requests.get(rpc.id);
    if(!route)return expired.delete(rpc.id);
    const job=route.job,turn=rpc.result?.turn?.id;
    requests.delete(rpc.id);
    clearTimeout(job.timer);
    if(rpc.error || typeof turn!=="string" || !turn || turn.length>256 ||
       (job.early && job.early.turn!==turn)){
      finish(route,false);
    }else{
      job.turn=turn;
      originalLog("SOL_SCREEN_ACK "+job.signal);
      if(job.early){
        finish(route,job.early.success);
        dispatch(route.threadId,route);
      }
    }
    return true;
  });
  function block(route){
    route.blocked=true;
    cancelPending(route);
  }
  // User commands always win. Never send in the middle of a fragmented
  // desktop write, and never interrupt a live user turn to cancel a signal.
  const inspectInput=lines(65536,line=>{
    let rpc;
    if(line===null){for(const route of routes.values())block(route);return}
    if(!line.includes('"turn/'))return;
    try{rpc=JSON.parse(line)}catch{return}
    const route=routes.get(rpc?.params?.threadId);
    if(route && ["turn/start","turn/steer","turn/interrupt"].includes(rpc.method)){
      block(route);
      if(rpc.method!=="turn/start")revoke(route,rpc);
    }
  });
  input.write=function(chunk,...rest){
    const previous=partial;
    partial=inspectInput(chunk);
    const result=write.call(this,chunk,...rest);
    if(previous && !partial)for(const [thread,route] of routes)dispatch(thread,route);
    return result;
  };
  const server={
    has:thread=>routes.has(thread),
    waiting:()=>pendingSteers.size>0,
    delivered(msg){
      if(closed || !msg || Object.hasOwn(msg,"id") ||
         (msg.method!=="item/started" && msg.method!=="item/completed"))return;
      const {threadId,turnId,item}=msg.params||{};
      if(item?.type!=="userMessage" || typeof item.id!=="string" || !item.id ||
         !routes.get(threadId)?.busy.has(turnId))return;
      const key=actionKey(threadId,turnId);
      if(!key || !pendingSteers.has(key) || pendingSteers.get(key)!==userText(item.content))return;
      pendingSteers.delete(key);
      originalLog("SOL_ACTION resume "+key);
    },
    offer(thread,signal){
      const route=routes.get(thread);
      if(route.blocked)return abortSignal(signal);
      cancelPending(route);
      route.pending=signal;
      dispatch(thread,route);
    },
    cancel(signal){
      for(const route of routes.values())if(route.pending===signal)cancelPending(route);
    },
    observe(thread,turn,started,success){
      if(closed || !isUUID(thread))return;
      let route=routes.get(thread);
      if(started){
        if(!route){
          if(routes.size>=128){
            const idle=[...routes.values()].find(r=>!r.busy.size && !r.job && !r.pending);
            if(!idle)return;
            routes.delete(idle.threadId);
          }
          route={threadId:thread,busy:new Set()};
          routes.set(thread,route);
        }
        if(!route.job)route.blocked=false;
        route.busy.add(turn);
      }else if(route && route.busy.delete(turn)){
        if(pendingSteers.size)pendingSteers.delete(actionKey(thread,turn));
        if(!success)block(route);
        if(route.job?.turn===turn)finish(route,success);
        else if(route.job && !route.job.turn)route.job.early={turn,success};
        dispatch(thread,route);
      }
    },
    close(){
      if(closed)return;
      closed=true;
      screenServers.delete(server);
      input.write=write;
      for(const route of routes.values()){cancelPending(route);finish(route,false)}
      pendingSteers.clear();
      routes.clear();
    }
  };
  screenServers.add(server);
  input.once("error",server.close);
  return server;
}
function isStdioServer(argv,stdio) {
  // The mobile desktop uses "app-server --analytics-default-enabled" with
  // stdin/stdout pipes. Never interpret daemon, proxy or socket logs as RPC.
  // Node defaults the first two descriptors to pipes when omitted.
  const pipes=Array.isArray(stdio)?stdio.slice(0,2):[stdio];
  if(pipes.some(mode=>mode!=null && mode!=="pipe"))return false;
  for(let i=argv.indexOf("app-server")+1;i<argv.length;i++){
    const arg=argv[i];
    if(["-c","--config","--enable","--disable"].includes(arg)){i++;continue}
    if(arg==="--listen"){
      if(argv[++i]!=="stdio://")return false;
    }else if(arg.startsWith("--listen=")){
      if(arg!=="--listen=stdio://")return false;
    }else if(!arg.startsWith("-"))return false;
  }
  return true;
}
function observeTurns(child) {
  observers.add(child);
  const screen=process.stdin?.on && child.stdin?.write ? screenServer(child) : null;
  const out=child.stdout;
  const active=new Set(), finished=new Set();
  function publish(){
    const before=busyServers.size;
    if(active.size)busyServers.add(child);else busyServers.delete(child);
    // Bypass the log filter only for these constants. No IDs, RPC text or
    // exception details can enter the Android process log.
    if(!before && busyServers.size)originalLog("SOL_TURN_ACTIVE");
    if(before && !busyServers.size)originalLog("SOL_TURN_IDLE");
  }
  function inspect(bytes,oversize,tail) {
    // A steer is applied within its existing turn, not a second turn/started.
    if(!oversize && screen?.waiting() && (bytes.includes('"item/started"') || bytes.includes('"item/completed"'))){
      try{screen.delivered(JSON.parse(bytes.toString("utf8")))}catch{}
    }
    // Most lines are item deltas. Avoid decoding or parsing those.
    if(!bytes.includes('"turn/started"') && !bytes.includes('"turn/completed"'))return;
    let msg;
    try {
      let text=bytes.toString("utf8");
      if(oversize){
        // In the stdio wire format threadId and turn.id precede items.
        // A long final answer can exceed the buffer. Read only its envelope.
        const items=/"items"\s*:\s*\[/.exec(text);
        if(!items)return;
        // Turn.status follows items on the wire. Accept only an intact final
        // envelope, never a status string from an item or a truncated error.
        const suffix=tail?.toString("utf8").match(/\],"itemsView":"[a-zA-Z]+","status":"completed","error":null,"startedAt":(?:null|\d+),"completedAt":(?:null|\d+),"durationMs":(?:null|\d+)\}\}\}\r?$/);
        text=text.slice(0,items.index)+'"items":['+(suffix?suffix[0]:']}}}');
      }
      msg=JSON.parse(text);
    }catch{return}
    if(!msg || Object.hasOwn(msg,"id") || (msg.method!=="turn/started" && msg.method!=="turn/completed"))return;
    const thread=msg.params?.threadId, turn=msg.params?.turn?.id;
    if(typeof thread!=="string" || !thread || thread.length>256 ||
       typeof turn!=="string" || !turn || turn.length>256)return;
    const key=JSON.stringify([thread,turn]);
    if(msg.method==="turn/started"){
      if(oversize || active.size>=1024 || active.has(key) || finished.has(key))return;
      active.add(key);
    }else{
      if(!active.delete(key))return;
      finished.add(key);
      if(finished.size>256)finished.delete(finished.values().next().value);
    }
    screen?.observe(thread,turn,msg.method==="turn/started",
      msg.params.turn.status==="completed" && !msg.params.turn.error);
    publish();
  }
  // Split on LF at byte boundaries. Keep a bounded prefix and status tail per
  // child, even when an image or tool result spans thousands of chunks.
  const limit=64*1024;
  const turnMarker=Buffer.from('"turn/');
  let prefix=null, used=0, oversize=false, keepTail=false, tail=null;
  function onData(chunk){
    const bytes=Buffer.isBuffer(chunk)?chunk:Buffer.from(chunk);
    // A complete packet of item deltas needs no per-line slices or JSON work.
    // Never skip a fragmented RPC, even if its method was in the last read.
    if(!used && bytes.length<=limit && bytes[bytes.length-1]===10 && !bytes.includes(turnMarker) && !screen?.waiting())return;
    for(let pos=0;pos<bytes.length;){
      const lf=bytes.indexOf(10,pos);
      const end=lf===-1?bytes.length:lf;
      if(!used && lf!==-1){
        inspect(bytes.subarray(pos,Math.min(end,pos+limit)),end-pos>limit,
          end-pos>limit?bytes.subarray(end-1024,end):null);
      }else{
        prefix??=Buffer.allocUnsafe(limit);
        const count=Math.min(end-pos,limit-used);
        if(count)bytes.copy(prefix,used,pos,pos+count);
        used+=count;
        if(count<end-pos){
          // Once full the prefix cannot change until the next line.
          if(!oversize)keepTail=!!screen && prefix.includes('"turn/completed"');
          oversize=true;
          if(keepTail){
            const piece=bytes.subarray(Math.max(pos,end-1024),end);
            const before=tail??prefix.subarray(limit-1024);
            tail=Buffer.concat([before.subarray(piece.length),piece]);
          }
        }
        if(lf!==-1){
          inspect(prefix.subarray(0,used),oversize,tail);
          tail?.fill(0);tail=null;
          prefix.fill(0,0,used);
          used=0;oversize=false;keepTail=false;
        }
      }
      pos=end+1;
    }
  }
  // prependListener does not put a Readable into flowing mode. The existing
  // desktop transport owns reads, decoding, backpressure and all RPC handling.
  out.prependListener("data",onData);
  let attached=true;
  function detach(){
    if(!attached)return;
    attached=false;
    screen?.close();
    out.off("data",onData);
    out.off("end",detach);
    out.off("close",detach);
    prefix?.fill(0);
    tail?.fill(0);tail=null;
    prefix=null;
    finished.clear();
    active.clear();
    observers.delete(child);
    publish();
  }
  out.once("end",detach);
  out.once("close",detach);
  return detach;
}
function appServerWorkers() {
  // Leave CPU capacity for the WebView, UI and virtual screens.
  const cpus = os.availableParallelism?.() || os.cpus()?.length || 1;
  return String(Math.min(4, Math.max(1, Math.ceil(cpus / 2))));
}
// Wait for the native initialize response, then complete account/login/start
// before exposing readiness to the desktop. Do not cache a key in auth.json.
function signInApiServer(child) {
  const { Transform } = require("node:stream");
  const id = require("node:crypto").randomUUID();
  const source = child.stdout;
  let pending = Buffer.alloc(0), held = [], size = 0, ready = false;
  let failed = false;
  const timeout = setTimeout(fail, 25_000);
  function fail() {
    if (ready || failed) return;
    failed = true;
    clearTimeout(timeout);
    console.log("SOL_API_LOGIN_ERROR");
    child.kill();
  }
  const output = new Transform({
    transform(chunk, _, done) {
      if (failed) return done();
      if (ready) return done(null, chunk);
      size += chunk.length;
      if (size > 2_097_152) { fail(); return done(); }
      pending = Buffer.concat([pending, chunk]);
      for (;;) {
        const end = pending.indexOf(10);
        if (end < 0) return done();
        const line = pending.subarray(0, end + 1);
        pending = pending.subarray(end + 1);
        let rpc;
        try { rpc = JSON.parse(line.toString("utf8")); }
        catch { fail(); return done(); }
        if (!rpc || typeof rpc !== "object" || Array.isArray(rpc)) { fail(); return done(); }
        if (rpc.id === id) {
          if (rpc.result?.type !== "apiKey" || rpc.error) { fail(); return done(); }
          clearTimeout(timeout);
          ready = true;
          for (const part of held) this.push(part);
          held = [];
          this.push(pending);
          pending = Buffer.alloc(0);
          return done();
        }
        if (held.length) held.push(line);
        else if (rpc.id != null && typeof rpc.result?.userAgent === "string") {
          held.push(line);
          try {
            child.stdin.write(JSON.stringify({id,method:"account/login/start",
              params:{type:"apiKey",apiKey:openaiKey}})+"\n");
          } catch { fail(); return done(); }
        } else this.push(line);
      }
    },
  });
  child.once("close", fail);
  child.stdin.once("error", fail);
  source.on("error", fail);
  Object.defineProperty(child, "stdout", {value:output,configurable:true});
  source.pipe(output);
}
// The static Linux CLI uses passwd + which("bash"), ignoring SHELL when
// Android has no passwd entry. Honour the host's failed Bash probe before
// the first command. Never retry a command or change the installed binaries.
let shellDir;
function useAndroidShell(childEnv) {
  if (env.SHELL !== "/system/bin/sh" || !env.SOL_WEB_PARENT || !childEnv.PATH) return;
  if (!shellDir) {
    let dir;
    try {
      dir = fs.mkdtempSync(path.join(env.CODEX_WEB_USER_DATA, ".android-shell-"));
      fs.symlinkSync(env.SHELL, path.join(dir, "bash"));
      shellDir = dir;
      process.once("exit", () => {
        try { fs.unlinkSync(path.join(dir, "bash")); } catch {}
        try { fs.rmdirSync(dir); } catch {}
      });
    } catch {
      if (dir) { try { fs.rmdirSync(dir); } catch {} }
      return;
    }
  }
  childEnv.PATH = shellDir + path.delimiter + childEnv.PATH;
}
cp.spawn = function(file,argv,opts) {
  let observe=false, apiLogin=false;
  if(Array.isArray(argv) && argv.includes("app-server") && (file===cli || path.basename(file)==="codex")){
    observe=!!env.SOL_WEB_PARENT && observers.size<MAX_TURN_OBSERVERS &&
      isStdioServer(argv,opts?.stdio);
    argv = [...mobileAppServerArgs(args),...argv];
    file = cli;
    apiLogin = !!openaiKey && isStdioServer(argv, opts?.stdio);
    if (openaiKey && (!apiLogin || !argv.includes('cli_auth_credentials_store="ephemeral"') ||
        !argv.includes('forced_login_method="api"') || !argv.includes('model_provider="openai"'))) {
      throw Error("Official API sign-in requires an ephemeral stdio server");
    }
    const childEnv={...opts?.env,...process.env,SOL_RT_PROXY_TOKEN:bearer};
    delete childEnv.SOL_WEB_OPENAI_KEY;
    useAndroidShell(childEnv);
    const workers=[opts?.env?.TOKIO_WORKER_THREADS,env.TOKIO_WORKER_THREADS]
      .find(value=>/^\d+$/.test(value) && Number.isSafeInteger(+value) && +value>0);
    childEnv.TOKIO_WORKER_THREADS=workers ?? appServerWorkers();
    if(workers==null) {
      // Keep this default out of tools spawned by the CLI. Extend Android's
      // existing exclusion list without replacing its credentials filter.
      const i=argv.findIndex(arg=>arg.startsWith("shell_environment_policy.exclude=["));
      if(i>=0) argv[i]=argv[i].replace("[", '["TOKIO_WORKER_THREADS",');
    }
    opts={...opts,cwd,env:childEnv};
    console.log("SOL_APP_SERVER");
  }
  const sub=spawn.call(cp,file,argv,opts);
  children.add(sub);
  if (apiLogin) signInApiServer(sub);
  const detach=observe && sub.stdout ? observeTurns(sub) : null;
  const forget=()=>{if(children.delete(sub))detach?.()};
  sub.once("exit",forget);
  sub.once("close",forget); // A failed spawn can close without emitting exit.
  return sub;
};
function stop() {
  for(const c of children)try{c.kill("SIGTERM")}catch{}
  process.exit(0);
}
process.on("SIGTERM",stop);
process.on("SIGINT",stop);
if(env.SOL_WEB_PARENT) setInterval(()=>{if(String(process.ppid)!==env.SOL_WEB_PARENT)stop()},3000).unref();
// Use stable protocol markers for the Android host. Never echo RPC data.
const originalLog = console.log;
if (env.SOL_WEB_PARENT) {
  process.stdin?.on("data",lines(256,line=>{if(line!==null)screenCommand(line)}));
  for(const level of ["log","info","warn","error","debug"])console[level]=(...entry)=>{
    const line=String(entry[0]??"");
    if (/^SOL_(?:LISTEN [0-9]+|APP_SERVER|WINDOW_READY|API_LOGIN_ERROR)$/.test(line)) originalLog(line);
    else if(line.includes("Codex CLI initialized")) originalLog("SOL_CLI_READY");
    else if(line.includes("Desktop bootstrap failed")) originalLog("SOL_BOOT_ERROR");
  };
}
require("./src/server/main.ts");
