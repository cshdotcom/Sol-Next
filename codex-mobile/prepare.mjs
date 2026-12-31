/** Build from the original private desktop archive or the verified APK's desktop inputs. */
import { createHash } from "node:crypto";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import {stageMarketplace} from "./marketplace.mjs";
import {stageSkills} from "./skills.mjs";
import {desktopForArchives, desktopForPackage} from "./desktop-builds.mjs";
import {patchMobileSchedule} from "./schedule-patches.mjs";
import {patchGitWatch} from "./git-watch-patches.mjs";
import {patchRenderer} from "./renderer-patches.mjs";
import {mobileBootstraps, patchMobileBootstrap} from "./startup-patches.mjs";
import {upgradeWebPack,writeWebPack} from "./web-pack.mjs";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
const dir = path.dirname(fileURLToPath(import.meta.url));
const repo = path.join(dir,"codex-web");
const SESSION_SCRIPT_RE = /<script\b[^>]*\bsrc=["']\/session\.js(?:\?[^"']*)?["'][^>]*>\s*<\/script>/i;
const I18N_SCRIPT_RE = /<script\b[^>]*\bsrc=["']\/i18n\.js(?:\?[^"']*)?["'][^>]*>\s*<\/script>/gi;
const DEPENDENT_I18N_SCRIPTS = [
  "/boot-connection.js",
  "/native-browser.js",
  "/mobile.js",
  "/identity.js",
  "/phone.js",
];

function findScriptIndex(html, scriptPath) {
  const escaped = scriptPath.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const match = new RegExp(`<script\\b[^>]*\\bsrc=["']${escaped}(?:\\?[^"']*)?["'][^>]*>\\s*<\\/script>`, "i").exec(html);
  return match ? match.index : -1;
}

export function verifyWebviewI18nHtml(html) {
  const i18nMatches = [...html.matchAll(I18N_SCRIPT_RE)];
  if (i18nMatches.length !== 1) {
    throw new Error(`Expected /i18n.js script tag exactly once, found ${i18nMatches.length}`);
  }
  const i18nPos = i18nMatches[0].index;
  for (const dep of DEPENDENT_I18N_SCRIPTS) {
    const depPos = findScriptIndex(html, dep);
    if (depPos < 0) {
      throw new Error(`Unexpected startup document: missing ${dep}`);
    }
    if (i18nPos >= depPos) {
      throw new Error(`Invalid script order: /i18n.js must load before ${dep}`);
    }
  }
}

export function verifyWebviewI18nAsset(viewDir) {
  const target = path.join(viewDir, "i18n.js");
  if (!fs.existsSync(target)) throw new Error("Missing webview/i18n.js asset");
  const stat = fs.statSync(target);
  if (!stat.isFile() || stat.size <= 0) throw new Error("Empty webview/i18n.js asset");
}

export function patchWebviewHtml(rawHtml, { fromApk = false, detached = false } = {}) {
  let html = String(rawHtml);
  if (!fromApk) {
    html = html.replace(/<meta\s+http-equiv="Content-Security-Policy"[^>]*>/, '')
      .replace('<!-- PROD_BASE_TAG_HERE -->', '<base href="/" /><script src="/session.js"></script><script src="/i18n.js"></script><script src="/boot-connection.js"></script><script defer src="/personal.js"></script><script defer src="/native-browser.js"></script><script type="module" src="/assets/preload.js"></script>')
      .replace('</head>', '<link rel="stylesheet" href="/mobile.css"><script defer src="/mobile.js"></script><link rel="stylesheet" href="/identity.css"><script defer src="/identity.js"></script><link rel="stylesheet" href="/phone.css"><script defer src="/phone.js"></script></head>')
      .replace('<title>ChatGPT</title>', '<title>codex go</title><link rel="icon" href="/codex-go.png">');
  }
  const existingI18n = [...html.matchAll(I18N_SCRIPT_RE)];
  if (existingI18n.length === 0) {
    if (!SESSION_SCRIPT_RE.test(html)) {
      throw new Error("Unexpected startup document: missing /session.js for /i18n.js injection");
    }
    html = html.replace(SESSION_SCRIPT_RE, (match) => match + '<script src="/i18n.js"></script>');
  }
  // Let WebView fetch and compile the desktop's main module while it loads the
  // bridge. The original bootstrap still decides when to import and run it.
  const runtime = html.match(/<meta\s+name=["']codex-primary-runtime-preload["']\s+content=["'](\/assets\/async\/[\w-]+\.[\da-f]+\.js)["']/i)?.[1];
  if (runtime) {
    const preload = `<link rel="modulepreload" href="${runtime}">`;
    // APK imports already contain the main window's preload. Normalize it
    // before deriving both windows so the detached overlay never preloads it.
    html = html.replaceAll(preload, "");
    if (!detached) html = html.replace(SESSION_SCRIPT_RE, (session) => preload + session);
  }
  // Keep the original renderer root and the CSS layer order. Drop the bundled
  // duplicate blossom loader. CodexLaunchMark renders the native motion once,
  // from cold start through the first interactive frame.
  html = html.replace(/--startup-logo-shimmer-base:[\s\S]*?(?=\n\s*html,\s*\n\s*body \{)/, "}\n")
    .replace(/\.startup-loader \{[\s\S]*?(?=<\/style>)/, "")
    .replace(/<div id="root">\s*<div class="startup-loader"[\s\S]*?<\/span>\s*<\/div>\s*<\/div>/, '<div id="root"></div>');
  if (html.includes("startup-loader") || html.includes("openai-blossom") ||
      !html.includes('<div id="root"></div>') || !html.includes('src="/assets/preload.js"') ||
      !html.includes('src="/native-browser.js"')) {
    throw new Error("Unexpected startup document");
  }
  verifyWebviewI18nHtml(html);
  return html;
}

// Package only runtime assets. Never touch the input tree or follow a link to
// the build's installed node_modules while normalizing archive metadata.
export function writeDesktopZip(runtime, out) {
  const roots = ["web.pack", "web.index.json", "skills", "skills.sha256", "marketplace",
    "boot.cjs", "access.cjs", "sqlite.cjs", "pty.cjs", "scratch", "src", "node_modules"];
  const staging = fs.mkdtempSync(path.join(path.dirname(out), ".desktop-"));
  const archive = path.join(staging, "desktop.zip");
  const names = [];
  const stamp = Date.UTC(2000, 0, 1) / 1000;
  function stage(name) {
    if (/[\r\n\\]/.test(name)) throw Error("Invalid desktop archive path");
    if (name.endsWith("/.DS_Store") || /^src\/server\/.*\.(?:map|d\.ts)$/.test(name)) return;
    const src = path.join(runtime, name);
    const target = path.join(staging, name);
    const stat = fs.lstatSync(src);
    if (stat.isDirectory()) {
      fs.mkdirSync(target, {mode: 0o700});
      names.push(name + "/");
      for (const child of fs.readdirSync(src).sort()) stage(name + "/" + child);
    } else if (stat.isFile()) {
      fs.copyFileSync(src, target, fs.constants.COPYFILE_FICLONE);
      // Ignore host umask differences without granting access to other users.
      fs.chmodSync(target, stat.mode & 0o700);
      names.push(name);
    } else {
      throw Error("Unexpected desktop archive entry: " + name);
    }
    // Creating children changes the parent directory's modification time.
    fs.utimesSync(target, stamp, stamp);
  }
  try {
    for (const root of roots) stage(root);
    // -X omits Unix timestamps and uid/gid. DOS timestamps use local time.
    // Info-ZIP prepends ZIP and ZIPOPT to argv, even ahead of the destination.
    const env = {...process.env, TZ: "UTC0"};
    delete env.ZIP;
    delete env.ZIPOPT;
    execFileSync("zip", ["-9qX", "-MM", "-nw", "desktop.zip", "-@"], {
      cwd: staging, env, input: names.join("\n") + "\n",
    });
    fs.renameSync(archive, out);
  } finally {
    fs.rmSync(staging, {recursive: true, force: true});
  }
}

async function main() {
const require = createRequire(path.resolve(process.env.CODEX_WEB_MODULES || path.join(repo,"node_modules"),"../package.json"));
const fromApk = process.argv.includes("--from-apk");
const asar = fromApk ? null : require("@electron/asar");
const input = path.resolve(process.env.CODEX_DESKTOP_ASAR || "");
const webviewInput = path.resolve(
  process.env.CODEX_DESKTOP_WEBVIEW_ASAR || (input ? path.join(path.dirname(input), "webview.asar") : ""),
);
const dest = path.resolve(process.argv[2] || path.join(dir,"../build/mobile"));
const stage = path.join(dest,"stage");
const runtime = path.join(dest,"runtime");
const app = path.join(runtime,"scratch/asar");
const assets = path.join(dest,"assets/codex-mobile");
const mkdir = p => fs.mkdirSync(p,{recursive:true});
const save = (name, value) => { mkdir(path.dirname(name)); fs.writeFileSync(name,value) };
const copy = (from,to) => fs.cpSync(from,to,{recursive:true,force:true});
const digest = b => createHash("sha256").update(b).digest("hex");
const archives = fromApk ? null : desktopForArchives(
  digest(fs.readFileSync(input)), digest(fs.readFileSync(webviewInput)),
);
const read = key => fromApk ? fs.readFileSync(path.join(app,key)) : asar.extractFile(input,key);
const readWeb = key => fromApk ? fs.readFileSync(path.join(app,key)) : asar.extractFile(webviewInput,key);
const meta = JSON.parse(read("package.json"));
const desktop = desktopForPackage(meta);
if (archives && archives !== desktop) throw Error("Desktop package does not match archives");
console.log("Preparing Codex desktop", desktop.version, desktop.build);
function patch(key, content) {
  let s = content.toString("utf8").replaceAll('encodingLevel="structuredClonable"','encodingLevel="jsonCompatible"');
  function swap(a,b) {
    if(s.split(a).length !== 2) throw Error("Unexpected desktop build: "+key+" "+a.slice(0,30));
    s=s.replace(a,()=>b);
  }
  if(key === ".vite/build/" + desktop.bootstrap) {
    swap(
      'setWindowContext:e=>{for(let t of(I=e,tA.BrowserWindow.getAllWindows()))',
      'setWindowContext:e=>{globalThis.__codexElectronIpcBridge?.setRendererWindowFactory(()=>x.createPrimaryWindow({show:!1}));for(let t of(I=e,tA.BrowserWindow.getAllWindows()))',
    );
    swap(':"/tmp/codex-app-tools";',':process.env.TMPDIR+"/codex-app-tools";');
  }
  if(key.endsWith("app-server-host-442-d30cc5894bc70594.js") ||
     key.endsWith("app-server-host-699-32807453351f844d.js")) {
    swap(':"/tmp/codex-app-tools";',':process.env.TMPDIR+"/codex-app-tools";');
  }
  // Keep AF_UNIX names below 108 bytes. Android cannot use the desktop /tmp fallback.
  if(key.endsWith("early-bootstrap-12-7c13704caaf6358e.js"))
    swap('let e=o.join(a.D(),"ipc"),t=o.join(e,"ipc.sock")','let e=process.env.SOL_WEB_IPC_DIR||o.join(a.D(),"ipc"),t=o.join(e,"ipc.sock")');
  // sqlite-writer runs in a worker_threads Worker where main.ts's process.versions.electron is absent.
  if(key.endsWith("sqlite-writer.js") && !s.includes('Object.defineProperty(process.versions,"electron"'))
    s = 'if(!process.versions.electron)Object.defineProperty(process.versions,"electron",{value:"41.2.0",configurable:!0,enumerable:!0});' + s;
  if(key.endsWith("953835.37b8cf3858.js")) {
    // Bind the existing picker and download adapter before the renderer caches
    // the desktop services. Keep the renderer's file chips and commands intact.
    swap(
      'a.setAppServices(r.M(await t.services,"public"))',
      'a.setAppServices(window.__OPENBLUE_NATIVE_COMPAT__(r.M(await t.services,"public")))',
    );
  }
  if(key === "webview/assets/async/" + desktop.events) {
    swap(
      'urlConfig:this._initializeUrlConfig,data:d,retries:2,isStatsigEncodable:!0,priority:a',
      'urlConfig:this._initializeUrlConfig,data:d,retries:0,isStatsigEncodable:!0,priority:a',
    );
    swap(
      'enqueue(e){if(!this._shouldLogEvent(e))return;',
      'enqueue(e){if("disabled"===this._loggingEnabled||!this._shouldLogEvent(e))return;',
    );
  }
  if(key === "webview/assets/async/" + desktop.chat) {
    swap(
      'let t={...rh,enableLiveValuesAutoRefresh:!0,...!0===e&&!es.l()?{}:{disableStorage:!0,loggingEnabled:"disabled"}}',
      'let t={...rh,overrideAdapter:window.__ELECTRON_SHIM__.overrideAdapter,enableLiveValuesAutoRefresh:!0,loggingEnabled:"disabled"}',
    );
    swap(
      'return e=new m(S,e=>v.U(x,e)),n=(t=l.S(',
      'return e=new m(S??[window.__ELECTRON_SHIM__.initialRoute],e=>v.U(x,e)),n=(t=l.S(',
    );
    swap(
      'let[R]=(0,o.useState)(t),{router:N,history:M}=R;if(w[3]!==N',
      'let[R]=(0,o.useState)(t),{router:N,history:M}=R;(0,o.useEffect)(()=>N.subscribe(state=>window.__ELECTRON_SHIM__.onMemoryNavigationChanged({action:state.historyAction,location:state.location})),[N]);if(w[3]!==N',
    );
    swap(
      'let L=t,U=D?.get("locale_source","IDE")',
      'let L=true,U=D?.get("locale_source","IDE")',
    );
    // Settings -> Configuration calls openWorkspaceFile directly. The older
    // open-config-toml IPC is used only from the startup recovery screen.
    swap(
      'function V(e,t,i){let o=e.openedAtMs??Date.now()',
      'function V(e,t,i){if(globalThis.__mobileOpenConfig?.(e))return;let o=e.openedAtMs??Date.now()',
    );
  }
  return Buffer.from(s);
}
const files = fromApk ? [] : asar.listPackage(input).map(k=>k.slice(1)).filter(k=>!asar.statFile(input,k).files);
const webFiles = fromApk ? [] : asar.listPackage(webviewInput).map(k=>k.slice(1)).filter(k=>!asar.statFile(webviewInput,k).files);
mkdir(stage); mkdir(assets); mkdir(app);
if (fromApk && fs.existsSync(path.join(runtime,"skills.sha256"))) {
  if (!fs.existsSync(path.join(runtime,"skills")) || !fs.existsSync(path.join(runtime,"marketplace"))) {
    throw Error("Incomplete APK skill or marketplace payload");
  }
} else {
  if (fromApk) {
    process.env.CODEX_4096_SKILLS = path.join(dir,"components/skills");
    process.env.CODEX_4096_PLUGINS = path.join(dir,"components/openai-plugins");
  }
  stageSkills(runtime);
  stageMarketplace(runtime);
}
// A desktop OAuth application secret must never be redistributed inside a phone APK.
// Keep the optional MCP server and use the user's own supported authorization flow.
const githubMcp = path.join(runtime, "marketplace/plugins/github/.mcp.json");
const githubConfig = JSON.parse(fs.readFileSync(githubMcp, "utf8"));
if (githubConfig.mcpServers.github.oauth?.client_secret) {
  delete githubConfig.mcpServers.github.oauth;
  save(githubMcp, JSON.stringify(githubConfig, null, 2) + "\n");
}
for (const name of fs.readdirSync(path.join(runtime, "marketplace/plugins"))) {
  const mcp = path.join(runtime, "marketplace/plugins", name, ".mcp.json");
  if (!fs.existsSync(mcp)) continue;
  const content = JSON.parse(fs.readFileSync(mcp, "utf8"));
  for (const server of Object.values(content.mcpServers ?? {})) {
    const secret = server.oauth?.client_secret;
    if (secret && !/^(?:<[A-Z0-9_]+>|\$?\{[A-Z0-9_]+\})$/.test(secret)) {
      throw Error("Do not package OAuth secrets in " + name);
    }
  }
}
// A reused staging directory must not include the previous release's chunks.
if (!fromApk) fs.rmSync(path.join(app, ".vite/build"), {recursive:true, force:true});
for(const key of files) {
  if(!/^(?:package\.json$|\.vite\/build\/|node_modules\/tslib\/|native-menu-locales\/)/.test(key)) continue;
  const data=read(key);
  save(path.join(app,key),key.endsWith(".js")?patch(key,data):data);
}
// Both freshly staged ASARs and trusted APK imports use the same pinned
// source checks. Never reapply the other Electron-only compatibility edits.
for (const file of mobileBootstraps) {
  const target = path.join(app, ".vite/build", file);
  const source = fs.readFileSync(target, "utf8");
  const result = patchMobileBootstrap(file, source);
  if (result !== source) save(target, result);
}
patchMobileSchedule(runtime, desktop);
if (desktop.build === "49173") {
  const target = path.join(app, ".vite/build", "worker.js");
  const source = fs.readFileSync(target, "utf8");
  const updated = patchGitWatch("worker.js", source);
  if (updated !== source) save(target, updated);
}
// The whole webview is indexed. Only bridge files are rebuilt when iterating.
const pack = path.join(runtime,"web.pack"), index = path.join(runtime,"web.index.json");
const stamp=path.join(dest,"web-input.sha256");
const buildKey=desktop.appSha256+"-"+desktop.webSha256+"-"+digest(fs.readFileSync(fileURLToPath(import.meta.url)))+
  "-"+digest(fs.readFileSync(path.join(dir,"web-pack.mjs")));
const patchedWebAssets = new Set([
  "953835.37b8cf3858.js",
  desktop.events,
  desktop.chat,
]);
if(fromApk) {
  // The renderer in a trusted APK is already patched. Upgrade its storage
  // once, without applying the desktop code patches a second time.
  upgradeWebPack(runtime);
} else if(!fs.existsSync(pack) || !fs.existsSync(index) || !fs.existsSync(stamp) ||
  fs.readFileSync(stamp,"utf8")!==buildKey || process.argv.includes("--repack")){
  function* rendererAssets(){
    for(const key of webFiles) {
      if(!key.startsWith("webview/")||key==="webview/index.html")continue;
      let bytes=readWeb(key);
      if(key.endsWith(".js") && (patchedWebAssets.has(path.basename(key)) || bytes.includes('encodingLevel="structuredClonable"')))bytes=patch(key,bytes);
      yield [key.slice(7),bytes];
    }
  }
  writeWebPack(runtime,rendererAssets());
  save(stamp,buildKey);
}
patchRenderer(runtime);
const view=path.join(app,"webview");
fs.rmSync(path.join(view,"assets"),{recursive:true,force:true});
mkdir(path.join(view,"assets"));
const startupHtml = readWeb("webview/index.html").toString();
save(path.join(view, "index.html"), patchWebviewHtml(startupHtml, { fromApk }));
// The host checks for this file on disk when opening /avatar-overlay.
save(path.join(view, "detached-window.html"), patchWebviewHtml(startupHtml, { fromApk, detached: true }));
for(const name of ["src","vite.browser.config.ts","package.json"])copy(path.join(repo,name),path.join(stage,name));
for(const [name,target] of [["node_modules",path.resolve(process.env.CODEX_WEB_MODULES||path.join(repo,"node_modules"))],["scratch",path.join(runtime,"scratch")]]){
 const link=path.join(stage,name);
 if(!fs.existsSync(link))fs.symlinkSync(target,link,"dir");
}
execFileSync(process.execPath,[path.join(stage,"node_modules/vite/bin/vite.js"),"build","--config","vite.browser.config.ts","--sourcemap=false"],{cwd:stage,stdio:"inherit"});
copy(path.join(repo,"src/server"),path.join(runtime,"src/server"));
for(const name of ["session.js","i18n.js","boot-connection.js","mobile.css","mobile.js","personal.js","native-browser.js","identity.js","identity.css","phone.js","phone.css"]) {
 const from=path.join(dir,"android",name);
 save(path.join(view,name),fs.readFileSync(from));
}
verifyWebviewI18nAsset(view);
copy(path.join(dir,"../app/src/main/res/drawable-nodpi/codex_go.png"),path.join(view,"codex-go.png"));
const webManifest=JSON.parse(fs.readFileSync(path.join(repo,"assets/manifest.json"),"utf8"));
save(path.join(view,"manifest.json"),JSON.stringify({...webManifest, name:"codex go", short_name:"codex go",
  icons:[{src:"/codex-go.png",sizes:"1024x1024",type:"image/png"}]}));
for(const name of ["boot.cjs","access.cjs","sqlite.cjs","pty.cjs"])copy(path.join(dir,"android",name),path.join(runtime,name));
save(path.join(runtime,"node_modules/@parcel/watcher/index.js"),"module.exports = require('../../../src/server/electron/parcel-watcher.ts');");
save(path.join(runtime,"node_modules/node-pty/index.js"),"module.exports = require('../../pty.cjs');");
save(path.join(runtime,"node_modules/electron/index.js"),"module.exports = require('../../src/server/electron/index.ts');");
save(path.join(runtime,"node_modules/original-fs/index.js"),"module.exports = require('node:fs');");
save(path.join(runtime,"node_modules/better-sqlite3/index.js"),"module.exports = require('../../sqlite.cjs');");
if (!process.argv.includes("--dev")) {
  const out=path.join(assets,"desktop.zip");
  writeDesktopZip(runtime, out);
  const checksum=createHash("sha256");
  for await (const bytes of fs.createReadStream(out)) checksum.update(bytes);
  const hash=checksum.digest("hex");
  save(path.join(assets,"desktop.sha256"),hash+"\n");
  console.log("Verified mobile build payload",hash);
}
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await main();
}
