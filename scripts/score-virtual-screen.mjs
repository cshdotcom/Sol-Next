#!/usr/bin/env node
// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Offline scoring only. Acceptance and incident annotations come from the evaluator.
import {readFileSync} from "node:fs";
import {pathToFileURL} from "node:url";
import {parseArgs} from "node:util";

const variants = ["baseline", "candidate"];
const kinds = ["physical", "emulator"];
const identity = ["caseId", "device", "deviceKind", "seed", "run"];
const flags = ["accepted", "claimedSuccess", "humanAssisted"];
const incidents = ["wrongClicks", "duplicateSideEffects"];
const timings = ["firstActionMs", "totalMs"];
const autonomous = r => r.accepted && !r.humanAssisted;
const clean = r => autonomous(r) && incidents.every(k => r[k] === 0);
const integer = n => Number.isSafeInteger(n) && n >= 0;
const groupKey = r => JSON.stringify([r.caseId, r.device, r.seed]);

function* rows(text, plan, devices) {
  const fields = plan ? identity : [...identity, "variant", ...flags, ...incidents, ...timings];
  let line = 0;
  for (const raw of text.split(/\r?\n/)) {
    line++;
    if (!raw.trim()) continue;
    function check(ok, reason) {
      if (!ok) throw Error((plan ? "plan" : "results") + " line " + line + " — " + reason);
    }
    let r;
    try { r = JSON.parse(raw); } catch { check(false, "invalid JSON"); }
    check(r && typeof r === "object" && !Array.isArray(r), "expected an object");
    for (const k of fields) check(Object.hasOwn(r, k), "missing " + k);
    // All fields must be scalars. Also reject duplicate keys before they can hide a failure.
    check(Object.keys(r).length === fields.length &&
      raw.match(/"(?:[^"\\]|\\.)*"\s*:/g)?.length === fields.length, "unknown or duplicate fields");
    for (const k of ["caseId", "device"]) {
      check(typeof r[k] === "string" && /^[A-Za-z0-9_-]{1,80}$/.test(r[k]), "expected anonymous " + k);
    }
    check(integer(r.seed) && integer(r.run) && r.run >= 1, "invalid seed or run");
    check(kinds.includes(r.deviceKind) && (!devices.has(r.device) || devices.get(r.device) === r.deviceKind),
      "invalid or inconsistent deviceKind");
    devices.set(r.device, r.deviceKind);
    if (!plan) {
      check(variants.includes(r.variant), "invalid variant");
      for (const k of flags) check(typeof r[k] === "boolean", "invalid " + k);
      for (const k of incidents) check(integer(r[k]), "invalid " + k);
      for (const k of timings) {
        check((!r.accepted && r[k] === null) || (Number.isFinite(r[k]) && r[k] >= 0), "invalid " + k);
      }
      check(r.totalMs === null || r.firstActionMs === null || r.firstActionMs <= r.totalMs, "reversed timings");
    }
    yield {r, line, key: JSON.stringify([r.caseId, r.device, r.seed, r.run])};
  }
}

function rate(items, predicate) {
  const count = items.filter(predicate).length;
  return {count, total: items.length, rate: items.length ? count / items.length : null};
}

function latency(values) {
  values.sort((a, b) => a - b);
  const percentile = p => values[Math.ceil(p * values.length) - 1] ?? null;
  return {n: values.length, p50: percentile(0.50), p95: percentile(0.95)};
}

function report(pairs) {
  const common = pairs.filter(p => variants.every(v => clean(p[v])));
  const groups = new Map();
  for (const p of pairs) {
    const key = groupKey(p.baseline);
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(p);
  }
  const repeated = [...groups.values()].filter(g => g.length >= 2);
  const out = {pairs: pairs.length, commonCleanPairs: common.length,
    repeatedGroups: repeated.length, singletonGroups: groups.size - repeated.length};
  for (const v of variants) {
    const all = pairs.map(p => p[v]);
    const events = key => ({...rate(all, r => r[key] > 0), events: all.reduce((n, r) => n + r[key], 0)});
    out[v] = {
      accepted: rate(all, r => r.accepted), autonomousPass: rate(all, autonomous), cleanPass: rate(all, clean),
      wrongClicks: events("wrongClicks"), duplicateSideEffects: events("duplicateSideEffects"),
      humanAssisted: rate(all, r => r.humanAssisted), falseSuccess: rate(all, r => r.claimedSuccess && !r.accepted),
      allRunsAccepted: rate(repeated, group => group.every(p => p[v].accepted)),
      allRunsClean: rate(repeated, group => group.every(p => clean(p[v]))),
      firstActionMs: latency(common.map(p => p[v].firstActionMs)),
      totalMs: latency(common.map(p => p[v].totalMs)),
    };
  }
  return out;
}

export function scoreVirtualScreen(results, plan = null, byCaseEnabled = false) {
  const devices = new Map(), pairs = new Map();
  if (plan !== null) {
    for (const {line, key} of rows(plan, true, devices)) {
      if (pairs.has(key)) throw Error("Duplicate plan entry at line " + line);
      pairs.set(key, {source: "plan line " + line});
    }
    if (!pairs.size) throw Error("Empty plan");
  }
  for (const {r, line, key} of rows(results, false, devices)) {
    if (!pairs.has(key)) {
      if (plan !== null) throw Error("Unplanned result at line " + line);
      pairs.set(key, {source: "results line " + line});
    }
    const pair = pairs.get(key);
    if (pair[r.variant]) throw Error("Duplicate variant at results line " + line);
    pair[r.variant] = r;
  }
  if (!pairs.size) throw Error("Empty results");
  for (const p of pairs.values()) {
    for (const v of variants) if (!p[v]) throw Error("Missing " + v + " for " + p.source);
  }
  const out = {coverage: plan === null ? "paired-only" : "plan-checked", pairs: pairs.size};
  for (const kind of kinds) {
    const group = [...pairs.values()].filter(p => p.baseline.deviceKind === kind);
    if (!byCaseEnabled) { out[kind] = report(group); continue; }
    const byCase = new Map();
    for (const p of group) {
      const id = p.baseline.caseId;
      if (!byCase.has(id)) byCase.set(id, []);
      byCase.get(id).push(p);
    }
    // Keep cold starts, no-action answers and long-running checks separable.
    out[kind] = {...report(group), byCase: Object.fromEntries(
      [...byCase].map(([id, samples]) => [id, report(samples)]))};
  }
  return out;
}

const help = [
  "node scripts/score-virtual-screen.mjs [results.jsonl|-] [--plan plan.jsonl] [--by-case]",
  "Each planned Android trial has caseId and device (anonymous ASCII letters/digits/_/-),",
  "deviceKind (physical or emulator), seed (integer >= 0) and run (integer >= 1).",
  "Results require both baseline and candidate rows per trial. Each adds variant,",
  "accepted (independent check), claimedSuccess, humanAssisted (booleans), wrongClicks,",
  "duplicateSideEffects (counts), firstActionMs and totalMs (null only on failed trials).",
  "Without --plan trials omitted by both variants cannot be detected.",
  "Use --by-case to include anonymous case IDs and per-case metrics in local reports.",
  "Rates are fractions. Repeats group by caseId, device and seed. Clean runs pass unaided",
  "with no incidents. Nearest-rank timings use only pairs with two clean runs.",
].join("\n");

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const {values, positionals} = parseArgs({allowPositionals: true, options: {
      plan: {type: "string"}, "by-case": {type: "boolean"}, help: {type: "boolean", short: "h"},
    }});
    if (positionals.length > 1) throw Error(help);
    if (values.help) console.log(help);
    else {
      const [path = "-"] = positionals;
      const read = file => {
        try { return readFileSync(file, "utf8"); } catch { throw Error("Cannot read local input"); }
      };
      const plan = values.plan === undefined ? null : read(values.plan);
      console.log(JSON.stringify(scoreVirtualScreen(read(path === "-" ? 0 : path), plan, values["by-case"]), null, 2));
    }
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
