// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Host-only adapters for the embedded 49173 build. Never patch the installed Mac app.
import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { currentDesktop } from "./desktop-builds.mjs";

const storageFile = "early-bootstrap-53-c5c94f90bfb1877f.js";
const digests = new Map([
  [storageFile, "beeb18d580bbd106f5a2e147a6073e52d6a861d748b0c0c0ad5590291053ff25"],
  [currentDesktop.bootstrap, "c786c8a82e7b57621398abdd2646e7182376106fb69703e063bf8c9ecbdcc05c"],
]);

// isRetainedLegacy identifies local TOML records. Habitat previews use
// persist:false and never opt in. A relative heartbeat keeps its own cadence.
// Keep the source stable for both Node packaging and Bun on-device repacks.
export const localClockSource = String.raw`
function mobileLocalTask(task) {
  return process.env.SOL_MOBILE === "1" && task?.isRetainedLegacy === true &&
    task.remoteHost == null && task.accountId == null && task.userId == null;
}
function mobileWallClock(task) {
  return mobileLocalTask(task) && (task.kind === "cron" ||
    (task.kind === "heartbeat" && ic(task.rrule) == null));
}
const mobileClockListeners = new Set();
function mobileClockSubscribe(fn) {
  mobileClockListeners.add(fn);
  return () => mobileClockListeners.delete(fn);
}
function mobileClockPublish(task, changed) {
  if (!mobileLocalTask(task)) return;
  const due = task.status === "ACTIVE" ? task.nextRunAt : null;
  for (const fn of mobileClockListeners) {
    try { fn(due, changed); } catch {}
  }
}
// Only migrate a still-pending timestamp if the old desktop calculation
// reproduces it exactly. Never revive completed one-shots or undo a retry.
function mobilePendingTime(task, actual, nominal, last, now) {
  if (actual === nominal || !Number.isFinite(actual) || !Number.isFinite(nominal) ||
      actual <= now || nominal <= now || (last != null && nominal <= last) ||
      !mobileWallClock(task)) return actual;
  const range = id(task.rrule);
  if (!range || Math.abs(actual - nominal) > range * 1000) return actual;
  try {
    const salt = nf || (0,o.readFileSync)((0,u.join)(nw(),nl),"utf8").trim();
    if (!salt) return actual;
    const hash = (0,s.createHash)("sha256").update(salt+":"+task.id+":"+nominal).digest();
    const offset = (hash.readUInt32BE(0) % (2*range+1) - range) * 1000;
    return nominal + offset === actual ? nominal : actual;
  } catch { return actual; }
}
`;

// The regular desktop scan remains the sole source of runnable tasks. Insert
// just one earlier wake when a known local deadline falls between scans.
// It calls the same guarded tick, never starts a turn or grants permissions.
export const mobileWakeSource = String.raw`
function mobileScheduleWake({ subscribe, runnable, busy, tick, period, refresh }) {
  let alarm, deadline = Infinity, repaint, disposed = false;
  function wake(){
    alarm = undefined;
    if (disposed || !runnable()) { deadline = Infinity; return; }
    const wait = deadline - Date.now();
    if (wait > 0 || busy()) {
      alarm = setTimeout(wake, wait > 0 ? Math.min(wait, period) : 250);
      alarm.unref?.();
      return;
    }
    deadline = Infinity;
    tick();
  }
  const remove = subscribe((due, changed) => {
    if (disposed) return;
    if (changed && !repaint) {
      repaint = setTimeout(() => {
        repaint = undefined;
        if (!disposed) {
          try { Promise.resolve(refresh()).catch(() => {}); } catch {}
        }
      }, 50);
      repaint.unref?.();
    }
    if (!runnable() || !Number.isFinite(due) || due >= deadline) return;
    const wait = due - Date.now();
    if (wait <= 0 || wait > period + 1000) return;
    clearTimeout(alarm);
    deadline = due;
    alarm = setTimeout(wake, wait);
    alarm.unref?.();
  });
  return () => {
    disposed = true;
    clearTimeout(alarm);
    clearTimeout(repaint);
    remove();
  };
}
`;

const storageEdits = [
  ["function nv(){return null!=process.versions.electron}",
   localClockSource + "function nv(){return null!=process.versions.electron}"],
  ["listAutomations:()=>i_,listDisabledLegacyHeartbeats:",
   "listAutomations:()=>i_,mobileClockSubscribe:()=>mobileClockSubscribe,listDisabledLegacyHeartbeats:"],
  // Keep the stock RRULE / timezone / DST calculation. Suppress only the
  // final random offset on a local wall-clock schedule.
  ["function il({automation:{id:e,kind:t,rrule:r},jitterSalt:n,now:i,afterNominalRunAt:a}){let l=io(",
   "function il({automation:mobileTask,jitterSalt:n,now:i,afterNominalRunAt:a}){let {id:e,kind:t,rrule:r}=mobileTask,l=io("],
  ["d=null==c?l:i+c,h=id(r),p=h>0?",
   "d=null==c?l:i+c,h=mobileWallClock(mobileTask)?0:id(r),p=h>0?"],
  ["null==nf&&id(e.automation.rrule)>0", "null==nf&&!mobileWallClock(e.automation)&&id(e.automation.rrule)>0"],
  ["ih({automation:{id:c,kind:e.kind,rrule:a},now:i})",
   "ih({automation:{id:c,kind:e.kind,rrule:a,isRetainedLegacy:u,remoteHost:e.remoteHost},now:i})"],
  ["ih({automation:{id:e.id,kind:e.kind,rrule:s},now:i})",
   "ih({automation:{id:e.id,kind:e.kind,rrule:s,isRetainedLegacy:r?.persist!==!1&&a.isRetainedLegacy,remoteHost:a.remoteHost},now:i})"],
  // Return the same paused state as the next list() call. The original update
  // result retained the previous deadline until another read normalized it.
  ["}):a,h=d?.nextRunAt??null,p=d?.nextRunNominalAt??null;if(\"ACTIVE\"===e.status",
   "}):\"PAUSED\"===e.status&&r?.persist!==!1&&mobileLocalTask(a)?null:a,h=d?.nextRunAt??null,p=d?.nextRunNominalAt??null;if(\"ACTIVE\"===e.status"],
  ["u=i?.lastRunAt??null;if(\"ACTIVE\"===e.status){if(!(",
   "u=i?.lastRunAt??null;if(\"ACTIVE\"===e.status){if(!s)o=mobilePendingTime(e,o,l,u,t);if(!("],
  // Reads arm the next deadline without re-invalidating the query. Only
  // completed writes produce a UI update, avoiding a refetch loop.
  ["&&await nT({automation:c}),c}catch(e){r.error=e",
   "&&await nT({automation:c}),mobileClockPublish(c,false),c}catch(e){r.error=e"],
  ["await nT({automation:_}),{..._,isRetainedLegacy:!0}",
   "await nT({automation:{..._,isRetainedLegacy:true},mobileChange:true}),{..._,isRetainedLegacy:!0}"],
  ["await nT({automation:f}),{...f,isRetainedLegacy:!0}",
   "await nT({automation:{...f,isRetainedLegacy:true},mobileChange:true}),{...f,isRetainedLegacy:!0}"],
  ["a.nextRunNominalAt,lastRunAt:i}}),!0}async function iw(",
   "a.nextRunNominalAt,lastRunAt:i},mobileChange:true}),!0}async function iw("],
  ["nextRunNominalAt:void 0===r?i.nextRunNominalAt:r}}),!0}function iR(",
   "nextRunNominalAt:void 0===r?i.nextRunNominalAt:r},mobileChange:true}),!0}function iR("],
  ["return await r?.tx(t=>nA(t,e))??!1",
   "let ok=await r?.tx(t=>nA(t,e))??!1;return ok&&e.mobileChange&&mobileClockPublish(e.automation,true),ok"],
];
const hostEdits = [
  ["let tz=function({appVersion:e,customInstructions:t,statsig:r,appServerConnectionRegistry:n",
   mobileWakeSource + "let tz=function({appVersion:e,customInstructions:t,statsig:r,appServerConnectionRegistry:n"],
  ["};return{getRestartBlockers:()=>[...C?[\"automation.tick\"]",
   `};
if(process.env.SOL_MOBILE==="1"){
  const stopMobileWake=mobileScheduleWake({
    subscribe:uk._.automations.mobileClockSubscribe,
    runnable:()=>k==="started"&&x&&!P.signal.aborted,
    busy:()=>C,tick:D,period:b,
    refresh:()=>{
      n.getConnection(c.hostConfig.id).notifyAutomationRunsUpdated();
      return Promise.all([te.broadcastQueryCacheInvalidation(["vscode","list-automations"]),
        te.broadcastQueryCacheInvalidation(["vscode","inbox-items"])]);
    }
  });
  P.signal.addEventListener("abort",stopMobileWake,{once:true});
}
return{getRestartBlockers:()=>[...C?["automation.tick"]`],
];

function replaceOnce(text, before, after) {
  const pos = text.indexOf(before);
  if (pos === -1 || text.indexOf(before, pos + before.length) !== -1)
    throw Error("Unexpected desktop schedule marker: "+before.slice(0,60));
  return text.slice(0,pos)+after+text.slice(pos+before.length);
}
export function scheduleSource(file, source) {
  const digest = digests.get(file);
  if (!digest) throw Error("Unexpected desktop schedule file");
  const edits = file === storageFile ? storageEdits : hostEdits;
  const hash = s => createHash("sha256").update(s).digest("hex");
  const original = hash(source)===digest ? source :
    edits.reduceRight((s,[before,after])=>replaceOnce(s,after,before),source);
  if (hash(original)!==digest) throw Error("Unexpected desktop schedule source");
  const patched = edits.reduce((s,[before,after])=>replaceOnce(s,before,after),original);
  if (source!==original && source!==patched) throw Error("Partial desktop schedule patch");
  return patched;
}

export function patchMobileSchedule(runtime, desktop) {
  if (desktop?.build === "47485" && desktop.version === "26.1218.42203") return;
  if (desktop?.build !== currentDesktop.build || desktop.version !== currentDesktop.version)
    throw Error("Unsupported desktop scheduling version");
  const updates = [];
  for (const name of digests.keys()) {
    const file = path.join(runtime, "scratch/asar/.vite/build", name);
    const source = fs.readFileSync(file, "utf8");
    const patched = scheduleSource(name, source);
    if (patched !== source) updates.push([file, patched]);
  }
  for (const [file, text] of updates) fs.writeFileSync(file, text);
}
