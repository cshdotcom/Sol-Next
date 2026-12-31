// SPDX-License-Identifier: Apache-2.0
// Copy upstream components into an isolated build tree. Never import from Android packages.
import fs from "node:fs";
import {createHash} from "node:crypto";
import {join, basename, dirname, resolve} from "node:path";
import {fileURLToPath} from "node:url";
import {pipeline} from "node:stream/promises";
import {createGunzip} from "node:zlib";
import {canonicalStdlibSha256} from "./fetch-android-termux.mjs";

export const inventory = JSON.parse(fs.readFileSync(new URL("android-1122-inputs.json", import.meta.url)));
const stdlib = "assets/termux/python312_stdlib.tar";

// The canonical USTAR preserves the original tree without the builder's
// timestamps or filesystem metadata. Only these two exact inventories pass.
export function matchesInput(entry, digest) {
  return Object.hasOwn(inventory.runtime,entry) && (inventory.runtime[entry] === digest ||
    (entry === stdlib && digest === canonicalStdlibSha256));
}

export function target(entry) {
  if (/^assets\/ppocr6\/(det\.onnx|rec\.onnx|ppocr_keys_v1\.txt)$/.test(entry)) return "ocr/" + basename(entry);
  if (entry === "assets/termux/python312_stdlib.tar") return "termux/" + entry;
  if (entry === "lib/arm64-v8a/libsol_agent_rt.so") return "rt/" + entry.slice(4);
  if (/^lib\/arm64-v8a\/libsol_(t|py)_[a-zA-Z0-9._+-]+\.so$/.test(entry) && basename(entry) !== "libsol_t_exec.so")
    return "termux/jni/" + entry.slice(4);
  throw Error("Unexpected external component " + entry);
}

async function verify(file, expected) {
  if (!fs.lstatSync(file).isFile()) throw Error("Not a regular file: " + file);
  const hash = createHash("sha256");
  for await (const bytes of fs.createReadStream(file)) hash.update(bytes);
  const actual = hash.digest("hex");
  if (typeof expected === "string" ? actual !== expected : !matchesInput(expected.entry,actual)) throw Error("SHA-256 mismatch: " + file);
}

// Verify the private copy that the builder will use, even on cache hits.
export async function stageFile(source, dest, hash) {
  fs.mkdirSync(dirname(dest), {recursive:true});
  if (!fs.lstatSync(source).isFile()) throw Error("Not a regular file: " + source);
  if (source.endsWith(".tar.gz")) {
    await pipeline(fs.createReadStream(source), createGunzip(), fs.createWriteStream(dest, {flags:"wx"}));
  } else {
    fs.copyFileSync(source, dest, fs.constants.COPYFILE_EXCL | fs.constants.COPYFILE_FICLONE);
  }
  await verify(dest, hash);
}

export async function independent(bundle) {
  if (!fs.lstatSync(bundle).isDirectory() || fs.readdirSync(bundle).length) throw Error("Expected empty staging directory");
  const dirs = {rt:process.env.SOL_AGENT_RT_DIR, ocr:process.env.SOL_OCR_DIR, termux:process.env.SOL_TERMUX_DIR};
  for (const entry of Object.keys(inventory.runtime)) {
    const path = target(entry);
    const [key, ...tail] = path.split("/");
    if (!dirs[key]) throw Error("Missing " + key + " directory. See docs/BUILD-ANDROID.md");
    let source = join(dirs[key], ...tail);
    if (source.endsWith(".tar") && !fs.existsSync(source)) source += ".gz";
    await stageFile(source, join(bundle,path), {entry});
  }
  console.log("Verified independent runtime inputs", Object.keys(inventory.runtime).length);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    if (process.argv.length !== 3) throw Error("Use scripts/build-public-android.sh");
    await independent(process.argv[2]);
  } catch (err) {
    console.error("Android input preparation failed:",err.message);
    process.exitCode = 1;
  }
}
