import { expect, test } from "bun:test";
import { EventEmitter, once } from "node:events";
import { spawn as launch } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { PassThrough, Transform } from "node:stream";
import { readFileSync } from "node:fs";
import path from "node:path";
import { runInNewContext } from "node:vm";

const source = readFileSync(new URL("../android/boot.cjs", import.meta.url), "utf8");
const exclude = 'shell_environment_policy.exclude=["SOL_RT_PROXY_TOKEN", "SOL_WEB_*", "CODEX_WEB_*"]';

function boot(parent = "4242", realPipe: boolean|string = false, apiKey = "", stdin?: PassThrough) {
  const apiArgs = ["-c", 'cli_auth_credentials_store="ephemeral"', "-c", 'forced_login_method="api"',
    "-c", 'model_provider="openai"'];
  const env = {
    HOME: "/home", CODEX_HOME: "/home/.codex", CODEX_WEB_WORKSPACE: "/work",
    CODEX_WEB_USER_DATA: "/data", CODEX_CLI_PATH: "/bin/codex",
    SOL_WEB_ARGS: JSON.stringify(["-c", exclude, ...(apiKey ? apiArgs : [])]),
    SOL_WEB_OPENAI_KEY: apiKey,
    SOL_WEB_ACTION_GUARD: "00000000-0000-4000-8000-000000000000",
    SOL_WEB_PARENT: parent,
  };
  const hostStdout: string[]=[];
  const host = Object.assign(new EventEmitter(), { stdin, env, exit() {} });
  const cp = {
    spawn(file: string, argv: string[], opts: { env: Record<string,string>,stdio?:string[] } = { env: {} }) {
      // Exercise Bun's actual subprocess streams with a local echo process.
      if(realPipe)return launch(process.execPath,["-e",typeof realPipe==="string"?realPipe:"process.stdin.pipe(process.stdout)"],
        {stdio:["pipe","pipe","pipe"],env:{}}) as any;
      const raw = new PassThrough();
      return Object.assign(new EventEmitter(), {
        file, argv, opts, raw, stdin:new PassThrough(), stdout:raw, killed: false, kill() { this.killed = true; },
      });
    },
  };
  const modules: Record<string,unknown> = {
    "node:child_process": cp, "node:path": path, "node:crypto": {createHash,randomUUID}, "node:stream": {Transform},
    "node:os": { availableParallelism: () => 4 },
    "node:fs": { existsSync: () => true, mkdirSync() {} }, "./access.cjs": { seedAccess() {} },
    "./src/server/mobile-config.ts": { mobileAppServerArgs: (a: string[]) => a, seedMobileBrowserPreference() {} },
  };
  const console={log(...items: unknown[]){hostStdout.push(items.map(String).join(" "));},info(){},warn(){},error(){},debug(){}};
  let parsed = 0;
  const codec = { stringify: JSON.stringify, parse: (s:string)=>{parsed++;return JSON.parse(s)} };
  runInNewContext(source, { process:host, require: (id: string) => modules[id], console, Buffer, JSON:codec,
    setTimeout, clearTimeout, setInterval:()=>({unref(){}}) });
  return { spawn: cp.spawn, env, hostStdout, console, parsed:()=>parsed };
}

const notification=(method:string,threadId:string,turnId:string,items:unknown[]=[]) =>
  JSON.stringify({method,params:{threadId,turn:{
    id:turnId,clientTurnId:null,rootTurnId:null,items,itemsView:"full",
    status:method==="turn/started"?"inProgress":"completed",error:null,
    startedAt:1,completedAt:2,durationMs:1,
  }}})+"\n";

test("stdio app-server emits one active edge until every parallel turn and child ends",()=>{
  const {spawn,hostStdout}=boot();
  const options={stdio:["pipe","pipe","pipe"],env:{}};
  const first=spawn("codex",["app-server","--analytics-default-enabled"],options);
  const second=spawn("/bin/codex",["app-server","--analytics-default-enabled"],options);
  const desktopRead:string[]=[];
  first.stdout.on("data",(data:Buffer)=>desktopRead.push(data.toString()));
  second.stdout.on("data",()=>{});
  const turnA=notification("turn/started","thread-a","turn-a");
  first.stdout.write(turnA);
  first.stdout.write(turnA);
  first.stdout.write(notification("turn/started","thread-a","turn-b"));
  first.stdout.write(notification("turn/completed","thread-a","turn-a"));
  second.stdout.write(notification("turn/started","thread-b","turn-c"));
  first.stdout.write(notification("turn/completed","thread-a","turn-b"));
  first.emit("exit",0);
  second.stdout.write(notification("turn/completed","thread-b","turn-c"));
  expect(hostStdout.filter(x=>x.startsWith("SOL_TURN_"))).toEqual(["SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
  expect(desktopRead.join("")).toContain(turnA);
  expect(hostStdout.some(x=>x.includes("thread-")||x.includes("turn-a"))).toBe(false);
});

test("only actual stdio notification envelopes count and ordinary JSON stays private",()=>{
  const {spawn,hostStdout}=boot();
  const options={stdio:["pipe","pipe","pipe"],env:{}};
  const cli=spawn("codex",["app-server"],options);
  const events:string[]=[];
  cli.stdout.on("data",(data:Buffer)=>events.push(data.toString()));
  for(const msg of [
    {id:7,method:"turn/started",params:{threadId:"rpc-request",turn:{id:"secret-request"}}},
    {method:"unrelated",params:{threadId:"unrelated",turn:{id:"unrelated"}}},
    {method:"turn/started",params:{threadId:"missing-id",turn:{}}},
  ])cli.stdout.write(JSON.stringify(msg)+"\n");
  cli.stdout.write(notification("turn/started","private-thread","private-turn"));
  cli.stdout.write(notification("turn/completed","private-thread","private-turn",[{text:"private answer"}]));
  const nonPipe=spawn("codex",["app-server"],{stdio:["ignore","pipe","pipe"],env:{}});
  nonPipe.stdout.on("data",()=>{});
  nonPipe.stdout.write(notification("turn/started","wrong-mode","wrong-mode"));
  expect(hostStdout.filter(x=>x.startsWith("SOL_TURN_"))).toEqual(["SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
  expect(hostStdout.join("\n")).not.toMatch(/private|secret|unrelated|wrong-mode/);
  expect(events.join("")).toContain("private answer");
});

test("split and oversized completed notifications use a bounded prefix only",()=>{
  const {spawn,hostStdout}=boot();
  const child=spawn("codex",["app-server"],{stdio:["pipe","pipe","pipe"],env:{}});
  const consumed:string[]=[];
  child.stdout.on("data",(data:Buffer)=>consumed.push(data.toString()));
  const start=notification("turn/started","thread","turn");
  child.stdout.write(start.slice(0,17));
  child.stdout.write(start.slice(17));
  const final=notification("turn/completed","thread","turn",[{text:"x".repeat(96*1024)}]);
  const bytes=Buffer.from(final);
  for(let offset=0;offset<bytes.length;offset+=4093)child.stdout.write(bytes.subarray(offset,offset+4093));
  expect(hostStdout.filter(x=>x.startsWith("SOL_TURN_"))).toEqual(["SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
  expect(consumed.join("")).toBe(start+final);
});

test("complete bursts bypass parsing but a lifecycle marker split across reads still reaches the observer",()=>{
  const {spawn,hostStdout,parsed}=boot();
  const child=spawn("codex",["app-server"]);
  const rows=Buffer.from((JSON.stringify({
    method:"item/agentMessage/delta",params:{threadId:"t",itemId:"i",delta:"中文🙂"},
  })+"\n").repeat(240));
  const bytes:Buffer[]=[];
  child.stdout.on("data",(b:Buffer)=>bytes.push(b));
  const count=parsed();
  child.stdout.write(rows);
  expect(parsed()).toBe(count);
  const start=notification("turn/started","t","u"), end=notification("turn/completed","t","u");
  const split=start.indexOf("turn/")+2;
  child.stdout.write(start.slice(0,split));
  child.stdout.write(start.slice(split));
  child.stdout.write(rows);
  child.stdout.write(Buffer.concat([rows,Buffer.from(end),rows]));
  expect(parsed()-count).toBe(2);
  expect(Buffer.concat(bytes)).toEqual(Buffer.concat([rows,Buffer.from(start),rows,rows,Buffer.from(end),rows]));
  expect(hostStdout).toEqual(["SOL_APP_SERVER","SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
  child.emit("close");
});

test("child exit ends its active turns once and non-server commands are ignored",()=>{
  const {spawn,hostStdout}=boot();
  const options={stdio:["pipe","pipe","pipe"],env:{}};
  const server=spawn("codex",["app-server"],options);
  server.stdout.on("data",()=>{});
  server.stdout.write(notification("turn/started","thread","turn"));
  server.emit("exit",1);
  server.emit("close",null);
  server.stdout.write(notification("turn/started","thread","late"));
  expect(server.stdout.listenerCount("data")).toBe(1);
  expect(hostStdout.filter(x=>x.startsWith("SOL_TURN_"))).toEqual(["SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
});

test("a non-Android host, other binaries, sockets, daemon and unrelated logs cannot trigger markers",()=>{
  const {spawn,hostStdout,console}=boot();
  const local=boot("");
  const options={stdio:["pipe","pipe","pipe"],env:{}};
  for(const child of [
    local.spawn("codex",["app-server"],options),
    spawn("other",["app-server"],options),
    spawn("codex",["exec"],options),
    spawn("codex",["app-server","daemon","version"],options),
    spawn("codex",["app-server","proxy"],options),
    spawn("codex",["app-server","--listen","ws://127.0.0.1:0"],options),
    spawn("codex",["app-server","--listen=unix://test"],options),
  ])expect(child.stdout.listenerCount("data")).toBe(0);
  console.log("SOL_TURN_ACTIVE");
  console.log("SOL_TURN_IDLE");
  expect(hostStdout.filter(x=>x.startsWith("SOL_TURN_"))).toEqual([]);
});

test("the observer never drains a paused stream or decodes deltas, including multi-megabyte records",()=>{
  const {spawn,hostStdout,parsed}=boot();
  const child=spawn("codex",["app-server","--listen","stdio://"]);
  const n=parsed();
  expect(child.stdout.readableFlowing).not.toBe(true);
  let count=0;
  child.stdout.on("data",(chunk:Buffer)=>{count+=chunk.length});
  const delta=JSON.stringify({method:"item/agentMessage/delta",params:{delta:"ordinary"}})+"\n";
  child.stdout.write(delta.repeat(1000));
  const block=Buffer.alloc(8192,97);
  for(let i=0;i<256;i++)child.stdout.write(block);
  child.stdout.write("\n");
  expect(count).toBe(1000*delta.length+block.length*256+1);
  expect(parsed()).toBe(n);
  child.stdout.write('{"method":"turn/started",oops}\n');
  const start=notification("turn/started","one","alpha");
  const end=notification("turn/completed","one","alpha");
  child.stdout.write(start+end+end+start);
  expect(hostStdout).toEqual(["SOL_APP_SERVER","SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
});

test("128 concurrent turns remain independent across children and thread IDs",()=>{
  const {spawn,hostStdout}=boot();
  const one=spawn("codex",["app-server"]),two=spawn("codex",["app-server"]);
  for(const child of [one,two]){
    child.stdout.on("data",()=>{});
    for(let i=0;i<128;i++)child.stdout.write(notification("turn/started","t"+i,"reused"));
  }
  one.emit("close");
  for(let i=127;i>0;i--)two.stdout.write(notification("turn/completed","t"+i,"reused"));
  expect(hostStdout).toEqual(["SOL_APP_SERVER","SOL_APP_SERVER","SOL_TURN_ACTIVE"]);
  two.stdout.emit("close");
  two.emit("exit");
  expect(hostStdout).toEqual(["SOL_APP_SERVER","SOL_APP_SERVER","SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
});

test("the existing transport gets byte-identical output on actual Bun stdio pipes",async()=>{
  const {spawn,hostStdout}=boot("4242",true);
  const child=spawn("codex",["app-server","--analytics-default-enabled"],{stdio:["pipe","pipe","pipe"],env:{}});
  const chunks:Buffer[]=[];
  const packet=Buffer.from(notification("turn/started","example","test")
    +notification("turn/completed","example","test",[{text:"中文🙂".repeat(35000)}]));
  const closed=once(child,"close");
  child.stdout.on("data",(chunk:Buffer)=>chunks.push(chunk));
  child.stdin.end(packet);
  expect((await closed)[0]).toBe(0);
  expect(Buffer.concat(chunks).equals(packet)).toBe(true);
  expect(hostStdout).toEqual(["SOL_APP_SERVER","SOL_TURN_ACTIVE","SOL_TURN_IDLE"]);
});

test("official API holds fragmented initialization until private login completes", async () => {
  const key = "dummy-private-key";
  const {spawn, env, hostStdout} = boot("4242", false, key);
  const child = spawn("codex", ["app-server"], {env: {SOL_WEB_OPENAI_KEY:key}});
  const output: string[] = [];
  child.stdout.on("data", (data: Buffer) => output.push(data.toString()));
  expect(env.SOL_WEB_OPENAI_KEY).toBeUndefined();
  expect(JSON.stringify([child.opts, child.argv])).not.toContain(key);
  const init = JSON.stringify({id:0, result:{userAgent:"test"}})+"\n";
  const event = '{"method":"account/updated"}\n';
  const written = once(child.stdin, "data");
  child.raw.write(init.slice(0,5));
  child.raw.write(init.slice(5)+event);
  const rpc = JSON.parse((await written)[0].toString());
  expect(rpc.method).toBe("account/login/start");
  expect(rpc.params).toEqual({type:"apiKey",apiKey:key});
  expect(output).toEqual([]);
  const login = JSON.stringify({id:rpc.id,result:{type:"apiKey"}})+"\n";
  child.raw.write(login.slice(0,15));
  child.raw.write(login.slice(15)+event);
  child.raw.write(event);
  child.raw.end();
  await once(child.stdout, "end");
  expect(output.join("")).toBe(init+event+event+event);
  expect(hostStdout.join(" ")).not.toContain(key);
  expect(child.killed).toBe(false);
});

test("failed API initialization never forwards private RPC or falls back to persisted login", async () => {
  const {spawn, hostStdout} = boot("4242", false, "private-key");
  expect(() => spawn("codex", ["app-server","--listen","ws://127.0.0.1:1"])).toThrow();
  const child = spawn("codex", ["app-server"]);
  const output: string[] = [];
  child.stdout.on("data", (data: Buffer) => output.push(data.toString()));
  const written = once(child.stdin,"data");
  child.raw.write('{"id":1,"result":{"userAgent":"test"}}\n');
  const rpc = JSON.parse((await written)[0].toString());
  child.raw.write(JSON.stringify({id:rpc.id, error:{message:"private-key"}})+"\n");
  child.raw.end("null\n");
  await once(child.stdout, "end");
  child.emit("close");
  expect(child.killed).toBe(true);
  expect(output).toEqual([]);
  expect(hostStdout.filter(line => line==="SOL_API_LOGIN_ERROR")).toHaveLength(1);
  expect(hostStdout.join(" ")).not.toContain("private-key");
});

function screenHarness(){
  const host=new PassThrough();
  const {spawn,hostStdout}=boot("4242",false,"",host);
  const child=spawn("codex",["app-server"]);
  const threadId=randomUUID(), outgoing:string[]=[], desktop:string[]=[];
  child.stdin.on("data",(b:Buffer)=>outgoing.push(b.toString()));
  child.stdout.on("data",(b:Buffer)=>desktop.push(b.toString()));
  child.stdout.read(0);
  const start=(id="user")=>child.raw.write(notification("turn/started",threadId,id));
  const finish=(id="user",status="completed")=>child.raw.write(
    notification("turn/completed",threadId,id).replace('"status":"completed"','"status":"'+status+'"'));
  const signal=()=>{
    const token=randomUUID();
    host.write(JSON.stringify({threadId,signal:token})+"\n");
    return token;
  };
  const stages=()=>hostStdout.filter(x=>x.startsWith("SOL_SCREEN_"));
  return {host,child,threadId,start,finish,signal,stages,outgoing,desktop,spawn,hostStdout};
}

test("only the last screen signal wakes that same CLI, without a user message or leaked RPC",()=>{
  const {host,child,threadId,start,finish,signal,stages,outgoing,desktop,hostStdout}=screenHarness();
  start();
  const skipped=signal(), latest=signal();
  expect(outgoing).toHaveLength(0);
  expect(stages()).toEqual(["SOL_SCREEN_ABORT "+skipped]);
  finish();
  expect(outgoing).toHaveLength(1);
  const rpc=JSON.parse(outgoing[0]!);
  expect(rpc).toEqual({id:rpc.id,method:"turn/start",params:{
    threadId,input:[],turnTrigger:"virtual_screen",toolOutput:{name:"live_virtual_screen",output:latest}
  }});
  host.write(JSON.stringify({cancel:latest})+"\n");
  start("screen");
  const reply=JSON.stringify({id:rpc.id,result:{turn:{id:"screen",status:"inProgress"}}})+"\n";
  const ordinary=JSON.stringify({id:99,result:{answer:"hello"}})+"\n";
  child.raw.write(ordinary+reply.slice(0,15));
  child.raw.write(reply.slice(15)+ordinary);
  expect(stages()).toEqual(["SOL_SCREEN_ABORT "+skipped,"SOL_SCREEN_ACK "+latest]);
  const queued=signal();
  expect(outgoing).toHaveLength(1);
  finish("screen");
  expect(stages().at(-1)).toBe("SOL_SCREEN_DONE "+latest);
  expect(JSON.parse(outgoing[1]!).params.toolOutput.output).toBe(queued);
  expect(desktop.join("")).toContain(ordinary+ordinary);
  expect(desktop.join("")).not.toContain(rpc.id);
  expect(hostStdout.join("")).not.toContain(threadId);
  child.emit("close");
  expect(stages().at(-1)).toBe("SOL_SCREEN_ABORT "+queued);
});

test("screen routing rejects ambiguous, foreign, oversized, malformed and replayed commands",()=>{
  const {host,child,threadId,start,finish,signal,stages,outgoing,spawn}=screenHarness();
  const unknown=signal();
  start();finish();
  const token=randomUUID(), good=JSON.stringify({threadId,signal:token});
  for(const value of [
    "?",good.replace(threadId,"bad"),good.replace(token,"not-an-id"),
    good.replace('{"threadId"', '{"signal":"duplicate","threadId"'),
    JSON.stringify({threadId,signal:token,op:"open"}),JSON.stringify({threadId,signal:unknown}),
    " ".repeat(279)+good,
  ])host.write(value+"\n");
  expect(outgoing).toHaveLength(0);
  host.write(good.slice(0,8));
  host.write(good.slice(8)+"\n"+good+"\n");
  expect(outgoing).toHaveLength(1);
  const id=JSON.parse(outgoing[0]!).id;
  child.raw.write(JSON.stringify({id,error:{message:"private"}})+"\n");
  const other=spawn("codex",["app-server"]);
  other.stdout.on("data",()=>{});
  other.stdout.read(0);
  other.raw.write(notification("turn/started",threadId,"other"));
  const ambiguous=signal();
  expect(stages()).toEqual([unknown,token,ambiguous].map(id=>"SOL_SCREEN_ABORT "+id));
  child.emit("close");other.emit("close");
});

test("foreground input, interrupt, cancel or failed turn cannot restart queued work",()=>{
  for(const action of ["turn/interrupt","turn/start","turn/steer","cancel","failed","interrupted"]){
    const {host,child,threadId,start,finish,signal,stages,outgoing}=screenHarness();
    start();
    const token=signal();
    if(action==="cancel")host.write(JSON.stringify({cancel:token})+"\n");
    if(action.startsWith("turn/")){
      const message=JSON.stringify({method:action,id:1,params:{threadId}})+"\n";
      child.stdin.write(message.slice(0,6));
      child.stdin.write(message.slice(6));
    }
    finish("user",["failed","interrupted"].includes(action)?action:"completed");
    expect(outgoing.join("")).not.toContain("live_virtual_screen");
    expect(stages()).toEqual(["SOL_SCREEN_ABORT "+token]);
    child.emit("close");
  }
});

test("a completion can race the reply, and interruption blocks subsequent work",()=>{
  for(const status of ["completed","interrupted"]){
    const {child,start,finish,signal,stages,outgoing}=screenHarness();
    start();finish();
    const first=signal(), second=signal(),rpc=JSON.parse(outgoing[0]!);
    start("screen");
    finish("screen",status);
    child.raw.write(JSON.stringify({id:rpc.id,result:{turn:{id:"screen"}}})+"\n");
    expect(stages()).toContain("SOL_SCREEN_ACK "+first);
    if(status==="completed"){
      expect(stages()).toContain("SOL_SCREEN_DONE "+first);
      expect(outgoing).toHaveLength(2);
    }else{
      expect(stages()).toContain("SOL_SCREEN_ABORT "+first);
      expect(stages()).toContain("SOL_SCREEN_ABORT "+second);
      expect(outgoing).toHaveLength(1);
    }
    child.emit("close");
  }
});

test("large terminal items keep their real terminal status and preserve all bytes",()=>{
  for(const status of ["completed","failed"]){
    const {child,start,threadId,signal,desktop,outgoing,stages}=screenHarness();
    start();
    const token=signal();
    const large=notification("turn/completed",threadId,"user",[{text:"xyz".repeat(52000)}])
      .replace('"status":"completed"','"status":"'+status+'"');
    const bytes=Buffer.from(large);
    for(let i=0;i<bytes.length;i+=299)child.raw.write(bytes.subarray(i,i+299));
    expect(outgoing.length).toBe(status==="completed"?1:0);
    expect(stages()).toEqual(status==="completed"?[]:["SOL_SCREEN_ABORT "+token]);
    expect(desktop.join("")).toEndWith(large);
    child.emit("close");
  }
});

test("ordinary input arriving after screen ACK prevents another wake on completion",()=>{
  const {child,start,finish,threadId,signal,outgoing,stages}=screenHarness();
  start();finish();
  const first=signal(),rpc=JSON.parse(outgoing[0]!);
  child.raw.write(JSON.stringify({id:rpc.id,result:{turn:{id:"wake"}}})+"\n");
  start("wake");
  const queued=signal();
  child.stdin.write(JSON.stringify({id:99,method:"turn/steer",params:{threadId}})+"\n");
  finish("wake");
  expect(stages()).toEqual(["SOL_SCREEN_ACK "+first,"SOL_SCREEN_ABORT "+queued,"SOL_SCREEN_DONE "+first]);
  expect(outgoing.filter(x=>x.includes("live_virtual_screen"))).toHaveLength(1);
  child.emit("close");
});

test("actual Bun child pipe consumes private screen replies and preserves desktop notifications",async()=>{
  const host=new PassThrough(),thread=randomUUID(),signal=randomUUID();
  const terminal=notification("turn/started",thread,"one")+notification("turn/completed",thread,"one");
  const follow=notification("turn/started",thread,"two")+notification("turn/completed",thread,"two");
  const program=[
    "process.stdout.write("+JSON.stringify(terminal)+");",
    "process.stdin.once('data',b=>{",
    " const rpc=JSON.parse(b);",
    " process.stdout.write(JSON.stringify({id:rpc.id,result:{turn:{id:'two'}}})+'\\n'+"+JSON.stringify(follow)+");",
    " process.stdin.pause();",
    "});",
  ].join("\n");
  const {spawn,hostStdout}=boot("4242",program,"",host);
  const child=spawn("codex",["app-server"]);
  const closed=once(child,"close");
  let received="";
  child.stdout.on("data",(b:Buffer)=>{
    received+=b.toString();
    if(received===terminal)host.write(JSON.stringify({threadId:thread,signal})+"\n");
    if(received.endsWith(follow))child.stdin.end();
  });
  const timer=setTimeout(()=>child.kill(),2000);
  try{
    expect((await closed)[0]).toBe(0);
    expect(received).toBe(terminal+follow);
    expect(hostStdout.filter(s=>s.startsWith("SOL_SCREEN"))).toEqual([
      "SOL_SCREEN_ACK "+signal,"SOL_SCREEN_DONE "+signal
    ]);
  }finally{clearTimeout(timer)}
});

test("a steer retires the exact active turn before dispatch and waits for its own user message",()=>{
  const {child,start,finish,threadId,hostStdout}=screenHarness();
  const turn=randomUUID(),other=randomUUID();
  const digest=createHash("sha256").update("00000000-0000-4000-8000-000000000000:"+threadId+":"+turn).digest("hex");
  const actions=()=>hostStdout.filter(x=>x.startsWith("SOL_ACTION "));
  const input=(text:string)=>[{type:"text",text}];
  const steer=(text:string,expectedTurnId=turn)=>JSON.stringify({id:4,method:"turn/steer",
    params:{threadId,expectedTurnId,input:input(text)}})+"\n";
  const delivered=(text:string,turnId=turn)=>JSON.stringify({method:"item/started",
    params:{threadId,turnId,item:{type:"userMessage",id:"ui",content:input(text)}}})+"\n";
  expect(child.opts.env.SOL_WEB_ACTION_GUARD).toBeUndefined();
  start(turn);
  child.stdin.write(steer("private",other));
  child.stdin.write(steer("  "));
  child.stdin.write(JSON.stringify({id:3,method:"turn/start",params:{threadId}})+"\n");
  expect(actions()).toEqual([]);
  const first=steer("暂停第一个操作");
  child.stdin.write(first.slice(0,10));
  expect(actions()).toEqual([]);
  child.stdin.write(first.slice(10));
  for(const b of Buffer.from(steer("核对后再继续")))child.stdin.write(Buffer.from([b]));
  expect(actions()).toEqual(["SOL_ACTION steer "+digest,"SOL_ACTION steer "+digest]);
  child.raw.write(delivered("暂停第一个操作")+delivered("核对后再继续",other));
  expect(actions()).toHaveLength(2);
  const bytes=Buffer.from(delivered("核对后再继续"));
  for(let i=0;i<bytes.length;i+=3)child.raw.write(bytes.subarray(i,i+3));
  child.raw.write(bytes);
  expect(actions().slice(2)).toEqual(["SOL_ACTION resume "+digest]);
  finish(turn);
  child.stdin.write(steer("too late"));
  expect(actions()).toHaveLength(3);
  expect(hostStdout.some(line=>line.includes(threadId)||line.includes(turn)||line.includes("核对"))).toBe(false);
  child.emit("close");
});

test("interrupt cancels a pending steer and late delivery cannot authorize old work",()=>{
  const {child,start,threadId,hostStdout}=screenHarness();
  const turnId=randomUUID();
  const input=[{type:"text",text:"stop after reading"}];
  start(turnId);
  for(const [method,params] of [
    ["turn/steer",{threadId,expectedTurnId:turnId,input}],
    ["turn/interrupt",{threadId:randomUUID(),turnId}],
    ["turn/interrupt",{threadId,turnId:randomUUID()}],
    ["turn/interrupt",{threadId,turnId}],
  ])child.stdin.write(JSON.stringify({id:42,method,params})+"\n");
  child.raw.write(JSON.stringify({method:"item/completed",params:{
    threadId,turnId,item:{id:"a",type:"userMessage",content:input},
  }})+"\n");
  const events=hostStdout.filter(x=>x.startsWith("SOL_ACTION ")).map(x=>x.split(" ")[1]);
  expect(events).toEqual(["steer","interrupt"]);
  child.emit("close");
});
