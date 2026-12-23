import { afterEach, beforeEach, expect, test } from "bun:test";
import fs from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { mobileAppServerArgs, mobileConfig, seedMobileBrowserPreference } from "../codex-web/src/server/mobile-config";

let base: string, file: string, oldMobile: string | undefined, oldHome: string | undefined;
beforeEach(() => {
  oldMobile = process.env.SOL_MOBILE;
  oldHome = process.env.CODEX_HOME;
  base = fs.mkdtempSync(join(tmpdir(), "settings-config-"));
  process.env.SOL_MOBILE = "1";
  process.env.CODEX_HOME = base;
  file = join(base, "config.toml");
});
afterEach(() => {
  if (oldMobile === undefined) delete process.env.SOL_MOBILE; else process.env.SOL_MOBILE = oldMobile;
  if (oldHome === undefined) delete process.env.CODEX_HOME; else process.env.CODEX_HOME = oldHome;
  fs.rmSync(base, { recursive: true, force: true });
});
async function read() {
  const result = await mobileConfig({ action: "read" });
  if (!result.ok) throw Error(result.reason);
  return result.snapshot;
}
const write = (revision: string, text: string) => mobileConfig({ action: "write", revision, text });

test("first install and 1057 upgrade add only the missing browser preference, once", () => {
  const key = "open-link-in-target-preference";
  expect(seedMobileBrowserPreference()).toBe(true);
  expect(Bun.TOML.parse(fs.readFileSync(file, "utf8"))).toEqual({ desktop: { [key]: "in-app-browser" } });
  for (const text of [
    '# keep\n[desktop]\nlocaleOverride = "zh-CN"\nprojectlessWorkspaceRoot = "/work"\n[features]\nshell_tool = true\n',
    '[ "desktop" ] # keep\r\nzoom = 2\r\n',
    'desktop = { zoom = 2 }\n# keep\n',
    '# keep\ndesktop.zoom=2\n',
  ]) {
    fs.writeFileSync(file, text);
    const expected = Bun.TOML.parse(text) as any;
    expected.desktop[key] = "in-app-browser";
    expect(seedMobileBrowserPreference()).toBe(true);
    const result = fs.readFileSync(file, "utf8");
    expect(result).toContain("# keep");
    expect(Bun.TOML.parse(result)).toEqual(expected);
    expect(seedMobileBrowserPreference()).toBe(false);
    expect(fs.readFileSync(file, "utf8")).toBe(result);
    expect(fs.statSync(file).mode & 0o777).toBe(0o600);
  }
});

test("browser defaults never replace explicit values, invalid configs or links", () => {
  for (const text of [
    '[desktop]\nopen-link-in-target-preference = "external-browser"\n',
    'desktop."open-link-in-target-preference" = "custom-browser"\n',
    'desktop = { open-link-in-target-preference = false }\n',
    '[incomplete\n', 'desktop = "not a table"',
  ]) {
    fs.writeFileSync(file, text);
    expect(seedMobileBrowserPreference()).toBe(false);
    expect(fs.readFileSync(file, "utf8")).toBe(text);
  }
  const other = join(base, "unrelated");
  fs.unlinkSync(file);
  fs.writeFileSync(other, "x=1");
  fs.symlinkSync(other, file);
  expect(seedMobileBrowserPreference()).toBe(false);
  expect(fs.readFileSync(other, "utf8")).toBe("x=1");
  expect(fs.lstatSync(file).isSymbolicLink()).toBe(true);
});

test("saved permission, shell and project preferences take precedence over mobile defaults", async () => {
  const defaults = ['approval_policy="never"', 'sandbox_mode="danger-full-access"', 'features.shell_tool=true',
    'features.unified_exec=true', 'projects={ "/work" = { trust_level = "trusted" } }'];
  const fixed = ['model_provider="sol_proxy"', 'features.shell_snapshot=false',
    'shell_environment_policy.exclude=["SOL_RT_PROXY_TOKEN"]', 'sandbox_mode="read-only"'];
  const pairs = (entries: string[]) => entries.flatMap(entry => ["-c", entry]);
  const args = pairs([...defaults, ...fixed]);
  expect(mobileAppServerArgs(args)).toEqual(args);
  const text = 'approval_policy="on-request"\nsandbox_mode="read-only"\n[features]\nshell_tool=false\nunified_exec=false\n[projects."/work"]\ntrust_level="untrusted"\n';
  expect((await write((await read()).revision, text)).ok).toBe(true);
  expect(mobileAppServerArgs(args)).toEqual(pairs(fixed));
  expect((await read()).text).toBe(text);
  fs.writeFileSync(file, "default_permissions = \"review\"\n");
  expect(mobileAppServerArgs(args)).toEqual(pairs([...defaults.slice(2), ...fixed]));
  fs.writeFileSync(file, "[malformed");
  expect(mobileAppServerArgs(args)).toEqual(pairs([...defaults.slice(2,4), ...fixed]));
});

test("a saved reasoning level survives restart only on the compatible mobile route", () => {
  const catalog = join(base,"solnext-models.json");
  fs.writeFileSync(catalog,JSON.stringify({models:[{slug:"deepseek-flash",
    supported_reasoning_levels:[{effort:"low"},{effort:"medium"},{effort:"high"}]}]}));
  const fixed=["-c",'model="deepseek-flash"',"-c","model_catalog_json="+JSON.stringify(catalog)];
  const defaults=[...fixed,"-c",'model_reasoning_effort="low"'];
  for(const text of ['model="deepseek-flash"\nmodel_reasoning_effort="high"',
    'profile="work"\n[profiles.work]\nmodel_reasoning_effort="medium"']) {
    fs.writeFileSync(file,text);
    expect(mobileAppServerArgs(defaults)).toEqual(fixed);
    expect(fs.readFileSync(file,"utf8")).toBe(text);
  }
  for(const text of ['model="other"\nmodel_reasoning_effort="medium"', 'model_reasoning_effort="xhigh"',
    'model_reasoning_effort="none"', 'model="deepseek-flash"']) {
    fs.writeFileSync(file,text);
    expect(mobileAppServerArgs(defaults)).toEqual(defaults);
  }
  fs.writeFileSync(file,'model_reasoning_effort="high"');
  fs.unlinkSync(catalog);
  fs.symlinkSync(file,catalog);
  expect(mobileAppServerArgs(defaults)).toEqual(defaults);
});

test("opening or canceling creates nothing, saving preserves comments and private permissions", async () => {
  const start = await read();
  expect(start.text).toBe("");
  expect(fs.existsSync(file)).toBe(false);
  const text = '# 示例\n[desktop]\nlocaleOverride = "zh-CN"\n';
  expect((await write(start.revision, text)).ok).toBe(true);
  expect((await read()).text).toBe(text);
  expect(fs.statSync(file).mode & 0o777).toBe(0o600);
  expect(fs.readdirSync(base)).toEqual(["config.toml"]);
});

test("invalid TOML never replaces existing content or leaks parser input", async () => {
  fs.writeFileSync(file, "x=1\n");
  const start = await read();
  for (const text of ["x=1\nx=2", "x=['unfinished", "example = "]) {
    expect(await write(start.revision, text)).toEqual({ ok: false, reason: "invalid" });
  }
  expect(await write(start.revision, "#".repeat(512 * 1024 + 1))).toEqual({ ok: false, reason: "size" });
  expect(await read()).toEqual(start);
});

test("concurrent saves and external changes cannot silently overwrite newer content", async () => {
  const { revision } = await read();
  const results = await Promise.all([write(revision, "x=1"), write(revision, "x=2")]);
  expect(results.filter(result => result.ok)).toHaveLength(1);
  expect(results).toContainEqual({ ok: false, reason: "conflict" });
  const latest = await read();
  fs.writeFileSync(file, "x=3");
  expect(await write(latest.revision, "x=4")).toEqual({ ok: false, reason: "conflict" });
  expect((await read()).text).toBe("x=3");
  expect(fs.readdirSync(base)).toEqual(["config.toml"]);
});

test("reject paths, links, other accounts and desktop invocations", async () => {
  const { revision } = await read();
  const other = join(base, "unrelated");
  fs.writeFileSync(other, "x=0");
  expect((await mobileConfig({ action: "read", path: other })).ok).toBe(false);
  fs.symlinkSync(other, file);
  expect((await mobileConfig({ action: "read" })).ok).toBe(false);
  expect((await write(revision, "x=5")).ok).toBe(false);
  fs.unlinkSync(file);
  fs.linkSync(other, file);
  expect((await mobileConfig({ action: "read" })).ok).toBe(false);
  expect(fs.readFileSync(other, "utf8")).toBe("x=0");
  process.env.CODEX_HOME = join(base, "other-account");
  fs.mkdirSync(process.env.CODEX_HOME);
  expect(await write(revision, "x=6")).toEqual({ ok: false, reason: "conflict" });
  process.env.SOL_MOBILE = "0";
  expect((await mobileConfig({ action: "read" })).ok).toBe(false);
});
