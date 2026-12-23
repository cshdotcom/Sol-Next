import fs from "node:fs";
import path from "node:path";
import { randomUUID } from "node:crypto";
import { EventEmitter } from "node:events";
import { brotliDecompress, gunzip } from "node:zlib";
import { promisify } from "node:util";
import type { WebSocketServer } from "ws";

const decompressBr = promisify(brotliDecompress);
const decompressGzip = promisify(gunzip);

export async function safeWorkspacePath(name:string) {
  const root = await fs.promises.realpath(process.env.CODEX_WEB_WORKSPACE!);
  const actual = await fs.promises.realpath(path.resolve(name));
  if (actual !== root && !actual.startsWith(root + path.sep)) throw Error("Outside workspace");
  return actual;
}

/** Resolves any readable file on the phone for authenticated local downloads / previews. */
export async function safeDeviceFilePath(name:string) {
  if (!name || name.includes("\0") || !path.isAbsolute(name)) throw Error("Invalid path");
  const actual = await fs.promises.realpath(path.resolve(name));
  const stat = await fs.promises.stat(actual);
  if (!stat.isFile()) throw Error("Not a file");
  await fs.promises.access(actual, fs.constants.R_OK);
  return actual;
}
const error = (status=404)=>new Response(null,{status});
const contentTypes: Record<string,string> = {
  js:"text/javascript",mjs:"text/javascript",wasm:"application/wasm",json:"application/json",
  svg:"image/svg+xml",css:"text/css",html:"text/html",woff2:"font/woff2",ttf:"font/ttf",
  webp:"image/webp",png:"image/png",jpg:"image/jpeg",jpeg:"image/jpeg",mp4:"video/mp4",
  webm:"video/webm",gif:"image/gif",avif:"image/avif",mp3:"audio/mpeg",wav:"audio/wav"
};
const mime = (name:string)=>contentTypes[path.extname(name).slice(1).toLowerCase()] ?? "application/octet-stream";

// Never infer Brotli support from a wildcard or a substring such as "x-br".
function accepts(header:string|null, coding:string):boolean {
  return !!header?.split(",").some(item=>{
    const [token,...parameters]=item.trim().toLowerCase().split(/\s*;\s*/);
    if(token!==coding)return false;
    return parameters.every(p=>/^q\s*=\s*(?:1(?:\.0{0,3})?|0(?:\.\d{0,3})?)$/.test(p)&&Number(p.split("=")[1])>0);
  });
}

// Android limits a path component by UTF-8 bytes, including our UUID.
// Keep the original label in the response, and the extension on disk.
function uploadName(label: string): string {
  const prefix = randomUUID() + "-";
  const chars = Array.from(label.replace(/[^\p{L}\p{N}._-]/gu,"_")).slice(-100);
  let bytes = Buffer.byteLength(prefix);
  let start = chars.length;
  while (start > 0) {
    bytes += Buffer.byteLength(chars[start-1]!);
    if (bytes > 255) break;
    start--;
  }
  return prefix + (chars.slice(start).join("") || "upload");
}

export function openMobileTransport() {
  const bun = (globalThis as any).Bun;
  const secret = process.env.SOL_WEB_SESSION;
  delete process.env.SOL_WEB_SESSION;
  if (!secret || !/^[a-f0-9]{64}$/.test(secret)) throw Error("Missing local session");
  const rawPreferredPort = process.env.SOL_WEB_PORT;
  delete process.env.SOL_WEB_PORT;
  const preferredPort =
    rawPreferredPort && /^\d{4,5}$/.test(rawPreferredPort)
      ? (() => {
          const n = Number(rawPreferredPort);
          return n >= 1024 && n <= 65535 ? n : 0;
        })()
      : 0;
  const base=path.resolve(__dirname,"../..");
  const web=path.join(base,"scratch/asar/webview");
  const index=JSON.parse(fs.readFileSync(path.join(base,"web.index.json"),"utf8"));
  const events=new EventEmitter();
  const websocketServer = events as unknown as WebSocketServer;
  const uploadDir=path.join(process.env.CODEX_WEB_WORKSPACE!,".uploads");
  fs.mkdirSync(uploadDir,{recursive:true,mode:0o700});
  // Preload small overlay documents/scripts from webview root once to avoid repeated stat/open syscalls.
  // Keep web.pack uncached in Bun RAM so JSC stays lean and GC-free while Chromium's HTTP disk cache
  // (on deterministic SOL_WEB_PORT) caches immutable compressed chunks natively.
  const localCache = new Map<string, { bytes: Buffer<ArrayBuffer>; type: string; noStore: boolean }>();
  const preloadLocal = (rel: string, noStore: boolean) => {
    const file = path.resolve(web, "." + rel);
    if (!file.startsWith(web + path.sep)) return;
    try {
      const stat = fs.statSync(file);
      if (stat.isFile() && stat.size > 0 && stat.size <= 2 * 1024 * 1024) {
        const raw = fs.readFileSync(file);
        const copy = Buffer.allocUnsafe(raw.length);
        raw.copy(copy);
        localCache.set(rel, { bytes: copy, type: mime(rel), noStore });
      }
    } catch {}
  };
  preloadLocal("/index.html", true);
  for (const rel of [
    "/session.js", "/boot-connection.js", "/mobile.css", "/mobile.js",
    "/personal.js", "/native-browser.js", "/identity.js", "/identity.css",
    "/phone.js", "/phone.css", "/assets/preload.js", "/manifest.json",
  ]) preloadLocal(rel, false);
  const shellHeaders={
    "Content-Type":"text/html; charset=utf-8",
    "Content-Security-Policy":"default-src 'self' data: blob:; script-src 'self' 'unsafe-inline' 'unsafe-eval' blob:; style-src 'self' 'unsafe-inline'; connect-src 'self' ws://127.0.0.1:* blob: data:; frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'none'",
    "Referrer-Policy":"no-referrer", "Cache-Control":"no-store",
    "X-Content-Type-Options":"nosniff"
  };
  const listen = async () => {
    const pack = await fs.promises.open(path.join(base,"web.pack"),"r");
    let server;
    try {
      const packSize = (await pack.stat()).size;
      const serveOptions = {
      hostname:"127.0.0.1",development:false,maxRequestBodySize:100*1024*1024,
      async fetch(req:Request,server:any) {
        try {
          const url=new URL(req.url);
          const hostname="127.0.0.1:"+server.port;
          if(req.headers.get("host")!==hostname) return error(403);
          const origin=req.headers.get("origin");
          if(origin && origin!=="http://"+hostname) return error(403);
          const name=decodeURIComponent(url.pathname);
          if(name==="/__backend/ipc") {
            if(!origin || req.headers.get("sec-websocket-protocol")?.replaceAll(" ","")!=="sol-ipc,"+secret) return error(403);
            if(server.upgrade(req,{headers:{"sec-websocket-protocol":"sol-ipc"}}))return;
            return error(400);
          }
          if(name.startsWith("/__backend/") || name.startsWith("/@fs/")){
            if(req.headers.get("x-sol-session")!==secret)return error(403);
            if(name==="/__backend/upload" && req.method==="POST"){
              const data=await req.formData();
              const selected=data.getAll("files");
              if(selected.length>20||selected.length<1)return error(400);
              if (selected.some(part=>typeof part==="string")) return error(400);
              const root=await safeWorkspacePath(uploadDir);
              const files=[];
              const created:string[]=[];
              try {
                for(const part of selected as File[]) {
                  const label=path.basename(part.name||"upload");
                  const dest=path.join(root,uploadName(label));
                  const output=await fs.promises.open(dest,"wx",0o600);
                  created.push(dest);
                  try { await output.writeFile(new Uint8Array(await part.arrayBuffer())); }
                  finally { await output.close(); }
                  files.push({label,path:dest,fsPath:dest});
                }
                return Response.json({files});
              } catch (e) {
                await Promise.allSettled(created.map(file=>fs.promises.unlink(file)));
                return error((e as NodeJS.ErrnoException)?.code==="ENOSPC"?507:500);
              }
            }
            if(req.method!=="GET" && req.method!=="HEAD")return error(405);
            if(name==="/__backend/download"||name.startsWith("/@fs/")){
              const requested = name.startsWith("/@fs/") ? name.slice(4) : url.searchParams.get("path") || "";
              const target = await safeDeviceFilePath(requested);
              return new Response(bun.file(target),{headers:{"Content-Type":mime(target),"Content-Disposition":"attachment","Cache-Control":"no-store","X-Content-Type-Options":"nosniff"}});
            }
            return error();
          }
          if(req.method!=="GET"&&req.method!=="HEAD") return error(405);
          if(name==="/"||name==="/index.html"||name.startsWith("/thread/")||name==="/share/receive"){
            const cachedIndex = localCache.get("/index.html");
            return new Response(cachedIndex ? cachedIndex.bytes : bun.file(path.join(web,"index.html")),{headers:shellHeaders});
          }
          if(name.includes("..")||name.includes("\\")||name.includes("\0"))return error();
          const headers:Record<string,string>={"Content-Type":mime(name),"Cache-Control":"private, max-age=31536000, immutable","X-Content-Type-Options":"nosniff"};
          if(Object.hasOwn(index,name)) {
            const [offset,size,compressed]=index[name];
            if(!Number.isSafeInteger(offset) || !Number.isSafeInteger(size) || offset<0 ||
              size<=0 || size>packSize-offset || ![0,1,2].includes(compressed))return error(500);
            // Never share an implicit file cursor across concurrent chunk requests.
            // Serve only fully read ranges; a Bun file slice can emit partial content.
            const bytes=Buffer.allocUnsafe(size);
            let cursor=0;
            while(cursor<size) {
              const {bytesRead}=await pack.read(bytes,cursor,size-cursor,offset+cursor);
              if(!bytesRead)return error(500);
              cursor+=bytesRead;
            }
            if(name.startsWith("/assets/learning-block/") && name.endsWith(".json.codex-gzip")) {
              headers["Content-Type"]="application/json";
              headers["Vary"]="Accept-Encoding";
              const gz=compressed===2?await decompressBr(bytes):bytes;
              if(accepts(req.headers.get("accept-encoding"),"gzip")){
                headers["Content-Encoding"]="gzip";
                return new Response(gz,{headers});
              }
              return new Response(await decompressGzip(gz),{headers});
            }
            if(compressed) {
              const coding=compressed===2?"br":"gzip";
              headers["Vary"]="Accept-Encoding";
              if(accepts(req.headers.get("accept-encoding"),coding))headers["Content-Encoding"]=coding;
              else return new Response(await (compressed===2?decompressBr:decompressGzip)(bytes),{headers});
            }
            return new Response(bytes,{headers});
          }
          const cachedLocal = localCache.get(name);
          if (cachedLocal) {
            return new Response(cachedLocal.bytes, {
              headers: {
                "Content-Type": cachedLocal.type,
                "Cache-Control": cachedLocal.noStore ? "no-store" : "private, max-age=300",
                "X-Content-Type-Options": "nosniff",
              },
            });
          }
          const local=path.resolve(web,"."+name);
          if(local.startsWith(web+path.sep)&&fs.existsSync(local)&&fs.statSync(local).isFile())
            return new Response(bun.file(local),{headers:{...headers,"Cache-Control":"no-store"}});
          return error();
        }catch{ return error(404); }
      },
      websocket:{
        idleTimeout:0, maxPayloadLength:100*1024*1024, backpressureLimit:32*1024*1024,
        open(ws:any) {
          const client = new EventEmitter();
          Object.defineProperty(client,"readyState",{get:()=>ws.readyState});
          Object.assign(client,{send:(s:string)=>ws.send(s),close:(code:number,message:string)=>ws.close(code,message)});
          ws.data=client;
          events.emit("connection",client);
        },
        message(ws:any, data:any){ws.data.emit("message",data)},
        close(ws:any){ws.data?.emit("close")}
      }
      };
      if (preferredPort > 0) {
        try {
          server = bun.serve({ ...serveOptions, port: preferredPort });
        } catch {
          server = bun.serve({ ...serveOptions, port: 0 });
        }
      } else {
        server = bun.serve({ ...serveOptions, port: 0 });
      }
    } catch (cause) {
      await pack.close();
      throw cause;
    }
    console.log("SOL_LISTEN "+server.port);
    return {
      port: server.port,
      async stop(force?: boolean) {
        localCache.clear();
        try { await server.stop(force); } finally { await pack.close(); }
      },
    };
  };
  return { websocketServer, listen };
}
