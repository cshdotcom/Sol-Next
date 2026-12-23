// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, basename } from "node:path";
import { pathToFileURL } from "node:url";
import { randomBytes } from "node:crypto";

// Use the exact transport from the current source or installed APK. The static
// renderer pack is not needed for these loopback requests.
async function fixture(run: (root:string, call: (path:string, init?: RequestInit)=>Promise<Response>)=>Promise<void>) {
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
    const call=(path:string, init?:RequestInit)=>fetch("http://127.0.0.1:"+server.port+path,{headers:{"x-sol-session":session},...init});
    await run(root,call);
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
    expect((await call(url,{headers:{}})).status).toBe(403);
    expect((await call(url,{method:"HEAD"})).status).toBe(200);
    expect(await (await call(url)).text()).toBe("ok");
    const external=join(root,"../external-note.txt");
    writeFileSync(external,"device-wide");
    expect((await call("/__backend/download?path="+encodeURIComponent(external),{headers:{}})).status).toBe(403);
    const extRes=await call("/__backend/download?path="+encodeURIComponent(external));
    expect(extRes.status).toBe(200);
    expect(await extRes.text()).toBe("device-wide");
    expect((await call("/__backend/download?path="+encodeURIComponent(join(root,"../missing-file.txt")))).status).toBe(404);
  });
});
