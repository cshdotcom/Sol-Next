// SPDX-License-Identifier: Apache-2.0
// Fetch only the ARM64 terminal runtime. No Android application, account,
// signing credentials or Gradle project is needed to stage these inputs.
import fs from "node:fs";
import {createHash} from "node:crypto";
import {execFile, execFileSync} from "node:child_process";
import {basename, dirname, join, resolve} from "node:path";
import {fileURLToPath} from "node:url";
import {promisify} from "node:util";

const run = promisify(execFile);
const {runtime} = JSON.parse(fs.readFileSync(new URL("android-1122-inputs.json", import.meta.url)));
const stdlib = "assets/termux/python312_stdlib.tar";
const libs = Object.keys(runtime).filter(name => /^lib\/arm64-v8a\/libsol_(t|py)_[\w.+-]+\.so$/.test(name));
export const canonicalStdlibSha256 = "1ab983ce684b126c5c47731681d819b770bce4116a93c44a6700801d3ffb5700";

// Alpine's .apk files are Linux packages. Do not replace these pinned URLs with
// a rolling index. In particular, Termux now serves a different PCRE2 in apt.
// The 2026-12-13 bootstrap still contains the exact ARM64 build we need.
// Each entry is [archive URL, archive SHA-256, library suffix -> member path].
const alpine = "https://dl-cdn.alpinelinux.org/alpine/v3.21/main/aarch64/";
export const sources = [
  ["https://github.com/robxu9/bash-static/releases/download/5.2.015-1.2.3-2/bash-linux-aarch64",
   "8877ad33344af461ed801066322fd9a7808cd73e4e81087da228e32e8fad54ca", {
    bash: "-",
  }],
  ["https://github.com/BurntSushi/ripgrep/releases/download/16.0.0/ripgrep-16.0.0-aarch64-unknown-linux-musl.tar.gz",
   "374f1886be881e8e8683d7107278f7af1b6017fda75eb97de71f5783f42b0110", {
    rg: "ripgrep-16.0.0-aarch64-unknown-linux-musl/rg",
  }],
  ["https://github.com/sharkdp/fd/releases/download/v10.5.2/fd-v10.5.2-aarch64-unknown-linux-musl.tar.gz",
   "63ea52cb31586e6d98efa2f06d73d542f16c7d0c4af0f07b579aaf9714cf907a", {
    fd: "fd-v10.5.2-aarch64-unknown-linux-musl/fd",
  }],
  ["https://github.com/stunnel/static-curl/releases/download/8.24.0/curl-linux-aarch64-musl-8.24.0.tar.xz",
   "1ff775b469c890c308c60aa00ce4f1cd418540087ec505ddf3b918515b9c1fe0", {
    curl: "curl",
  }],
  ["https://github.com/astral-sh/python-build-standalone/releases/download/20261211/cpython-3.12.16%2B20261211-aarch64-unknown-linux-musl-install_only_stripped.tar.gz",
   "98913ac286a90f56c6523e29ac42799d143afee4251d4c090f60fe47c133e456", {
    python3: "python/bin/python3.12",
    libncursesw: "python/lib/libncursesw.so.6",
  }],
  ["https://github.com/oven-sh/bun/releases/download/bun-v1.4.5/bun-linux-aarch64-musl.zip",
   "d655765d3a0c0fdf707e27c7aa1a4f2c84f1bbc1f759db7e6e3d3c5be414396c", {
    bun: "bun-linux-aarch64-musl/bun",
  }],
  [alpine + "brotli-libs-1.1.1-r0.apk",
   "5dd59a2589d1abbffb65581b10e1fb9237b4849c5665a65acf9451aa983c465a", {
    libbrotlicommon: "usr/lib/libbrotlicommon.so.1.1.1",
    libbrotlidec: "usr/lib/libbrotlidec.so.1.1.1",
  }],
  [alpine + "c-ares-1.34.9-r0.apk",
   "8085db68260563d005d936e1c35c7b943109a6392d1e5ee2cedbdacc3f5eb46c", {
    libcares: "usr/lib/libcares.so.2.19.8",
  }],
  [alpine + "git-2.47.3-r0.apk",
   "6449c9bd31b7e47221a54f68f6fddb4122351f65b9a1b371b737872ef5a1b68b", {
    git: "usr/bin/git",
    git_http_fetch: "usr/libexec/git-core/git-http-fetch",
    git_remote_http: "usr/libexec/git-core/git-remote-http",
  }],
  [alpine + "jq-1.8.2-r0.apk",
   "ec1478ef3bad66a15da9481e5f8c660b040e68cb142e7f54c7d08ab60da498d0", {
    jq: "usr/bin/jq",
    libjq: "usr/lib/libjq.so.1.0.4",
  }],
  [alpine + "libcrypto3-3.3.7-r2.apk",
   "2303cca13dc8bba5798744a68abd07530abb35ab339d9cc4640fc53276049af0", {
    libcrypto: "usr/lib/libcrypto.so.3",
  }],
  [alpine + "libcurl-8.14.1-r3.apk",
   "a1f8514eb8d591730e871fe7356ec3266409a7f4a3f5745152e7f2b9dea8aea9", {
    libcurl: "usr/lib/libcurl.so.4.8.0",
  }],
  [alpine + "libgcc-14.2.0-r4.apk",
   "7cfdc00f102d3b98fe563b31e7a59a7b7ab61850c1751915f34e419e83ef2653", {
    libgcc: "usr/lib/libgcc_s.so.1",
  }],
  [alpine + "libidn2-2.3.7-r0.apk",
   "189be98c9ce9ec5bd6709ea489bd236f5a6c971bf70e074f9a3ea24585f9d5ec", {
    libidn2: "usr/lib/libidn2.so.0.4.0",
  }],
  [alpine + "libpsl-0.21.5-r3.apk",
   "2e9d33bc57bc4db4ba78993ce3e684b1fcef182d86812792885751b47cb9ccd4", {
    libpsl: "usr/lib/libpsl.so.5.3.5",
  }],
  [alpine + "libssl3-3.3.7-r2.apk",
   "d494a0a211dd78a8055c24885fc06375eabb79c82ae797f7f694cefbf3653b79", {
    libssl: "usr/lib/libssl.so.3",
  }],
  [alpine + "libstdc++-14.2.0-r4.apk",
   "93dded5af4e42ca59a2e981ffc5acc59c5d7110cec4adaeb15b84dc224526b63", {
    libstdcpp: "usr/lib/libstdc++.so.6.0.33",
  }],
  [alpine + "libunistring-1.2-r0.apk",
   "6c80d48d4458f4344fa34a28283a5c6147404fb24398b861e981aa5dd9df79da", {
    libunistring: "usr/lib/libunistring.so.5.1.0",
  }],
  [alpine + "musl-1.2.5-r12.apk",
   "f37e73d41880bbc653b771c7d8962c8739bff773503f5155c14fab1bd7c4d52f", {
    ldmusl: "lib/ld-musl-aarch64.so.1",
  }],
  [alpine + "nghttp2-libs-1.69.0-r0.apk",
   "e0546b86eff0bbde2124ea05affa19bed76ddd1382d0ba0bb181cc75b8999eea", {
    libnghttp2: "usr/lib/libnghttp2.so.14.29.4",
  }],
  [alpine + "oniguruma-6.9.9-r0.apk",
   "70ee737bf0b3dd2c33bb83b2c0dea0158d24ada18234d18947e003593233cde2", {
    libonig: "usr/lib/libonig.so.5.4.0",
  }],
  [alpine + "pcre2-10.43-r1.apk",
   "525f1b4c7560ef6561b0a43e6a160bcda368254c58595fa43eff672b01031be1", {
    libpcre2: "usr/lib/libpcre2-8.so.0.12.0",
  }],
  [alpine + "readline-8.2.13-r0.apk",
   "7dad49f83ecbcfa00c5c7df044a5566b928ac1995651cfff219e1df1c2b93871", {
    libreadline: "usr/lib/libreadline.so.8.2",
  }],
  [alpine + "sqlite-3.48.0-r4.apk",
   "8f818aedd63234cef8cd564947115f24b51fd313540a5b6c670b727608251a70", {
    sqlite3: "usr/bin/sqlite3",
  }],
  [alpine + "sqlite-libs-3.48.0-r4.apk",
   "0e4e80c156f65307d0b35c4caf5771fae2a8c3d7f5ffb642a72d13e9c6d3cd14", {
    libsqlite3: "usr/lib/libsqlite3.so.0.8.6",
  }],
  [alpine + "zlib-1.4-r0.apk",
   "05b5663e2559dcd4b0914b946e358f34830c6897ed73404cdfa958ea3b0d0b46", {
    libz: "usr/lib/libz.so.1.4",
  }],
  [alpine + "zstd-libs-1.6.0-r1.apk",
   "139aa97b7eb459a70f97f59ad7072b1cddd2ca607e4950d4f9b4b9c2f581a226", {
    libzstd: "usr/lib/libzstd.so.1.6.0",
  }],
  ["https://packages-cf.termux.dev/apt/termux-main/pool/main/b/busybox/busybox_1.38.0-1_aarch64.deb",
   "1bb7f1d4c00cadd0e1117b6dd7110311b8bf749ef00b486e96cfdc11c98f8fd9", {
    busybox: "./data/data/com.termux/files/usr/bin/busybox",
    libbusybox: "./data/data/com.termux/files/usr/lib/libbusybox.so.1.38.0",
  }],
  ["https://github.com/termux/termux-packages/releases/download/bootstrap-2026.12.13-r1%2Bapt.android-7/bootstrap-aarch64.zip",
   "0a8e54d74183e906585d81e00fb12366b0ded42deb1ff19d43ca3250cb5d1639", {
    bionic_pcre2: "lib/libpcre2-8.so",
    libandroid_selinux: "lib/libandroid-selinux.so",
  }],
];

function digest(path) {
  if (!fs.lstatSync(path).isFile()) throw Error("Not a regular file: " + path);
  return createHash("sha256").update(fs.readFileSync(path)).digest("hex");
}

export function verifyStdlib(path) {
  const sha = digest(path);
  if (sha !== runtime[stdlib] && sha !== canonicalStdlibSha256) {
    throw Error("Python stdlib SHA-256 mismatch: " + path);
  }
  return sha;
}

export function verifyTermux(dir) {
  for (const entry of libs) {
    const path = join(dir, "jni/arm64-v8a", basename(entry));
    if (digest(path) !== runtime[entry]) throw Error("Terminal library SHA-256 mismatch: " + path);
  }
  return verifyStdlib(join(dir, stdlib));
}

// Build 1122's original tar carries host-specific directory times and extended
// attributes. Use portable USTAR, fixed owner/time and tree order. Preserve
// paths, file bytes, executable modes and all directories, including the root.
export function packageStdlib(root) {
  if (!fs.lstatSync(root).isDirectory()) throw Error("Invalid Python stdlib directory");
  const blocks = [];
  function add(name, mode, bytes) {
    const header = Buffer.alloc(512);
    if (!/^[ -~]{1,99}$/.test(name)) throw Error("Invalid Python tar path: " + name);
    header.write(name);
    const octal = (offset, width, value) => {
      const s = value.toString(8).padStart(width - 1, "0");
      if (s.length !== width - 1) throw Error("Python tar field overflow");
      header.write(s, offset);
    };
    octal(100, 8, mode);
    octal(108, 8, 0);
    octal(116, 8, 0);
    octal(124, 12, bytes.length);
    octal(136, 12, 1704067200); // 2024-01-01, CPython package file timestamp
    header.fill(32, 148, 156);
    header.write(name.endsWith("/") ? "5" : "0", 156);
    header.write("ustar", 257);
    header.write("00", 263);
    header.write("root", 265);
    header.write("root", 297);
    octal(329, 8, 0);
    octal(337, 8, 0);
    const sum = header.reduce((a,b) => a+b, 0);
    header[154] = 0;
    octal(148, 7, sum);
    blocks.push(header, bytes, Buffer.alloc((512 - bytes.length % 512) % 512));
  }
  function visit(dir) {
    add(dir, 0o755, Buffer.alloc(0));
    for (const child of fs.readdirSync(join(root,dir)).sort()) {
      if (/^(test|tests|tkinter|idlelib|turtledemo|ensurepip|lib-dynload|__pycache__)$|\.py[co]$/.test(child)) continue;
      if (child.includes("\\")) throw Error("Invalid Python tar path: " + child);
      const name = dir + child;
      const path = join(root, name);
      const stat = fs.lstatSync(path);
      if (stat.isDirectory()) visit(name + "/");
      else if (stat.isFile() && stat.nlink === 1) {
        add(name, stat.mode & 0o100 ? 0o755 : 0o644, fs.readFileSync(path));
      } else throw Error("Invalid Python archive member: " + name);
    }
  }
  visit("./");
  blocks.push(Buffer.alloc(1024));
  return Buffer.concat(blocks);
}

const tar = (args, input) => execFileSync("bsdtar", args, {input, maxBuffer: 160 * 1024 * 1024});

function extractPython(archive, work, out) {
  const stage = join(work, "cpython");
  fs.mkdirSync(stage);
  // Only these pinned paths are extracted. No shell scripts from packages run.
  tar(["-xf", archive, "-C", stage, "--no-same-owner", "--no-same-permissions", "--no-xattrs", "--no-acls",
    "python/lib/python3.12"]);
  const root = join(stage, "python/lib/python3.12");
  for (const entry of libs) {
    const module = basename(entry).match(/^libsol_py_(.+)\.so$/)?.[1];
    if (!module) continue;
    const src = join(root, "lib-dynload", module + ".cpython-312-aarch64-linux-musl.so");
    if (!fs.lstatSync(src).isFile()) throw Error("Invalid CPython module: " + module);
    fs.copyFileSync(src, join(out, "jni/arm64-v8a", basename(entry)), fs.constants.COPYFILE_EXCL);
  }
  fs.mkdirSync(join(out, dirname(stdlib)), {recursive: true});
  fs.writeFileSync(join(out, stdlib), packageStdlib(root), {flag: "wx"});
}

async function fetchPackage([url, hash, files], work, out) {
  const archive = join(work, hash);
  await run("curl", ["-qfsSL", "--proto", "=https", "--proto-redir", "=https", "--retry", "2",
    "--max-filesize", "67108864", "--max-time", "180", "--connect-timeout", "20", "-o", archive, url]);
  if (digest(archive) !== hash) throw Error("Package SHA-256 mismatch: " + url);
  if (files.python3) extractPython(archive, work, out);
  const deb = url.endsWith(".deb") ? tar(["-xOf", archive, "data.tar.xz"]) : undefined;
  for (const [key, member] of Object.entries(files)) {
    const bytes = member === "-" ? fs.readFileSync(archive) :
      tar(["-xOf", deb ? "-" : archive, member], deb);
    fs.writeFileSync(join(out, "jni/arm64-v8a", "libsol_t_" + key + ".so"), bytes,
      {mode: 0o755, flag: "wx"});
  }
}

export async function prepareTermux(dir, offline = false) {
  dir = resolve(dir);
  const existing = fs.lstatSync(dir, {throwIfNoEntry: false});
  if (existing && !existing.isDirectory()) throw Error("Not a directory: " + dir);
  if (existing && fs.readdirSync(dir).length) {
    try {
      return verifyTermux(dir);
    } catch (error) {
      throw Error(error.message + ". Use an empty output directory to rebuild the terminal cache.");
    }
  }
  if (offline) throw Error("No verified terminal cache at " + dir + ". Run once online.");
  fs.mkdirSync(dirname(dir), {recursive: true, mode: 0o700});
  const work = fs.mkdtempSync(join(dirname(dir), ".termux-"));
  try {
    const out = join(work, "runtime");
    fs.mkdirSync(join(out, "jni/arm64-v8a"), {recursive: true});
    let next = 0;
    let failure;
    const worker = async () => {
      while (next < sources.length && !failure) {
        try {
          await fetchPackage(sources[next++], work, out);
        } catch (error) {
          failure ??= error;
        }
      }
    };
    // Wait for in-flight downloads before clearing the private staging tree.
    await Promise.all(Array.from({length: 4}, worker));
    if (failure) throw failure;
    const sha = verifyTermux(out);
    try {
      fs.renameSync(out, dir);
    } catch (error) {
      // A concurrent builder may have published a complete cache first.
      if (error.code !== "ENOTEMPTY" && error.code !== "EEXIST") throw error;
      return verifyTermux(dir);
    }
    return sha;
  } finally {
    fs.rmSync(work, {recursive: true, force: true});
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    const [dir, mode, extra] = process.argv.slice(2);
    if (!dir || dir.startsWith("-") || (mode !== undefined && mode !== "--offline") || extra !== undefined) {
      throw Error("Usage: node scripts/fetch-android-termux.mjs OUTPUT_DIR [--offline]");
    }
    process.umask(0o077);
    const sha = await prepareTermux(dir, mode === "--offline");
    console.log("Verified ARM64 terminal libraries:", libs.length, "and Python stdlib SHA-256", sha);
  } catch (error) {
    console.error("Terminal staging failed:", error.message);
    process.exitCode = 1;
  }
}
