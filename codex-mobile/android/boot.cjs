"use strict";
const cp = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const env = process.env;
const args = JSON.parse(env.SOL_WEB_ARGS);
delete env.SOL_WEB_ARGS;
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
  function inspect(bytes,oversize) {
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
        text=text.slice(0,items.index)+'"items":[]}}}';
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
    publish();
  }
  // Split on LF at byte boundaries. Keep at most one bounded prefix per
  // child, even when an image or tool result spans thousands of chunks.
  const limit=64*1024;
  let prefix=null, used=0, oversize=false;
  function onData(chunk){
    const bytes=Buffer.isBuffer(chunk)?chunk:Buffer.from(chunk);
    for(let pos=0;pos<bytes.length;){
      const lf=bytes.indexOf(10,pos);
      const end=lf===-1?bytes.length:lf;
      if(!used && lf!==-1){
        inspect(bytes.subarray(pos,Math.min(end,pos+limit)),end-pos>limit);
      }else{
        prefix??=Buffer.allocUnsafe(limit);
        const count=Math.min(end-pos,limit-used);
        if(count)bytes.copy(prefix,used,pos,pos+count);
        used+=count;
        if(count<end-pos)oversize=true;
        if(lf!==-1){
          inspect(prefix.subarray(0,used),oversize);
          prefix.fill(0,0,used);
          used=0;oversize=false;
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
    out.off("data",onData);
    out.off("end",detach);
    out.off("close",detach);
    prefix?.fill(0);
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
  for(const level of ["log","info","warn","error","debug"])console[level]=(...entry)=>{
    const line=String(entry[0]??"");
    if (/^SOL_(?:LISTEN [0-9]+|APP_SERVER|WINDOW_READY|API_LOGIN_ERROR)$/.test(line)) originalLog(line);
    else if(line.includes("Codex CLI initialized")) originalLog("SOL_CLI_READY");
    else if(line.includes("Desktop bootstrap failed")) originalLog("SOL_BOOT_ERROR");
  };
}
require("./src/server/main.ts");
