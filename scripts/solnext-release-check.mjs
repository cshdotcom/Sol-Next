#!/usr/bin/env node
// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Public release check. No code from the supplied APKs is executed.
import {spawn, spawnSync} from "node:child_process";
import {existsSync, readFileSync, readdirSync, realpathSync, statSync} from "node:fs";
import {homedir} from "node:os";
import {dirname, join, resolve} from "node:path";
import {fileURLToPath} from "node:url";
import {parseArgs} from "node:util";

const scripts = dirname(fileURLToPath(import.meta.url));
const root = dirname(scripts);
const github = "https://github.com/chongyangzhang92-hub/codex-go/releases";
const legacyGithub = "https://github.com/chongyangzhang92-hub/Sol-Next/releases";
const cdn = "https://dl.solnext.app/";
const publicPackage = "ai.sol.next";
// Public certificate fingerprints from docs/guides/INSTALL_WITH_AGENT.md.
// Never trust a certificate supplied solely by the input APKs or their metadata.
const signers = [
  [29, 32, "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478"],
  [33, null, "0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4"],
];
const abis = {arm64: ["arm64-v8a"], universal: ["arm64-v8a", "x86_64"]};
const machine = {"arm64-v8a": 183, "x86_64": 62};
const env = {...process.env, LC_ALL: "C"};
for (const key of ["UNZIP", "UNZIPOPT", "ZIPINFO", "ZIPINFOOPT", "TAR_OPTIONS"]) delete env[key];

function check(ok, reason) {
  if (!ok) throw Error(reason);
}

function run(binary, args, reason) {
  const result = spawnSync(binary, args, {env, encoding: "utf8", maxBuffer: 16 * 1024 * 1024});
  check(result.status === 0, reason);
  return result.stdout;
}

function buildTools(path) {
  const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
  const roots = sdk ? [sdk] : [join(homedir(), "Library/Android/sdk"), join(homedir(), "Android/Sdk")];
  const candidates = path ? [resolve(path)] : roots.flatMap(base => {
    const dir = join(base, "build-tools");
    return existsSync(dir) ? readdirSync(dir).filter(v => /^\d+\.\d+\.\d+$/.test(v))
      .sort((a,b) => b.localeCompare(a, "en", {numeric:true})).map(v => join(dir, v)) : [];
  });
  const tools = candidates.find(dir => ["aapt", "apksigner"].every(name => existsSync(join(dir, name))));
  check(tools, "Missing Android SDK aapt/apksigner. Specify --build-tools.");
  return tools;
}

export function inspectApk(tools, role, apk) {
  check(statSync(apk).isFile(), role + ": missing APK");
  const aapt = join(tools, "aapt");
  const badging = run(aapt, ["dump", "badging", apk], role + ": cannot parse APK");
  const pkg = badging.match(/^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'(.*)$/m);
  check(pkg && pkg[1] === publicPackage && !pkg[4].includes("split="),
    role + ": expected standalone ai.sol.next release, no private/dev/lab packages");
  const xml = run(aapt, ["dump", "xmltree", apk, "AndroidManifest.xml"], role + ": invalid manifest");
  check(!badging.includes("application-debuggable") && !xml.includes("E: instrumentation ") &&
    !/android:(?:debuggable|testOnly)\(.*?\)=(?!\(type 0x12\)0x0+$)/m.test(xml), role + ": debug/test APK");
  const abiLine = badging.match(/^native-code: (.*)$/m);
  check(abiLine, role + ": missing native code");
  const architectures = Array.from(abiLine[1].matchAll(/'([^']+)'/g), m => m[1]).sort();
  check(architectures.length && architectures.every(x => abis.universal.includes(x)),
    role + ": unsupported or dropped ABI");
  if (role !== "previous") {
    check(architectures.join() === abis[role].join(), role + ": requires " + abis[role].join());
    check(badging.includes("sdkVersion:'29'") && badging.includes("android.permission.REQUEST_INSTALL_PACKAGES")
      && xml.includes('"ai.sol.next.updatefiles"'), role + ": missing Android 10 support or OTA installer");
    check(!/debug|private|aurora|alpha|beta|dev|test|snapshot/i.test(pkg[3]), role + ": non-production version name");
  }
  return {code: Number(pkg[2]), version: pkg[3]};
}

// Build Tools 34 often prints *both* SDK ranges even when verifying SDK 33+
// alone. Validate each reported range, not just the first matching digest.
export function checkSignerReport(out, role, low) {
  const lines = out.split(/\r?\n/).filter(line => /^Signer .*certificate SHA-256 digest:/i.test(line));
  const error = role + ": untrusted signer for SDK " + low + "+";
  const single = lines[0]?.match(/^Signer #1 certificate SHA-256 digest: ([a-f0-9]{64})$/i);
  if (single) {
    check(lines.length === 1 && single[1].toLowerCase() === signers.find(s => s[0] === low)?.[2], error);
    return;
  }
  const seen = new Set();
  for (const line of lines) {
    const range = line.match(/^Signer \(minSdkVersion=(\d+), maxSdkVersion=(\d+)\) certificate SHA-256 digest: ([a-f0-9]{64})$/i);
    check(range, error);
    const min = Number(range[1]), max = Number(range[2]);
    const signer = signers.find(([from, to]) => (from === min || (from === 29 && min > 0 && min < 29)) &&
      max === (to ?? 2147483647));
    check(signer && !seen.has(signer[0]) && signer[2] === range[3].toLowerCase(), error);
    seen.add(signer[0]);
  }
  check(seen.has(low), error);
}

export function checkLineage(out, role) {
  const chain = out.split(/\r?\n/).filter(line => /^Signer .*in lineage certificate SHA-256 digest:/i.test(line));
  const grants = Array.from(out.matchAll(/^Has installed data capability\s*:\s*(true|false)$/gm), m => m[1]);
  check(chain.length === signers.length && chain.every((line, index) =>
    line.toLowerCase() === "signer #" + (index + 1) + " in lineage certificate sha-256 digest: " + signers[index][2]) &&
    grants.length === signers.length && grants[0] === "true", role + ": invalid signing lineage or data migration");
}

export function verifySigners(tools, role, apk) {
  for (const [low, high] of signers) {
    const args = ["verify", "--print-certs", "--min-sdk-version", String(low)];
    if (high) args.push("--max-sdk-version", String(high));
    const out = run(join(tools, "apksigner"), [...args, "--in", apk],
      role + ": apksigner failed on SDK " + low + "+ (check signing and JAVA_HOME)");
    checkSignerReport(out, role, low);
  }
  checkLineage(run(join(tools, "apksigner"), ["lineage", "--in", apk, "--print-certs", "-v"],
    role + ": unable to read signing lineage"), role);
}

// Consume stdout to EOF so unzip checks each entry's CRC. Keep only the ELF header.
async function checkElf(apk, abi, name) {
  const path = "lib/" + abi + "/libsol_" + name + ".so";
  const proc = spawn("unzip", ["-p", apk, path], {env, stdio: ["ignore", "pipe", "ignore"]});
  const done = new Promise(resolve => {
    proc.once("error", () => resolve(false));
    proc.once("close", code => resolve(code === 0));
  });
  const header = Buffer.alloc(64);
  let offset = 0;
  for await (const bytes of proc.stdout) if (offset < 64) offset += bytes.copy(header, offset);
  check(await done && offset === 64 && header.toString("hex", 0, 7) === "7f454c46020101" &&
    header.readUInt16LE(18) === machine[abi], "Missing or invalid ELF: " + path);
}

async function mobileResources(role, apk) {
  const list = run("unzip", ["-l", apk], role + ": cannot list APK");
  const entries = new Map(Array.from(list.matchAll(/^\s*(\d+)\s+\S+\s+\S+\s+(\S+)$/gm), m => [m[2], Number(m[1])]));
  for (const name of ["solnext-models/cc-switch-presets.json", "solnext-models/models.json",
    "solnext-models/prompt.md", "solnext-models/cc-switch-LICENSE.txt", "ppocr6/det.onnx", "ppocr6/rec.onnx",
    "termux/python312_stdlib.tar", "termux/python312_ensurepip.tar", "codex-mobile/desktop.sha256"]) {
    check(entries.get("assets/" + name) > 0, role + ": missing " + name);
  }
  check(!entries.has("assets/sol-models.properties"), role + ": private distribution settings included");
  for (const abi of abis[role]) {
    for (const name of ["kernel", "agent_rt", "t_bash", "t_bun", "t_python3", "t_git"]) await checkElf(apk, abi, name);
  }
  const report = run(process.execPath, [join(scripts, "solnext-verify-apk.mjs"), apk],
    role + ": source/CLI/desktop verification failed. Run scripts/solnext-verify-apk.mjs for details.");
  check(/^Verified CLI model assets [a-f0-9]{40}$/m.test(report), role + ": model assets do not match the bundled CLI");
  const desktop = report.match(/^Verified desktop payload ([a-f0-9]{64})$/m)?.[1];
  const digest = report.match(/^APK SHA-256 ([a-f0-9]{64})$/m)?.[1];
  check(desktop && digest, role + ": missing verified hashes");
  // Pass the path positionally, never as shell source. bsdtar lists the nested ZIP without extracting to disk.
  // Drain the ZIP central directory after bsdtar stops, so unzip checks the full payload without SIGPIPE.
  const inner = run("bash", ["-o", "pipefail", "-c",
    'unzip -p "$1" assets/codex-mobile/desktop.zip | { bsdtar -tvf - && cat >/dev/null; }', "check", apk],
    role + ": cannot inspect mobile payload (requires bsdtar)");
  const files = Array.from(inner.matchAll(/^-\S+\s+\d+\s+\S+\s+\S+\s+[1-9]\d*\s+\S+\s+\S+\s+\S+\s+(.+)$/gm),
    m => m[1]);
  for (const name of ["web.pack", "web.index.json", "boot.cjs", "access.cjs", "pty.cjs", "sqlite.cjs",
    "src/server/mobile-transport.ts", "src/server/main.ts", "skills.sha256"]) {
    check(files.includes(name), role + ": missing desktop file " + name);
  }
  for (const prefix of ["skills/", "marketplace/plugins/", "node_modules/"]) {
    check(files.some(name => name.startsWith(prefix)), role + ": missing desktop " + prefix);
  }
  return {desktop, digest};
}

// JSON.parse otherwise accepts conflicting duplicate keys in signed-asset metadata.
export function parseMetadata(raw, role = "candidate") {
  const data = JSON.parse(raw);
  const stack = [];
  for (const [part] of raw.matchAll(/"(?:\\.|[^"\\])*"\s*:?|[{}]/g)) {
    if (part === "{") stack.push(new Set());
    else if (part === "}") stack.pop();
    else if (part.endsWith(":")) {
      const key = JSON.parse(part.slice(0,-1));
      check(!stack.at(-1).has(key), "Duplicate JSON field");
      stack.at(-1).add(key);
    }
  }
  // Historical manifests omitted packageName. Never infer it for a new release.
  check(data && typeof data === "object" && !Array.isArray(data) &&
    (data.packageName === publicPackage || (role === "previous" && !Object.hasOwn(data, "packageName"))),
    role + ": expected OTA packageName " + publicPackage);
  return data;
}

function validDigest(value) {
  return typeof value === "string" && /^[a-f0-9]{64}$/.test(value);
}

function checkSum(sums, name, digest, optional = false) {
  const records = sums.map(line => line.trim().split(/\s+\*?/)).filter(line => line[1] === name);
  if (optional && records.length === 0) return;
  check(records.length === 1 && records[0].length === 2 && records[0][0] === digest,
    name + ": missing, duplicate or incorrect SHA256SUMS.txt entry");
}

function checkTransfers(data, sums, previous) {
  const {versionCode: code, patchV1: patches, legacyUpdater: helper} = data;
  function checkFile(file, name, limit) {
    check(file?.name === name && Number.isSafeInteger(file.size) && file.size > 0 &&
      file.size <= limit && validDigest(file.sha256), "Invalid OTA file " + name);
  }
  if (patches !== undefined) {
    check(Array.isArray(patches?.from) && patches.from.length <= 128, "Invalid patch list");
    const {index, from} = patches;
    checkFile(index, "arm64-" + code + ".sidx", 16 * 1024 * 1024);
    checkSum(sums, index.name, index.sha256);
    const bases = new Set();
    for (const patch of from) {
      const base = patch?.versionCode;
      check(Number.isSafeInteger(base) && base > 0 && base < code && !bases.has(base) &&
        validDigest(patch.baseSha256) && patch.baseSha256 !== data.arm64Sha256 &&
        (!previous.has(base) || previous.get(base) === patch.baseSha256), "Invalid or duplicate patch base");
      bases.add(base);
      checkFile(patch, "arm64-" + base + "-" + code + ".snd.gz", data.arm64SizeBytes - 1);
      checkSum(sums, patch.name, patch.sha256);
    }
  }
  // A legacy helper is a different application. Never accept it as a release APK.
  if (helper !== undefined) {
    const match = typeof helper?.name === "string" && helper.name.match(/^solnext-updater-([1-9]\d*)\.apk$/);
    check(match && Number(match[1]) <= code && helper.url === cdn + "fast/" + helper.name,
      "Invalid legacy updater name or URL");
    checkFile(helper, helper.name, 2147483647);
    // Historic helpers have their own checksum on /fast/ and may predate this release's sums.
    checkSum(sums, helper.name, helper.sha256, true);
  }
}

export function checkMetadata(data, sums, {code, version}, dual = false, previous = new Map()) {
  check(data.packageName === publicPackage && Number.isSafeInteger(code) && code > 0 &&
    typeof version === "string" && /^\d+\.\d+\.\d+$/.test(version), "Invalid release identity");
  const tag = "v" + version + "-build." + code;
  const repo = dual && data.releasePageUrl === legacyGithub + "/tag/" + tag ? legacyGithub : github;
  const page = repo + "/tag/" + tag;
  check(data.versionName === version && data.versionCode === code && data.version_code === code &&
    data.tag === tag && data.tag_name === tag, "OTA version/tag differs from APK");
  check(data.draft === false && data.prerelease === false && data.html_url === page && data.releasePageUrl === page,
    "Invalid GitHub release page or status");
  const roles = dual ? ["arm64", "universal"] : ["arm64"];
  check(!Object.keys(data).some(k => (!dual && /^universal/i.test(k)) ||
    (/url$/i.test(k) && !["html_url", "releasePageUrl"].includes(k) &&
      !roles.some(role => k === role + "Url" || k === role + "GithubUrl"))),
    "Unverified extra APK route in metadata");
  const urls = dual ? roles.flatMap(k => [data[k + "Url"], data[k + "GithubUrl"]]) : [];
  check(data.mirrors === undefined || (Array.isArray(data.mirrors) && data.mirrors.every(u => urls.includes(u))),
    "Unverified additional mirror");
  check(Array.isArray(data.assets), "Missing release assets");
  const assets = dual ? data.assets.filter(a => /\.apk$/i.test(a.name)) : data.assets;
  check(assets.length === roles.length, "Expected exactly " + roles.join(" and ") + " APK assets");
  for (const role of roles) {
    const name = "Sol-Next-" + tag + "-" + role + ".apk";
    const url = repo + "/download/" + tag + "/" + name;
    const direct = cdn + "v" + version + "/" + name;
    const source = data[role + "Url"];
    check((source === direct || (dual && source === cdn + tag + "/" + name)) && data[role + "GithubUrl"] === url,
      role + ": invalid CDN or GitHub URL");
    const asset = assets.find(a => a.name === name);
    check(asset && asset.browser_download_url === (dual ? url : direct) && asset.state === "uploaded" &&
      asset.content_type === "application/vnd.android.package-archive", role + ": invalid GitHub asset metadata");
    check(Number.isSafeInteger(asset.size) && asset.size >= 1000000 && asset.size <= 2147483647 &&
      asset.size === data[role + "SizeBytes"], role + ": signed APK size mismatch");
    const digest = data[role + "Sha256"];
    check(validDigest(digest) && digest === asset.sha256 && asset.digest === "sha256:" + digest,
      role + ": signed APK SHA-256 mismatch");
    checkSum(sums, name, digest);
  }
  if (!dual) check(data.patchV1 && data.legacyUpdater, "Missing public patch or legacy updater metadata");
  checkTransfers(data, sums, previous);
}

async function checkApks(data, apks) {
  const desktops = new Set();
  for (const [role, apk] of Object.entries(apks)) {
    const name = "Sol-Next-" + data.tag + "-" + role + ".apk";
    check(apk.endsWith("/" + name), role + ": use the published filename " + name);
    check(statSync(apk).size === data[role + "SizeBytes"], role + ": signed APK size mismatch");
    const {desktop, digest} = await mobileResources(role, apk);
    check(digest === data[role + "Sha256"], role + ": signed APK SHA-256 mismatch");
    desktops.add(desktop);
  }
  check(desktops.size === 1, "Different mobile desktop payloads in arm64 and universal");
}

async function main() {
  const file = {type: "string"};
  const {values: args} = parseArgs({options: {
    previous: {...file, multiple:true}, "previous-metadata": {...file, multiple:true},
    arm64:file, universal:file, metadata:file, checksums:file,
    "build-tools":file, help:{type:"boolean", short:"h"},
  }});
  const usage = "node scripts/solnext-release-check.mjs --previous previous.apk --arm64 FILE [--universal FILE] " +
    "[--metadata latest.json] [--previous-metadata old.json] [--checksums SHA256SUMS.txt] [--build-tools DIR]";
  if (args.help) return console.log(usage);
  check(args.previous?.length && args.arm64, usage);
  const tools = buildTools(args["build-tools"]);
  const apks = {arm64: resolve(args.arm64)};
  if (args.universal) apks.universal = resolve(args.universal);
  const [arm, all] = Object.entries(apks).map(([role, apk]) => inspectApk(tools, role, apk));
  check(!all || (arm.code === all.code && arm.version === all.version), "Release APK versions differ");
  const data = parseMetadata(readFileSync(args.metadata || join(root,"docs/ota/latest.json"), "utf8"));
  const previousCodes = new Set();
  for (const old of args.previous) {
    const {code} = inspectApk(tools, "previous", resolve(old));
    check(arm.code > code, "versionCode must increase over every previous build");
    previousCodes.add(code);
    verifySigners(tools, "previous", resolve(old));
  }
  const previousHashes = new Map();
  for (const file of args["previous-metadata"] ?? []) {
    const previous = parseMetadata(readFileSync(file, "utf8"), "previous");
    const code = previous.versionCode ?? previous.version_code;
    check(previousCodes.has(code), "No matching previous APK versionCode");
    if (previous.arm64Sha256 !== undefined) {
      check(validDigest(previous.arm64Sha256) && (!previousHashes.has(code) ||
        previousHashes.get(code) === previous.arm64Sha256), "Invalid previous ARM64 SHA-256");
      previousHashes.set(code, previous.arm64Sha256);
    }
  }
  for (const [role, apk] of Object.entries(apks)) verifySigners(tools, role, apk);
  const sums = readFileSync(args.checksums || join(root,"SHA256SUMS.txt"), "utf8").split(/\r?\n/);
  checkMetadata(data, sums, arm, Boolean(all), previousHashes);
  await checkApks(data, apks);
  console.log("PASS offline release check: ai.sol.next", arm.version, arm.code, Object.keys(apks).join(" + "));
}

if (import.meta.main ?? (process.argv[1] && realpathSync(process.argv[1]) === fileURLToPath(import.meta.url))) main().catch(error => {
  console.error("BLOCKED:", error.message);
  process.exitCode = 1;
});
