#!/usr/bin/env node
// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Offline inspection only. Requires Node, Info-ZIP unzip and the source checker.
// No APK code runs. Compare the whole-file hash with the trusted release list.
import {execFileSync, spawn} from "node:child_process";
import {createHash} from "node:crypto";
import {once} from "node:events";
import {createReadStream, statSync} from "node:fs";
import {resolve} from "node:path";
import {fileURLToPath} from "node:url";

const commit = "62279012702d49d41e4328aea02c0404ed4af7a8";
const cliHash = "69f1c7fb1c53cd185d04e6543f715f1a5d703df330df949fc3f9621a52e75174";
const cliPath = "lib/arm64-v8a/libsol_agent_rt.so";
const desktopPath = "assets/codex-mobile/desktop.zip";
const hashPath = "assets/codex-mobile/desktop.sha256";
const usage = "Usage: node scripts/solnext-verify-apk.mjs <solnext-arm64.apk>";

// Ignore user unzip defaults that can change listing, extraction or CRC behavior.
const env = {...process.env};
for (const key of ["UNZIP", "UNZIPOPT", "ZIPINFO", "ZIPINFOOPT", "TAR_OPTIONS"]) delete env[key];

async function readMember(apk, name, limit, consume) {
  const child = spawn("unzip", ["-p", apk, name], {env, stdio: ["ignore", "pipe", "inherit"]});
  const closed = once(child, "close");
  let size = 0;
  try {
    for await (const chunk of child.stdout) {
      if (size + chunk.length > limit) throw new Error("Oversized APK entry " + name);
      consume(chunk, size);
      size += chunk.length;
    }
  } catch (error) {
    child.kill();
    await closed;
    throw error;
  }
  const [status] = await closed;
  if (status !== 0 || !size) throw new Error("Cannot read or verify APK entry " + name);
  return size;
}

function checkElf(header) {
  // The pinned runtime is a static little-endian ELF64 AArch64 executable.
  if (header.length < 64 || header.toString("hex", 0, 7) !== "7f454c46020101" ||
      header.readUInt16LE(16) !== 2 || header.readUInt16LE(18) !== 183) {
    throw new Error("Expected an AArch64 ELF64 executable");
  }
  const offset = Number(header.readBigUInt64LE(32));
  const stride = header.readUInt16LE(54);
  const count = header.readUInt16LE(56);
  if (!count || offset < 64 || stride !== 56 || offset + count * stride > header.length) {
    throw new Error("Invalid ELF program headers");
  }
  const types = Array.from({length: count}, (_, i) => header.readUInt32LE(offset + i * stride));
  if (!types.includes(1) || types.includes(2) || types.includes(3)) {
    throw new Error("Expected a static CLI without PT_DYNAMIC or PT_INTERP");
  }
}

async function checkCli(apk) {
  const markers = [commit, "version: 0.181.0-alpha.15", "aarch64-unknown-linux-musl"];
  const offsets = new Map();
  const overlap = Math.max(...markers.map(s => s.length)) - 1;
  const header = Buffer.alloc(4096);
  let tail = Buffer.alloc(0);
  const digest = createHash("sha256");
  const size = await readMember(apk, cliPath, 317728672, (chunk, start) => {
    digest.update(chunk);
    if (start < header.length) chunk.copy(header, start);
    if (offsets.size === markers.length) return;
    const bytes = Buffer.concat([tail, chunk]);
    for (const marker of markers) {
      if (offsets.has(marker)) continue;
      const position = bytes.indexOf(marker);
      if (position >= 0) offsets.set(marker, start - tail.length + position);
    }
    tail = bytes.subarray(-overlap);
  });
  checkElf(header.subarray(0, size));
  for (const marker of markers) {
    if (!offsets.has(marker)) throw new Error("Missing CLI marker " + marker);
  }
  const hash = digest.digest("hex");
  if (hash !== cliHash) throw new Error("CLI binary differs from the pinned 0.181.0-alpha.15 release");
  console.log("Verified Android CLI", commit, hash);
  console.log("Static AArch64 ELF64 executable,", size, "bytes");
  for (const marker of markers) console.log("CLI marker at byte", offsets.get(marker), marker);
}

// The desktop payload and CLI binary are imported separately from the Android
// assets. Compare the two files used by SolWebModelCatalog to the verified source.
async function checkModelAssets(apk) {
  const source = fileURLToPath(new URL("../codex-mobile/upstream/openai-codex-0.181.0-alpha.15.tar.gz", import.meta.url));
  let legacy = false;
  for (const name of ["models.json", "prompt.md"]) {
    const upstream = execFileSync("tar", ["-xOzf", source, `codex-${commit}/codex-rs/models-manager/${name}`],
      {env, maxBuffer: 2 * 1024 * 1024});
    const digest = createHash("sha256");
    await readMember(apk, "assets/solnext-models/" + name, 2 * 1024 * 1024, chunk => digest.update(chunk));
    const actual = digest.digest("hex");
    if (actual === createHash("sha256").update(upstream).digest("hex")) continue;
    // codex-mobile-from-apk.sh can still reuse a previous private desktop
    // payload. It does not import this old catalog. Public releases require a match.
    if (name === "models.json" && actual === "d50b6749506d97e5f334dbabcb666eb1689f423cf3e88cfabdcf3c536b873068") {
      legacy = true;
      continue;
    }
    throw new Error("Unexpected CLI model asset " + name);
  }
  if (legacy) console.warn("Legacy 0.173.0 model catalog. Rebuild before release.");
  else console.log("Verified CLI model assets", commit);
}

async function verify(apk) {
  if (!statSync(apk).isFile()) throw new Error("Expected a regular APK file");
  const checker = fileURLToPath(new URL("solnext-codex-source.sh", import.meta.url));
  execFileSync("bash", [checker, "--verify"], {env, stdio: "inherit"});

  const listing = execFileSync("unzip", ["-Z1", apk], {env, encoding: "utf8", maxBuffer: 16 * 1024 * 1024});
  const names = listing.replace(/\r?\n$/, "").split(/\r?\n/);
  const paths = new Set(names);
  if (paths.size !== names.length) throw new Error("APK contains duplicate paths");
  for (const path of ["AndroidManifest.xml", cliPath, desktopPath, hashPath]) {
    if (!paths.has(path)) throw new Error("Missing APK entry " + path);
  }
  let expected = "";
  await readMember(apk, hashPath, 128, chunk => { expected += chunk.toString("utf8"); });
  expected = expected.trim();
  if (!/^[a-f0-9]{64}$/.test(expected)) throw new Error("Invalid desktop SHA-256 entry");

  await checkModelAssets(apk);
  await checkCli(apk);
  const desktop = createHash("sha256");
  await readMember(apk, desktopPath, 1024 ** 3, chunk => desktop.update(chunk));
  if (desktop.digest("hex") !== expected) throw new Error("Invalid desktop payload hash");
  console.log("Verified desktop payload", expected);

  const digest = createHash("sha256");
  for await (const chunk of createReadStream(apk, {highWaterMark: 1024 ** 2})) digest.update(chunk);
  console.log("APK SHA-256", digest.digest("hex"));
}

try {
  if (process.argv.length !== 3) throw new Error(usage);
  if (["-h", "--help"].includes(process.argv[2])) console.log(usage);
  else await verify(resolve(process.argv[2]));
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
