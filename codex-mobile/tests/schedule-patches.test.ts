// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { currentDesktop, desktopForPackage } from "../desktop-builds.mjs";
import { localClockSource, mobileWakeSource, patchMobileSchedule, scheduleSource } from "../schedule-patches.mjs";

const storage = "early-bootstrap-53-c5c94f90bfb1877f.js";
const future = Date.UTC(2026, 11, 29, 7, 45);
const now = future - 600000;
const example = { id:"fixture",kind:"heartbeat",rrule:"FREQ=DAILY;BYHOUR=15;BYMINUTE=45",
  status:"ACTIVE",isRetainedLegacy:true,nextRunAt:future };

function localClock(mobile=true) {
  return Function("process","id","ic","nf","s",localClockSource+
    "\nreturn {mobileClockSubscribe,mobileClockPublish,mobileWallClock,mobilePendingTime}")
    ({env:{SOL_MOBILE:mobile?"1":"0"}},()=>300,(rule:string)=>rule.includes("INTERVAL")?60000:null,
      "fixture-salt",{createHash});
}

test("only the local mobile wall clock opts out of jitter",()=>{
  const {mobileWallClock: enabled}=localClock();
  expect(enabled(example)).toBe(true);
  expect(enabled({...example,kind:"cron"})).toBe(true);
  for (const overrides of [
    {isRetainedLegacy:false}, {remoteHost:{id:"server"}}, {accountId:"cloud"},
    {userId:"remote"}, {kind:"other"}, {rrule:"FREQ=MINUTELY;INTERVAL=5"},
  ]) expect(enabled({...example,...overrides})).toBe(false);
  expect(localClock(false).mobileWallClock(example)).toBe(false);
});

test("the old stored jitter must match exactly, never overwrite a retry or replay a completed run",()=>{
  const {mobilePendingTime: normalize}=localClock();
  const hash=createHash("sha256").update("fixture-salt:fixture:"+future).digest();
  const actual=future+((hash.readUInt32BE(0)%601)-300)*1000;
  expect(actual).not.toBe(future);
  expect(normalize(example,actual,future,null,now)).toBe(future);
  expect(normalize(example,actual+1000,future,null,now)).toBe(actual+1000);
  expect(normalize(example,actual,future,future,now)).toBe(actual);
  expect(normalize(example,actual,future,null,actual+1)).toBe(actual);
  expect(normalize(example,null,future,null,now)).toBeNull();
  expect(normalize(example,actual,null,null,now)).toBe(actual);
  expect(normalize({...example,remoteHost:{}},actual,future,null,now)).toBe(actual);
});

function fixture() {
  const {mobileClockSubscribe:subscribe,mobileClockPublish:send}=localClock();
  let t=now,busy=false,runnable=true,refreshes=0;
  const pending=new Map<object,{due:number,fn:()=>void}>();
  const ticks:number[]=[];
  const timeout=(fn:()=>void,wait:number)=>{
    const handle={};
    pending.set(handle,{due:t+wait,fn});
    return handle;
  };
  const wake=Function("Date","setTimeout","clearTimeout",mobileWakeSource+"\nreturn mobileScheduleWake")
    ({now:()=>t},timeout,(h:object)=>pending.delete(h));
  const stop=wake({subscribe,busy:()=>busy,runnable:()=>runnable,period:30000,tick:()=>ticks.push(t),
    refresh:()=>{refreshes++}});
  return {
    pending,stop,ticks,refreshes:()=>refreshes,
    publish:(delta:number,changed=false,extra={})=>send({...example,nextRunAt:t+delta,...extra},changed),
    busy:(v:boolean)=>busy=v,enabled:(v:boolean)=>runnable=v,
    advance(ms:number){
      const until=t+ms;
      while(pending.size) {
        const [h,{due,fn}]=[...pending.entries()].sort((a,b)=>a[1].due-b[1].due)[0];
        if(due>until)break;
        pending.delete(h);
        t=due;fn();
      }
      t=until;
    },
  };
}

test("one wake between ordinary scans, no idle loop and no second trigger",()=>{
  const f=fixture();
  f.publish(60000);f.publish(-1000);f.publish(1000,false,{remoteHost:{id:"not-local"}});
  expect(f.pending.size).toBe(0);
  f.publish(27000);f.publish(9000);f.publish(9000);f.publish(12000);
  expect(f.pending.size).toBe(1);
  f.advance(8999);expect(f.ticks).toHaveLength(0);
  f.advance(1);expect(f.ticks).toEqual([now+9000]);
  f.advance(30000);expect(f.ticks).toHaveLength(1);
  expect(f.refreshes()).toBe(0);
  expect(f.pending.size).toBe(0);
});

test("writes invalidate once per burst, reads only arm deadlines, paused tasks cannot wake",()=>{
  const f=fixture();
  f.publish(2000,true,{status:"PAUSED"});
  f.publish(2000,true,{status:"PAUSED"});
  f.advance(2100);
  expect(f.refreshes()).toBe(1);
  expect(f.ticks).toHaveLength(0);
  f.publish(2000,false);f.advance(4000);
  expect(f.refreshes()).toBe(1);
  expect(f.ticks).toHaveLength(1);
});

test("an in-flight scan, revoked capability and scheduler disposal still gate wakeups",()=>{
  const f=fixture();
  f.publish(1000);f.busy(true);f.advance(1000);
  expect(f.ticks).toHaveLength(0);
  f.busy(false);f.advance(250);expect(f.ticks).toHaveLength(1);
  f.publish(1000);f.enabled(false);f.advance(2000);expect(f.ticks).toHaveLength(1);
  f.enabled(true);f.publish(1000,true);f.stop();f.publish(1000,true);f.advance(30000);
  expect(f.refreshes()).toBe(0);expect(f.ticks).toHaveLength(1);
  expect(f.pending.size).toBe(0);
});

test("do not touch the prior desktop, and fail closed for unknown versions or changed chunks",()=>{
  expect(()=>patchMobileSchedule("/absent",{version:"26.1218.42203",build:"47485"})).not.toThrow();
  expect(()=>patchMobileSchedule("/absent",{version:"unknown",build:"49173"})).toThrow();
  expect(()=>scheduleSource("unsupported.js","")).toThrow();
  expect(()=>scheduleSource(storage,"fake")).toThrow();
});

const runtime=process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("pinned desktop schedule chunks survive rebuilds with the host guards intact",()=>{
  const dir=join(runtime!,"scratch/asar");
  const desktop=desktopForPackage(JSON.parse(readFileSync(join(dir,"package.json"),"utf8")));
  if(desktop!==currentDesktop)return;
  for(const name of [storage,desktop.bootstrap]) {
    const original=readFileSync(join(dir,".vite/build",name),"utf8");
    const patched=scheduleSource(name,original);
    expect(scheduleSource(name,patched)).toBe(patched);
    expect(()=>scheduleSource(name,patched+" ")).toThrow();
    expect(()=>Function("module","exports","require",patched)).not.toThrow();
    if(name===storage) {
      expect(patched).toContain("mobileClockPublish(c,false)");
      expect(patched).toContain("mobileChange:true");
      expect(()=>scheduleSource(name,patched.replace("mobileClockPublish(c,false),",""))).toThrow();
    }else{
      for(const marker of ["tickMs:b=3e4,maxPerTick:v=3","!A.has(e.id)","T.has(i)",
        "p.lastRunAt+6e4>k",'assertCurrent:()=>{if(P.signal.throwIfAborted()',
        'permissions:l.get(p)??null','notifyAutomationRunsUpdated()',
        'broadcastQueryCacheInvalidation(["vscode","list-automations"])',
        'P.signal.addEventListener("abort",stopMobileWake']) expect(patched.includes(marker),marker).toBe(true);
    }
  }
});
