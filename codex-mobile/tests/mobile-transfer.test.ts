// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { createConnection } from "node:net";
import { join, basename } from "node:path";
import { pathToFileURL } from "node:url";
import { createHash, randomBytes, randomUUID } from "node:crypto";

// Use the exact transport from the current source or installed APK. The static
// renderer pack is not needed for these loopback requests.
async function fixture(run: (root:string, call: (path:string, init?: RequestInit)=>Promise<Response>,
  interrupt: (path:string)=>Promise<void>)=>Promise<void>) {
  const base=mkdtempSync(join(tmpdir(), "sol-transfer-"));
  const src=join(base,"src/server");
  const root=join(base,"sol_workbench");
  const original=process.env.CODEX_WEB_WORKSPACE;
  const token=process.env.SOL_WEB_SESSION;
  const session=randomBytes(32).toString("hex");
  let server:any;
  try {
    mkdirSync(src,{recursive:true});
    mkdirSync(root);
    writeFileSync(join(base,"web.index.json"),"{}");
    writeFileSync(join(base,"web.pack"),"");
    const script=join(src,"mobile-transport.ts");
    copyFileSync(join(import.meta.dir,"../codex-web/src/server/mobile-transport.ts"),script);
    const {openMobileTransport}=await import(pathToFileURL(script).href);
    process.env.CODEX_WEB_WORKSPACE=root;
    process.env.SOL_WEB_SESSION=session;
    const transport=openMobileTransport();
    server=await transport.listen();
    const request = fetch;
    const call=(path:string, init?:RequestInit) => {
      const headers = new Headers(init?.headers);
      if (!headers.has("x-sol-session")) headers.set("x-sol-session", session);
      return request("http://127.0.0.1:" + server.port + path, {...init, headers});
    };
    const interrupt = (path: string) => new Promise<void>((resolve, reject) => {
      // Close a real loopback socket after sending only half a declared PUT.
      const socket = createConnection(server.port, "127.0.0.1", () => {
        socket.write([
          "PUT " + path + " HTTP/1.1", "Host: 127.0.0.1:" + server.port,
          "X-Sol-Session: " + session, "Content-Length: 6", "", "abc",
        ].join("\r\n"), () => socket.destroy());
      });
      socket.once("error", reject);
      socket.once("close", () => resolve());
    });
    await run(root, call, interrupt);
  } finally {
    await server?.stop(true);
    if(original===undefined)delete process.env.CODEX_WEB_WORKSPACE;else process.env.CODEX_WEB_WORKSPACE=original;
    if(token===undefined)delete process.env.SOL_WEB_SESSION;else process.env.SOL_WEB_SESSION=token;
    rmSync(base,{recursive:true,force:true});
  }
}
test("long multilingual filenames fit Android and retain their labels and extensions",async()=>{
  await fixture(async(root,call)=>{
    const names=["年终汇报".repeat(20)+".PDF","实验记录".repeat(16)+"𠀀".repeat(13)+".txt","图片 🔍.PNG"];
    const body=new FormData();
    for (const label of names)body.append("files",new File([label],label));
    const res=await call("/__backend/upload",{method:"POST",body});
    expect(res.status).toBe(200);
    const {files}=await res.json() as any;
    expect(files.map((f:any)=>f.label)).toEqual(names);
    for (const [i,f] of files.entries()){
      expect(Buffer.byteLength(basename(f.path))).toBeLessThanOrEqual(255);
      expect(f.path.endsWith(names[i].slice(-4))).toBe(true);
      expect(existsSync(f.path)).toBe(true);
      const download=await call("/__backend/download?path="+encodeURIComponent(f.path));
      if(i===2) expect(download.headers.get("Content-Type")).toBe("image/png");
      expect(await download.text()).toBe(names[i]);
    }
    expect(readdirSync(join(root,".uploads")).length).toBe(names.length);
  });
});
test("rejected multi-file selections never leave a partial upload",async()=>{
  await fixture(async(root,call)=>{
    const body=new FormData();
    body.append("files",new File(["first"],"ok.txt"));
    body.append("files","invalid");
    const dest=join(root,".uploads");
    writeFileSync(join(dest,"older.txt"),"older");
    const result=await call("/__backend/upload",{method:"POST",body});
    expect(result.status).toBe(400);
    expect(readdirSync(dest)).toEqual(["older.txt"]);
  });
});
test("session guard and file names containing percent signs, plus, # and spaces",async()=>{
  await fixture(async(root,call)=>{
    const file=join(root,"测 100%+记录#%20.txt");
    writeFileSync(file,"ok");
    const url="/__backend/download?path="+encodeURIComponent(file);
    expect((await call(url,{headers:{"x-sol-session":""}})).status).toBe(403);
    expect((await call(url,{method:"HEAD"})).status).toBe(200);
    expect(await (await call(url)).text()).toBe("ok");
    const external=join(root,"../external-note.txt");
    writeFileSync(external,"device-wide");
    expect((await call("/__backend/download?path="+encodeURIComponent(external),{headers:{"x-sol-session":""}})).status).toBe(403);
    const extRes=await call("/__backend/download?path="+encodeURIComponent(external));
    expect(extRes.status).toBe(200);
    expect(await extRes.text()).toBe("device-wide");
    expect((await call("/__backend/download?path="+encodeURIComponent(join(root,"../missing-file.txt")))).status).toBe(404);
  });
});

const uploadPath = () => "/__backend/uploads/" + randomUUID();
const MiB = 1024 * 1024;

test("aborting a socket inside a chunk does not advance the cursor or keep the writer busy", async () => {
  await fixture(async (_root, call, interrupt) => {
    const url = uploadPath();
    const chunk = url + "?file=0&offset=0";
    expect((await call(url, {method:"POST", body:JSON.stringify([{label:"test.txt", size:6}])})).status).toBe(200);
    await interrupt(chunk);
    expect(await (await call(url)).json()).toEqual({offsets:[0]});
    let status = 429;
    for (let i = 0; status === 429 && i < 10; i++) {
      status = (await call(chunk, {method:"PUT", body:"123456"})).status;
      if (status === 429) await Bun.sleep(20);
    }
    expect(status).toBe(200);
    const result: any = await (await call(url + "?finish=1", {method:"POST"})).json();
    expect(await Bun.file(result.files[0].path).text()).toBe("123456");
  });
});

test("chunks check the session, exact offsets and size, and publish the batch only once", async () => {
  await fixture(async (root, call) => {
    const url = uploadPath();
    const dest = join(root, ".uploads");
    const start = {method: "POST", body: JSON.stringify([{label: "file.txt", size: 6}])};
    const put = (offset: number, body: string) => call(url + "?file=0&offset=" + offset, {method: "PUT", body});
    const finish = () => call(url + "?finish=1", {method: "POST"});
    expect((await call(url, {...start, headers: {"x-sol-session": ""}})).status).toBe(403);
    expect((await call(url, {method: "POST", body: JSON.stringify([{label: "file", size: 2048 * MiB + 1}])})).status).toBe(413);
    expect((await call(url, start)).status).toBe(200);
    expect((await put(3, "def")).status).toBe(409);
    expect((await put(0, "abc")).status).toBe(200);
    expect((await put(0, "abc")).status).toBe(409);
    expect((await put(3, "defg")).status).toBe(409);
    expect((await finish()).status).toBe(409);
    expect(readdirSync(dest).filter(name => !name.startsWith("."))).toHaveLength(0);
    expect(await (await call(url, start)).json()).toEqual({offsets:[3]});
    const race = await Promise.all([put(3, "def"), put(3, "def")]);
    expect(race.filter(res => res.status === 200)).toHaveLength(1);
    const result: any = await (await finish()).json();
    expect(result.files).toHaveLength(1);
    expect(await Bun.file(result.files[0].path).text()).toBe("abcdef");
    expect(await (await finish()).json()).toEqual(result);
    expect((await call(url, {method: "DELETE"})).status).toBe(409);
    const cancelled = uploadPath();
    await call(cancelled, start);
    await call(cancelled + "?file=0&offset=0", {method:"PUT", body:"abc"});
    expect((await call(cancelled, {method:"DELETE"})).status).toBe(204);
    expect((await call(cancelled)).status).toBe(404);
    expect(readdirSync(dest)).toHaveLength(1);
  });
});

test("downloads resume byte-exact ranges and invalidate a stale validator even for same-sized replacements", async () => {
  await fixture(async (root, call) => {
    const target = join(root, "file.bin");
    writeFileSync(target, "abcdef");
    const url = "/__backend/download?path=" + encodeURIComponent(target);
    const head = await call(url, {method:"HEAD"});
    expect(head.headers.get("accept-ranges")).toBe("bytes");
    expect(head.headers.get("content-length")).toBe("6");
    const etag = head.headers.get("etag")!;
    expect(etag).toBeTruthy();
    const get = (range: string) => call(url, {headers: {range, "If-Range":etag}});
    const response = await get("bytes=2-4");
    expect(response.status).toBe(206);
    expect(response.headers.get("content-range")).toBe("bytes 2-4/6");
    expect(response.headers.get("content-length")).toBe("3");
    expect(await response.text()).toBe("cde");
    expect(await (await get("bytes=2-")).text()).toBe("cdef");
    expect(await (await get("bytes=-2")).text()).toBe("ef");
    expect(await (await get("bytes=5-1000")).text()).toBe("f");
    for (const bad of ["bytes=6-", "bytes=4-1", "bytes=-0", "bytes=-", "bytes=0-2,4-5"]) {
      const res = await get(bad);
      expect(res.status).toBe(416);
      expect(res.headers.get("content-range")).toBe("bytes */6");
    }
    writeFileSync(join(root, "other.bin"), "654321");
    renameSync(join(root, "other.bin"), target);
    const changed = await get("bytes=1-3");
    expect(changed.status).toBe(200);
    expect(await changed.text()).toBe("654321");
  });
});

async function sha256(stream: ReadableStream<Uint8Array>) {
  const hash = createHash("sha256");
  for await (const chunk of stream) hash.update(chunk);
  return hash.digest("hex");
}

// Run the real picker upload implementation. Only the unrelated IPC shim and
// the browser environment are replaced here. All transfer requests use TCP.
// The APK component smoke fixture extracts the server only.
test.skipIf(!existsSync(join(import.meta.dir, "../codex-web/src/browser/files.ts")))(
  "picker uploads >100 MiB alongside identical names, recovers lost requests and acknowledgements, and resumes downloads", async () => {
  await fixture(async (root, call) => {
    const dir = join(root, "../src/browser");
    mkdirSync(dir, {recursive: true});
    const script = join(dir, "files.ts");
    copyFileSync(join(import.meta.dir, "../codex-web/src/browser/files.ts"), script);
    writeFileSync(join(dir, "shim.ts"), "export function emitRendererEvent(){} export function isRecord(){}");
    const {uploadFiles} = await import(pathToFileURL(script).href);
    let interrupted = false, lostAck = false, lostCommit = false, inFlight = 0, peak = 0;
    const writes: number[] = [];
    const browser = {
      window: {location: {href: "http://127.0.0.1/"}, dispatchEvent(){}},
      sessionStorage: {getItem: (key: string) => key === "codex.mobile" ? "mobile" : null},
      document: {documentElement: {lang:"en", setAttribute(){}, removeAttribute(){}}},
      requestAnimationFrame: (fn: () => void) => fn(),
      fetch: async (url: URL, options: RequestInit) => {
        inFlight++;
        peak = Math.max(peak, inFlight);
        try {
          const offset = Number(url.searchParams.get("offset"));
          const large = options.method === "PUT" && url.searchParams.get("file") === "0";
          if (large) writes.push(offset);
          if (large && !interrupted && offset === 40 * MiB) {
            interrupted = true;
            throw Error("Socket closed before upload");
          }
          const response = await call(url.pathname + url.search, options);
          if (large && !lostAck && offset === 64 * MiB) {
            lostAck = true;
            await response.text();
            throw Error("Socket closed after write");
          }
          if (!lostCommit && url.searchParams.has("finish")) {
            lostCommit = true;
            await response.text();
            throw Error("Socket closed after publication");
          }
          return response;
        } finally { inFlight--; }
      },
    };
    const original = Object.getOwnPropertyDescriptors(globalThis);
    try {
      Object.assign(globalThis, browser);
      const block = randomBytes(MiB - 1);
      const chunks = Array.from({length: 103}, (_, i) => new Blob([block, Uint8Array.of(i)]));
      const files = [new File(chunks, "同名.bin"),
        ...Array.from({length: 8}, (_, i) => new File([chunks[i], block, block, String(i)], "同名.bin")),
        new File([], "同名.bin")];
      const result = await uploadFiles(files);
      expect(interrupted && lostAck && lostCommit).toBe(true);
      expect(writes.filter(n => n === 40 * MiB)).toHaveLength(2);
      expect(writes.filter(n => n === 64 * MiB)).toHaveLength(1);
      expect(peak).toBe(3);
      expect(result.map((part: any) => part.label)).toEqual(files.map(f => f.name));
      expect(new Set(result.map((part: any) => part.path)).size).toBe(files.length);
      expect(readdirSync(join(root, ".uploads"))).toHaveLength(1);
      for (const [i, file] of files.entries()) {
        expect(await sha256(Bun.file(result[i].path).stream())).toBe(await sha256(file.stream()));
      }
      const download = "/__backend/download?path=" + encodeURIComponent(result[0].path);
      const hash = createHash("sha256");
      const originalResponse = await call(download);
      const reader = originalResponse.body!.getReader();
      let received = 0;
      while (received < 33 * MiB) {
        const {value} = await reader.read();
        if (!value) throw Error("Truncated download");
        hash.update(value);
        received += value.byteLength;
      }
      await reader.cancel();
      const resumed = await call(download, {headers: {
        Range: "bytes=" + received + "-", "If-Range": originalResponse.headers.get("etag")!,
      }});
      expect(resumed.status).toBe(206);
      for await (const chunk of resumed.body!) hash.update(chunk);
      expect(hash.digest("hex")).toBe(await sha256(files[0]!.stream()));
    } finally {
      for (const key of Object.keys(browser)) {
        if (original[key]) Object.defineProperty(globalThis, key, original[key]!);
        else Reflect.deleteProperty(globalThis, key);
      }
    }
  });
}, 30000);

test.skipIf(!existsSync(join(import.meta.dir, "../codex-web/src/browser/files.ts")))(
  "clipboard image streams and legacy arrays publish identical bytes, never empty or interrupted files", async () => {
  await fixture(async (root, call) => {
    const dir = join(root, "../src/browser");
    mkdirSync(dir, {recursive: true});
    const script = join(dir, "files.ts");
    copyFileSync(join(import.meta.dir, "../codex-web/src/browser/files.ts"), script);
    writeFileSync(join(dir, "shim.ts"), "export function emitRendererEvent(){} export function isRecord(){}");
    const {adaptNativeFileServices} = await import(pathToFileURL(script).href);
    let requests = 0;
    const browser = {
      window: {location: {href: "http://127.0.0.1/"}, dispatchEvent(){}},
      sessionStorage: {getItem: (key: string) => key === "codex.mobile" ? "mobile" : null},
      document: {documentElement: {lang:"en", setAttribute(){}, removeAttribute(){}}},
      requestAnimationFrame: (fn: () => void) => fn(),
      fetch: (url: URL, options: RequestInit) => {requests++; return call(url.pathname + url.search, options)},
    };
    const original = Object.getOwnPropertyDescriptors(globalThis);
    try {
      Object.assign(globalThis, browser);
      const {fileAttachments} = adaptNativeFileServices({fileAttachments:{}});
      const save=(bytes:unknown, mimeType="image/png")=>fileAttachments.persistImageFileToTemp({bytes,mimeType});
      const png=Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=","base64");
      const {runInNewContext}=await import("node:vm");
      const foreign=runInNewContext("new Uint8Array([0,...data,0]).subarray(1,-1)",{data:Array.from(png)});
      const stream=new ReadableStream({start(c){
        c.enqueue(png.subarray(0,8)); c.enqueue(foreign.subarray(8)); c.close();
      }});
      for(const source of [stream,new Uint8Array(png),foreign,Uint8Array.from(png).buffer]){
        const path=await save(source);
        expect(path).toEndWith(".png");
        expect(Buffer.from(await Bun.file(path).arrayBuffer()).equals(png)).toBe(true);
      }
      expect(stream.locked).toBe(false);
      const before=requests;
      const broken=new ReadableStream({
        start(c){c.enqueue(png.subarray(0,8))},
        pull(c){c.error(new Error("interrupted"))},
      });
      expect(await save(broken)).toBeNull();
      expect(broken.locked).toBe(false);
      expect(await save(new Uint8Array(0))).toBeNull();
      expect(await save(new ReadableStream({start(c){c.close()}}))).toBeNull();
      expect(await save({})).toBeNull();
      let cancelled=false;
      expect(await save(new ReadableStream({cancel(){cancelled=true}}),"image/svg+xml")).toBeNull();
      expect(cancelled).toBe(true);
      expect(requests).toBe(before);
      expect(readdirSync(join(root,".uploads"))).toHaveLength(4);
    } finally {
      for (const key of Object.keys(browser)) {
        if (original[key]) Object.defineProperty(globalThis,key,original[key]!);
        else Reflect.deleteProperty(globalThis,key);
      }
    }
  });
});
