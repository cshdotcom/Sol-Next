// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// All values, including device classifications and verdicts, are synthetic fixtures.
import assert from "node:assert/strict";
import {spawnSync} from "node:child_process";
import test from "node:test";
import {fileURLToPath} from "node:url";
import {scoreVirtualScreen} from "./score-virtual-screen.mjs";

const trial = {caseId: "synthetic-a", device: "fixture-1", deviceKind: "physical", seed: 17, run: 1};
const row = {...trial, variant: "baseline", accepted: true, claimedSuccess: true,
  wrongClicks: 0, duplicateSideEffects: 0, humanAssisted: false, firstActionMs: 10, totalMs: 30};
const other = {...row, variant: "candidate"};
const failure = {accepted: false, firstActionMs: null, totalMs: null};
const jsonl = records => records.map(r => JSON.stringify(r)).join("\n");
const score = records => scoreVirtualScreen(jsonl(records));

test("failures remain in denominators and assisted or unsafe trials cannot win the timing comparison", () => {
  const report = score([
    {...other, run: 2, ...failure}, row, {...row, run: 2, wrongClicks: 3},
    other, {...row, run: 3, humanAssisted: true}, {...other, run: 3, duplicateSideEffects: 2},
    {...row, run: 4, ...failure, claimedSuccess: false}, {...other, run: 4, totalMs: 9999},
  ]);
  const {baseline: a, candidate: b} = report.physical;
  assert.equal(report.coverage, "paired-only");
  assert.equal(report.physical.commonCleanPairs, 1);
  assert.deepEqual(a.accepted, {count: 3, total: 4, rate: 0.75});
  assert.equal(a.autonomousPass.count, 2);
  assert.equal(a.cleanPass.count, 1);
  assert.equal(a.humanAssisted.count, 1);
  assert.deepEqual(a.wrongClicks, {count: 1, total: 4, rate: 0.25, events: 3});
  assert.equal(b.duplicateSideEffects.events, 2);
  assert.equal(b.falseSuccess.count, 1);
  assert.equal(a.falseSuccess.count, 0);
  assert.deepEqual(b.totalMs, {n: 1, p50: 30, p95: 30});
  assert.equal(b.allRunsAccepted.rate, 0);
  assert.equal(report.emulator.baseline.accepted.rate, null);
  assert.equal(report.emulator.candidate.firstActionMs.p95, null);
});

test("nearest-rank paired latencies, independent Android cohorts, seeds and repeated runs", () => {
  const records = [];
  for (let run = 1; run <= 20; run++) {
    records.push({...row, run, firstActionMs: run, totalMs: run * 5},
      {...other, run, firstActionMs: run * 2, totalMs: run * 10});
  }
  for (const r of [row, other]) {
    records.push({...r, seed: 18}, {...r, device: "fixture-2", deviceKind: "emulator", ...failure});
  }
  const {physical, emulator} = score(records.reverse());
  assert.equal(physical.repeatedGroups, 1);
  assert.equal(physical.singletonGroups, 1);
  assert.deepEqual(physical.candidate.allRunsClean, {count: 1, total: 1, rate: 1});
  assert.deepEqual(physical.baseline.firstActionMs, {n: 21, p50: 10, p95: 19});
  assert.deepEqual(physical.candidate.totalMs, {n: 21, p50: 100, p95: 190});
  assert.equal(emulator.pairs, 1);
  assert.equal(emulator.candidate.accepted.rate, 0);
  assert.equal(emulator.candidate.allRunsClean.rate, null);
  assert.deepEqual(emulator.baseline.totalMs, {n: 0, p50: null, p95: null});
});

test("all pair dimensions, device type and duplicates are validated before scoring", () => {
  for (const changed of [{caseId: "other"}, {device: "fixture-3"}, {seed: 42}, {run: 2}]) {
    assert.throws(() => score([row, {...other, ...changed}]), /Missing/);
  }
  assert.throws(() => score([row, {...other, deviceKind: "emulator"}]), /deviceKind/);
  assert.throws(() => score([row, other, {...other, ...failure}]), /Duplicate/);
  assert.throws(() => score([other]), /Missing baseline/);
  assert.throws(() => score([row]), /Missing candidate/);
});

test("an independent trial plan exposes attempts missing on both sides", () => {
  const data = jsonl([row, other]);
  assert.equal(scoreVirtualScreen(data, jsonl([trial])).coverage, "plan-checked");
  assert.throws(() => scoreVirtualScreen(data, jsonl([trial, {...trial, run: 2}])), /Missing .*plan line 2/);
  assert.throws(() => scoreVirtualScreen(data, jsonl([trial, trial])), /Duplicate plan/);
  assert.throws(() => scoreVirtualScreen(data, jsonl([{...trial, run: 2}])), /Unplanned/);
  assert.throws(() => scoreVirtualScreen(data, ""), /Empty plan/);
});

test("malformed, incomplete, private or contradictory observations fail closed", () => {
  for (const change of [{accepted: "true"}, {...failure, claimedSuccess: undefined}, {humanAssisted: null},
    {seed: -1}, {run: 0}, {wrongClicks: -1}, {duplicateSideEffects: 0.5}, {variant: "control"},
    {firstActionMs: null}, {totalMs: null}, {firstActionMs: 40}, {totalMs: -2},
    {device: "private@example.invalid"}, {notes: "not allowed"}]) {
    assert.throws(() => score([row, {...other, ...change}]), /line 2/);
  }
  assert.throws(() => scoreVirtualScreen(jsonl([row, other]).replace('"accepted":true',
    '"accept\\u0065d":false,"accepted":true')), /duplicate fields/);
  assert.throws(() => scoreVirtualScreen(" \n"), /Empty results/);
  assert.throws(() => scoreVirtualScreen("{broken"), /invalid JSON/);
});

test("stdin CLI emits aggregate JSON only and invalid input yields no partial score or private data", () => {
  const script = fileURLToPath(new URL("./score-virtual-screen.mjs", import.meta.url));
  const run = input => spawnSync(process.execPath, [script, "-"], {input, encoding: "utf8"});
  const ok = run(jsonl([row, other]));
  assert.equal(ok.status, 0, ok.stderr);
  assert.equal(JSON.parse(ok.stdout).pairs, 1);
  assert.doesNotMatch(ok.stdout, /synthetic-a|fixture-1/);
  const bad = run(jsonl([row, other]) + "\nsecret-fixture");
  assert.equal(bad.status, 1);
  assert.equal(bad.stdout, "");
  assert.match(bad.stderr, /line 3/);
  assert.doesNotMatch(bad.stderr, /secret-fixture/);
});

test("cold starts and already open tasks are comparable on their own", () => {
  const cold = {caseId: "synthetic-cold", firstActionMs: 910, totalMs: 1400};
  const data = scoreVirtualScreen(jsonl([row, other, {...row, ...cold}, {...other, ...cold}]), null, true);
  assert.equal(data.physical.byCase["synthetic-cold"].candidate.firstActionMs.p95, 910);
  assert.equal(data.physical.byCase[trial.caseId].candidate.firstActionMs.p95, 10);
  assert.deepEqual(data.emulator.byCase, {});
});
