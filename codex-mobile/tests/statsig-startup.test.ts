// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { closeSync, openSync, readFileSync, readSync } from "node:fs";
import { join } from "node:path";
import { brotliDecompressSync, gunzipSync } from "node:zlib";
import { currentDesktop, desktopForPackage } from "../desktop-builds.mjs";
import { patchStatsigStartup } from "../renderer-patches.mjs";

const post = 'this._post({sdkKey:e,urlConfig:this._initializeUrlConfig,data:n,retries:2,isStatsigEncodable:!0,priority:r,_diagnosticsMarkers:s},a)';
const init = 'this._updateUserAsyncImpl(this._user,e,"initialize")';
const marker = '_markInitOverallStart:(e,t)=>{e.push(o({syncType:t},r,"overall"))}';
const options = '_getDataOptions(e,t){return this._usesDefaultDataAdapter?Object.assign(Object.assign({},e),{_diagnosticsMarkers:t}):e}';
const fixture = [init, marker, post, options].join("\n");

test("Statsig startup performs the original POST once and keeps later retries", () => {
  const patched = patchStatsigStartup(fixture);
  const call = Function("e", "n", "r", "s", "a", "return " + patched.split("\n")[2]);
  const dataOptions = Function("return ({" + patched.split("\n")[3] + "})._getDataOptions")();
  for (const builtin of [true, false]) for (const type of ["initialize", "update_user", "refresh_values", "other", undefined]) {
    const markers = type ? [{syncType: type}, {attempt: 1}] : undefined;
    const input = {priority: "low"};
    const output = dataOptions.call({_usesDefaultDataAdapter: builtin}, input, markers);
    const forwarded = builtin || type === "initialize" ? markers : undefined;
    expect(output._diagnosticsMarkers).toBe(forwarded);
    if (!builtin && type !== "initialize") expect(output).toBe(input);
    const payload = {hash: "djb2"};
    const calls: unknown[] = [];
    const client = {_initializeUrlConfig: "statsig", _post: (...args: unknown[]) => calls.push(args)};
    expect(call.call(client, "sdk", payload, output.priority, output._diagnosticsMarkers, 120)).toBe(1);
    expect(calls).toEqual([[{
      sdkKey: "sdk", urlConfig: "statsig", data: payload, retries: type === "initialize" ? 0 : 2,
      isStatsigEncodable: true, priority: "low", _diagnosticsMarkers: forwarded,
    }, 120]]);
  }
});

test("repacking is idempotent and rejects ambiguous or changed initialization", () => {
  const unrelated = 'this._post({urlConfig:this._loginUrlConfig,retries:2});this.post({data:d,retries:0,skipInitTracking:!0})';
  const patched = patchStatsigStartup(fixture);
  expect(patchStatsigStartup(patched)).toBe(patched);
  expect(patchStatsigStartup(fixture + unrelated)).toBe(patched + unrelated);
  for (const input of [post, fixture + post, fixture + options, fixture.replace(options, ""), patched + post, patched + patched, fixture.replace("syncType", "reason"),
    fixture.replace('e,"initialize"', 'e,"startup"'), fixture.replace("retries:2", "retries:3")]) {
    expect(() => patchStatsigStartup(input)).toThrow("Unexpected Statsig initialization");
  }
});

const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("packed SDK preserves its live-overlay policy and all other bytes", () => {
  const desktop = desktopForPackage(JSON.parse(readFileSync(join(runtime!, "scratch/asar/package.json"), "utf8")));
  if (desktop !== currentDesktop) return;
  const index = JSON.parse(readFileSync(join(runtime!, "web.index.json"), "utf8"));
  const [start, size, codec] = index["/assets/async/" + desktop.events];
  const fd = openSync(join(runtime!, "web.pack"), "r");
  const bytes = Buffer.alloc(size);
  try { expect(readSync(fd, bytes, 0, size, start)).toBe(size); }
  finally { closeSync(fd); }
  const source = (codec === 2 ? brotliDecompressSync(bytes) : codec === 1 ? gunzipSync(bytes) : bytes).toString();
  const patched = patchStatsigStartup(source);
  const policy = 'retries:"initialize"===s?.[0]?.syncType?0:2';
  const revert = (text: string) => text.replace(policy, "retries:2")
    .replace('this._usesDefaultDataAdapter||"initialize"===t?.[0]?.syncType?', "this._usesDefaultDataAdapter?");
  const original = revert(source);
  expect(original.includes(options)).toBe(true);
  expect(original.includes(post)).toBe(true);
  expect(patched.includes("_initializeUrlConfig,data:d,retries:0,isStatsigEncodable:!0,priority:a,skipInitTracking:!0")).toBe(true);
  expect(revert(patched) === original).toBe(true);
  expect(patchStatsigStartup(original) === patched).toBe(true);
  expect(patchStatsigStartup(patched) === patched).toBe(true);
});
