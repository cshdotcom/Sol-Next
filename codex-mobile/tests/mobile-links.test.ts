// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { test, expect } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

test("a new tab opens with older WebView URL APIs and preserves native parsers", () => {
  const script = readFileSync(new URL("../android/session.js", import.meta.url), "utf8");
  const boot = (api: typeof URL) => runInNewContext(script,{
    URL:api,URLSearchParams,window:{fetch(){}},location:{hash:""}
  });
  class WebViewURL extends URL {}
  Object.defineProperties(WebViewURL,{
    parse:{value:undefined,writable:true},
    canParse:{value:undefined,writable:true},
  });
  boot(WebViewURL);
  expect(WebViewURL.parse("about:blank")?.href).toBe("about:blank");
  expect(WebViewURL.parse("../tabs", "https://example.org/path/")?.href).toBe("https://example.org/tabs");
  expect(WebViewURL.parse("bad url")).toBeNull();
  expect(WebViewURL.canParse("relative")).toBe(false);
  expect(WebViewURL.canParse("relative","https://example.org")).toBe(true);
  const parse=WebViewURL.parse, canParse=WebViewURL.canParse;
  boot(WebViewURL);
  expect(WebViewURL.parse).toBe(parse);
  expect(WebViewURL.canParse).toBe(canParse);
});

function click(href: string) {
  const listeners = new Map();
  const location={origin:"http://127.0.0.1:1",href:"unchanged"};
  runInNewContext(readFileSync(new URL("../android/personal.js",import.meta.url),"utf8"),{
    location, URL, window:{addEventListener(){}},
    document:{addEventListener:(name:string,f:any)=>listeners.set(name,f)},
    MutationObserver: class {},
  });
  const target={closest:()=>({getAttribute:(attr:string)=>attr==="href"?href:null})};
  listeners.get("click")({type:"click",target,preventDefault(){},stopImmediatePropagation(){}});
  return new URL(location.href,location.origin).searchParams.get("path");
}
test("download parameters decode once even if filenames contain literal percent escapes",()=>{
  const base="/data/user/0/app/sol_workbench/";
  for (const name of ["100%完成.csv","report%20.csv","财务+数据 #.txt","文件 01.pdf"]){
    const item=base+name;
    expect(click("/__dsh/download?path="+encodeURIComponent(item))).toBe(item);
    expect(click("/__backend/download?path="+encodeURIComponent(item))).toBe(item);
    expect(click("sandbox:"+encodeURI(item))).toBe(item);
  }
  expect(click(base+"100%完成.csv")).toBe(base+"100%完成.csv");
  expect(click("/other/file.txt")).toBeNull();
});

test("media cleanup ignores streamed text, releases reused and detached nodes and cancels pending loads",async()=>{
  const listeners = new Map<string,Function>();
  const released:string[]=[];
  const signals:AbortSignal[]=[];
  let reads=0,disconnected=false,observe!:(records:any[])=>void;
  class Image {
    nodeType=1;
    connected=true;
    constructor(public src:string){}
    get isConnected(){reads++;return this.connected}
    getAttribute(){reads++;return this.src}
  }
  class MockURL extends URL {
    static createObjectURL(){return "blob:preview-"+signals.length}
    static revokeObjectURL(url:string){released.push(url)}
  }
  runInNewContext(readFileSync(new URL("../android/personal.js",import.meta.url),"utf8"),{
    location:{origin:"http://127.0.0.1:1"}, URL:MockURL, AbortController,
    HTMLImageElement:Image,HTMLMediaElement:Image,
    document:{addEventListener(){}},window:{addEventListener:(name:string,cb:Function)=>listeners.set(name,cb)},
    MutationObserver:class {
      constructor(cb:typeof observe){observe=cb}
      observe(){disconnected=false}
      disconnect(){disconnected=true}
    },
    fetch:async (_:string,{signal}:{signal:AbortSignal})=>{
      signals.push(signal);
      if(signals.length===4)await new Promise((_,reject)=>signal.addEventListener("abort",()=>reject(Error())));
      return {ok:true,headers:{get:()=>"image/png"},blob:async()=>({})};
    },
  });
  const add=(target:Image)=>listeners.get("error")!({isTrusted:true,target,stopImmediatePropagation(){}});
  const images=[1,2,3,4].map(id=>new Image("/@fs/"+id+".png"));
  for(const image of images.slice(0,3))await add(image);
  const pending=add(images[3]!);
  reads=0;
  observe([{type:"childList",removedNodes:[]},{type:"childList",removedNodes:[{nodeType:3}]}]);
  expect(reads).toBe(0);
  images[0]!.src="/@fs/new.png";
  observe([{type:"attributes",target:images[0]}]);
  expect(reads).toBe(1);
  expect(released).toEqual(["blob:preview-1"]);
  images[1]!.connected=images[3]!.connected=false;
  observe([{type:"childList",removedNodes:[{nodeType:1,childElementCount:1},images[2]]}]);
  await pending;
  expect(signals[3]!.aborted).toBe(true);
  expect(released).toEqual(["blob:preview-1","blob:preview-2"]);
  listeners.get("pagehide")!({persisted:true});
  expect(disconnected).toBe(false);
  listeners.get("pagehide")!({persisted:false});
  expect(released).toEqual(["blob:preview-1","blob:preview-2","blob:preview-3"]);
  expect(disconnected).toBe(true);
});
