// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Run with Bun and the staged, signed skills and marketplace only. All writes
// go to a disposable HOME and project. No model, login or plugin installation.
import fs from "node:fs";
import path from "node:path";
import { spawn, execFileSync } from "node:child_process";
import { createInterface } from "node:readline";
import { once } from "node:events";
import assert from "node:assert/strict";

const runtime = fs.realpathSync(process.argv[2] || ".");
const catalog = path.join(runtime,"marketplace");
const original = JSON.parse(fs.readFileSync(path.join(catalog,".agents/plugins/marketplace.json"),"utf8"));
const tmp = fs.mkdtempSync(path.resolve(process.env.TMPDIR || runtime,"engine-test-"));
const home = path.join(tmp, "home"), codex = path.join(home,".codex"), cwd = path.join(tmp,"project");
const env = { PATH: process.env.PATH, HOME: home, CODEX_HOME: codex, TMPDIR: path.join(tmp,"tmp"),
  GIT_CONFIG_NOSYSTEM: "1", GIT_CONFIG_GLOBAL: "/dev/null", GIT_TERMINAL_PROMPT: "0",
  LANG: "C.UTF-8", LC_ALL: "C.UTF-8" };
for(const name of ["PREFIX","SOL_TERMUX_PREFIX","SOL_NATIVE_LIB_DIR","GIT_EXEC_PATH","SHELL"]) {
  if(process.env[name]) env[name]=process.env[name];
}
const cli = process.env.CODEX_CLI_PATH || "codex";
const expectedVersion = process.env.CODEX_EXPECTED_VERSION || "codex-cli 0.181.0-alpha.15";
const excluded = ["SOL_RT_PROXY_TOKEN", "SOL_WEB_*", "CODEX_WEB_*"];
const git = args => execFileSync("git", args, { cwd, env, encoding: "utf8", stdio: ["ignore","pipe","pipe"] });
let child;
const failed=[];
async function test(name, fn) {
  try { console.log("PASS",name,await fn()); }
  catch (e) { failed.push(name); console.log("FAIL",name,e.message.slice(0,230)); }
}
try {
  for(const dir of [cwd,codex,env.TMPDIR])fs.mkdirSync(dir,{recursive:true});
  fs.cpSync(path.join(runtime,"skills"),path.join(codex,"skills"),{recursive:true});
  const codexSkills=fs.realpathSync(path.join(codex,"skills"));
  git(["init","-q"]);
  const version = execFileSync(cli, ["--version"],{cwd,env,encoding:"utf8"}).trim();
  assert.equal(version,expectedVersion);
  console.log(version, git(["--version"]).trim());
  const overrides = [
    'approval_policy="never"', 'sandbox_mode="danger-full-access"',
    "features.shell_tool=true","features.unified_exec=true","features.shell_snapshot=false",
    "shell_environment_policy.exclude="+JSON.stringify(excluded),
    "analytics.enabled=false", "check_for_update_on_startup=false",
    'projects={ ' + JSON.stringify(cwd) + ' = { trust_level = "trusted" } }',
    'marketplaces.sol-personal.source_type="local"',
    'marketplaces.sol-personal.source='+JSON.stringify(catalog),
    "marketplaces.sol-personal.auto_update=false",
  ];
  // Seed only synthetic values in the app-server. Send no env or sandbox overrides
  // to command/exec, so the inherited shell policy itself has to remove them.
  const serverEnv = {...env, SOL_RT_PROXY_TOKEN:"fixture", SOL_WEB_PROBE:"fixture",
    CODEX_WEB_PROBE:"fixture", SOLNEXT_SMOKE_CONTROL:"allowed"};
  child = spawn(cli,[...overrides.flatMap(x=>["-c",x]),"app-server"],{cwd,env:serverEnv,stdio:["pipe","pipe","pipe"]});
  const pending = new Map(), updates = [];
  let serial=0;
  const send = msg=>child.stdin.write(JSON.stringify(msg)+"\n");
  const request = (method,params={}) => new Promise((resolve,reject)=>{
    const id=++serial;
    const timer=setTimeout(()=>{pending.delete(id);reject(new Error("Timeout "+method))},18000);
    pending.set(id,data=>{clearTimeout(timer);if(data.error)reject(new Error(method+" "+data.error.message));else resolve(data.result)});
    send({id,method,params});
  });
  child.once("exit",()=>{
    for(const cb of pending.values())cb({error:{message:"app-server exited"}});
    pending.clear();
  });
  child.stderr.resume();
  createInterface({input:child.stdout}).on("line",line=>{
    let msg;
    try { msg=JSON.parse(line); }catch{return}
    if(msg.method==="fs/changed")updates.push(msg.params);
    if(msg.id!=null && pending.has(msg.id) && !msg.method) {
      const cb=pending.get(msg.id);pending.delete(msg.id);cb(msg);
    }
  });
  const init=await request("initialize",{clientInfo:{name:"solnext_test",version:"1.0.0"},capabilities:{experimentalApi:true}});
  assert.ok(init?.userAgent);
  send({method:"initialized"});
  await test("config/read shell policy",async()=>{
    const {config}=await request("config/read",{cwd,includeLayers:false});
    assert.equal(config.approval_policy,"never");
    assert.equal(config.sandbox_mode,"danger-full-access");
    assert.equal(config.features?.shell_tool,true);
    assert.equal(config.features?.unified_exec,true);
    assert.equal(config.features?.shell_snapshot,false);
    assert.deepEqual(config.shell_environment_policy?.exclude,excluded);
    return "full access, never, shell and unified exec enabled, snapshots disabled";
  });
  await test("command/exec shell + Git + environment",async()=>{
    const script=[
      'test "$SOLNEXT_SMOKE_CONTROL" = allowed || exit 40',
      'test "${SOL_RT_PROXY_TOKEN+x}" != x || exit 41',
      'test "${SOL_WEB_PROBE+x}" != x || exit 42',
      'test "${CODEX_WEB_PROBE+x}" != x || exit 43',
      'set -e',
      'pwd -P',
      'git rev-parse --show-toplevel',
      'git rev-parse --is-inside-work-tree',
    ].join("\n");
    const reply=await request("command/exec",{cwd,command:[env.SHELL || "/bin/sh","-lc",script],timeoutMs:10000});
    assert.equal(reply.exitCode,0,"Shell failed (40 control absent, 41–43 excluded variable inherited): "+reply.exitCode);
    const project=fs.realpathSync(cwd);
    assert.deepEqual(reply.stdout.trimEnd().split(/\r?\n/),[project,project,"true"]);
    return "pwd and Git match temporary project, control inherited, proxy token and web variables absent";
  });
  await test("skills/list", async()=>{
    const found=await request("skills/list",{cwds:[cwd],forceReload:true});
    const entry=found.data.find(x=>x.cwd===cwd);
    const list=entry.skills.filter(s=>s.path.startsWith(codexSkills+path.sep) && !s.path.includes(path.sep+".system"+path.sep));
    const paths=new Set(list.map(s=>path.relative(codexSkills,s.path).split(path.sep)[0]));
    const missing=fs.readdirSync(path.join(runtime,"skills")).filter(n=>!paths.has(n));
    console.log("Skills",list.length,"errors",entry.errors.length,"missing",missing.join(",")||"none");
    assert.equal(missing.length,0);
    assert.equal(paths.size,39);
    return paths.size+" personal";
  });
  await test("plugin/list + plugin/read",async()=>{
    const reply=await request("plugin/list",{cwds:[cwd],marketplaceKinds:["local"]});
    const store=reply.marketplaces.find(x=>x.name==="sol-personal");
    assert.ok(store,"Personal catalog missing, errors "+reply.marketplaceLoadErrors.length);
    const names=new Set(store.plugins.map(p=>p.name));
    const local=original.plugins.filter(p=>p.source.source==="local");
    const absent=original.plugins.filter(p=>!names.has(p.name));
    console.log("Catalog",names.size,"missing",absent.map(p=>p.name).join(",")||"none");
    const invalid=[];
    for(const p of local){
      try {
        const read=await request("plugin/read",{marketplacePath:store.path,pluginName:p.name});
        assert.equal(read.plugin.summary.name,p.name);
      } catch(error){if(!invalid.length)console.log("first error",error.message.slice(0,135));invalid.push(p.name)}
    }
    console.log("Local manifests read",local.length-invalid.length,"of",local.length);
    assert.equal(invalid.length,0,"Cannot read: "+invalid.join(","));
    assert.equal(absent.length,0);
    assert.ok(store.plugins.every(p=>!p.installed && !p.enabled));
    return names.size+" catalog, "+local.length+" local, none activated";
  });
  await test("skill scripts in a separate terminal HOME",async()=>{
    const terminalHome=path.join(tmp,"terminal");
    fs.mkdirSync(terminalHome);
    const scriptEnv={...env,HOME:terminalHome,PYTHONDONTWRITEBYTECODE:"1"};
    if(env.PREFIX)scriptEnv.PYTHONHOME=env.PREFIX;
    const options={cwd,env:scriptEnv,stdio:["ignore","pipe","pipe"]};
    execFileSync("bash",["-n",path.join(codex,"skills/playwright/scripts/playwright_cli.sh")],options);
    execFileSync("bash",["-c",'python3 "$CODEX_HOME/skills/jupyter-notebook/scripts/new_notebook.py" --kind tutorial --title "solnext mobile" --out mobile.ipynb'],options);
    const note=JSON.parse(fs.readFileSync(path.join(cwd,"mobile.ipynb"),"utf8"));
    assert.ok(note.cells[0].source.join("").includes("solnext mobile"));
    return "playwright shell syntax, Jupyter notebook created and title read";
  });
  await test("project/files + Git",async()=>{
    const name="smoke.txt", file=path.join(cwd,name), watchId="mobile-project";
    await request("fs/watch",{path:cwd,watchId});
    const value=Buffer.from("solnext 手机项目\n").toString("base64");
    await request("fs/writeFile",{path:file,dataBase64:value});
    const entry=await request("fs/readFile",{path:file});
    assert.equal(entry.dataBase64,value);
    const contents=await request("fs/readDirectory",{path:cwd});
    assert.ok(contents.entries.some(e=>e.isFile && e.fileName===name));
    assert.match(git(["status","--porcelain"]),/\?\? smoke\.txt/);
    for(let i=0;i<40 && !updates.some(x=>x.watchId===watchId && x.changedPaths.includes(file));i++)await new Promise(r=>setTimeout(r,100));
    await request("fs/unwatch",{watchId});
    assert.ok(updates.some(x=>x.watchId===watchId && x.changedPaths.includes(file)),"No change event for the file");
    return "write, read, list, status, watch and unwatch";
  });
} finally {
  if (child && child.exitCode==null) {
    const done=once(child,"exit");
    child.stdin.end();
    const timer=setTimeout(()=>child.kill(),1700);
    await done;
    clearTimeout(timer);
  }
  fs.rmSync(tmp,{recursive:true,force:true});
}
if(failed.length) process.exitCode=1;
