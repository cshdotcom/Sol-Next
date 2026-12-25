// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, truncateSync, writeFileSync } from "node:fs";
import { get } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { brotliDecompressSync, gzipSync, gunzipSync } from "node:zlib";
import { checkWebIndex, upgradeWebPack, writeWebPack } from "../web-pack.mjs";

test("index allows only exact aliases and complete, non-overlapping ranges",()=>{
  expect(checkWebIndex({"/b":[8,2,0],"/a":[0,8,2],"/c":[0,8,2]},10)).toHaveLength(3);
  for(const invalid of [[0,7,2],[0,8,1],[1,7,2],[2,1,0],[0,9,2],[1.2,2,0],[0,8,3],[0,8,2,0]]){
    expect(()=>checkWebIndex({"/a":[0,8,2],"/b":[8,2,0],"/bad":invalid},10)).toThrow();
  }
  expect(()=>checkWebIndex({"/a":[1,9,1]},10)).toThrow();
  expect(()=>checkWebIndex({"/a":[0,9,1]},10)).toThrow();
  expect(()=>checkWebIndex({"/a/../b":[0,10,1]},10)).toThrow();
});

test("legacy pack upgrades losslessly, preserves URL aliases and reuses a compact pack",async()=>{
  const dir=mkdtempSync(join(tmpdir(),"sol-web-pack-"));
  const index=join(dir,"web.index.json"),pack=join(dir,"web.pack");
  const text=Buffer.from(Array.from({length:700},(_,i)=>"export const key"+i+'="语言测试";').join("\n"));
  const small=Buffer.from("body{}"),image=Buffer.from([0,127,255]);
  const originals=[["/app.js",text],["/same.js",text],["/old.css",small],["/a.png",image]] as const;
  const saved={workspace:process.env.CODEX_WEB_WORKSPACE,session:process.env.SOL_WEB_SESSION};
  let server:any;
  try{
    let end=0;
    const chunks:Buffer[]=[],legacy:Record<string,number[]>={};
    for(const [name,raw] of originals){
      const data=raw===image?raw:gzipSync(raw,{level:4});
      legacy[name]=[end,data.length,raw===image?0:1];chunks.push(data);end+=data.length;
    }
    writeFileSync(index,JSON.stringify(legacy));writeFileSync(pack,Buffer.concat(chunks));
    upgradeWebPack(dir);
    const ix=JSON.parse(readFileSync(index,"utf8"));
    expect(ix["/app.js"][2]).toBe(2);
    expect(ix["/old.css"][2]).toBe(1);
    expect(ix["/app.js"]).toEqual(ix["/same.js"]);
    const inode=statSync(pack).ino;
    upgradeWebPack(dir);
    expect(statSync(pack).ino).toBe(inode);
    const bytes=readFileSync(pack);
    expect(bytes.length).toBeLessThan(end);
    for(const [name,raw] of originals){
      const [start,size,codec]=ix[name],buf=bytes.subarray(start,start+size);
      expect((codec===2?brotliDecompressSync(buf):codec===1?gunzipSync(buf):buf).equals(raw)).toBe(true);
    }
    const script=join(dir,"src/server/mobile-transport.ts");
    const view=join(dir,"scratch/asar/webview");
    mkdirSync(view,{recursive:true});
    writeFileSync(join(view,"index.html"),'<script src="/phone.js"></script><link href="/phone.css"><script src="/app.js"></script>');
    writeFileSync(join(view,"phone.js"),"updated voice");
    writeFileSync(join(view,"phone.css"),"body {}");
    mkdirSync(join(dir,"src/server"),{recursive:true});
    copyFileSync(join(import.meta.dir,"../codex-web/src/server/mobile-transport.ts"),script);
    process.env.CODEX_WEB_WORKSPACE=join(dir,"workspace");
    process.env.SOL_WEB_SESSION="a".repeat(64);
    server=await (await import(pathToFileURL(script).href)).openMobileTransport().listen();
    // node:http exposes the on-wire body; fetch can silently decode it for us.
    function request(name:string,accept?:string){
      return new Promise<any>((resolve,reject)=>{
        get("http://127.0.0.1:"+server.port+name,
          {headers:{"x-sol-session":"a".repeat(64),...(accept?{"Accept-Encoding":accept}:{})}},res=>{
            const pieces:Buffer[]=[];
            res.on("data",buf=>pieces.push(buf)).on("error",reject).on("end",()=>resolve({
              code:res.statusCode,encoding:res.headers["content-encoding"],vary:res.headers.vary,body:Buffer.concat(pieces),
            }));
          }).on("error",reject);
      });
    }
    const shell=(await request("/thread/qa")).body.toString();
    const versioned=shell.match(/src="(\/phone\.js\?v=[0-9a-f]{20})"/)?.[1];
    expect(versioned).toBeDefined();
    expect((await request(versioned!)).body.toString()).toBe("updated voice");
    expect(shell).toMatch(/href="\/phone\.css\?v=[0-9a-f]{20}"/);
    expect(shell).toContain('src="/app.js"');
    for(const accept of [undefined,"identity","*","x-br","br;q=0, gzip","BR; q=0.000"]){
      const result=await request("/app.js",accept);
      expect(result.code).toBe(200);
      expect(result.encoding).toBeUndefined();
      expect(result.vary).toBe("Accept-Encoding");
      expect(result.body.equals(text)).toBe(true);
    }
    const br=await request("/same.js","gzip, BR;q=0.8");
    expect(br.encoding).toBe("br");
    expect(brotliDecompressSync(br.body).equals(text)).toBe(true);
    const gz=await request("/old.css","gzip");
    expect(gz.encoding).toBe("gzip");
    expect(gunzipSync(gz.body).equals(small)).toBe(true);
    expect((await request("/old.css","identity")).body.equals(small)).toBe(true);
    expect((await request("/a.png","br")).body.equals(image)).toBe(true);
    // Interleave reads from different offsets, including aliased and
    // compressed resources. A shared implicit file cursor corrupts these.
    await Promise.all(Array.from({length:24}, async (_,i)=>{
      const [name,raw]=originals[i%originals.length]!;
      const response=await request(name,i%3?"identity":"br,gzip");
      expect(response.code).toBe(200);
      const bytes=response.encoding==="br"?brotliDecompressSync(response.body):
        response.encoding==="gzip"?gunzipSync(response.body):response.body;
      expect(bytes.equals(raw)).toBe(true);
    }));
    const head=await fetch("http://127.0.0.1:"+server.port+"/a.png",{method:"HEAD"});
    expect(head.status).toBe(200);
    expect((await head.arrayBuffer()).byteLength).toBe(0);
    truncateSync(pack,bytes.length-1);
    expect((await request("/a.png")).code).toBe(500);
    await server.stop(true);server=null;
    writeWebPack(dir,originals);
    expect(readFileSync(pack).equals(bytes)).toBe(true);
    expect(JSON.parse(readFileSync(index,"utf8"))).toEqual(ix);
  }finally{
    await server?.stop(true);
    if(saved.workspace===undefined)delete process.env.CODEX_WEB_WORKSPACE;else process.env.CODEX_WEB_WORKSPACE=saved.workspace;
    if(saved.session===undefined)delete process.env.SOL_WEB_SESSION;else process.env.SOL_WEB_SESSION=saved.session;
    rmSync(dir,{recursive:true,force:true});
  }
});
