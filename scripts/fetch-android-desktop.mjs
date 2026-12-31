// SPDX-License-Identifier: Apache-2.0
// The renderer is an external binary dependency. Fetch only its two data
// archives from OpenAI. Never run an installer or package the macOS app.
import fs from "node:fs";
import {createHash} from "node:crypto";
import {execFileSync} from "node:child_process";
import {isAbsolute, join, resolve} from "node:path";
import {fileURLToPath} from "node:url";
import {pipeline} from "node:stream/promises";
import {createInflateRaw} from "node:zlib";
import {currentDesktop} from "../codex-mobile/desktop-builds.mjs";

const release = {
  url: "https://persistent.oaistatic.com/codex-app-prod/ChatGPT-darwin-arm64-" + currentDesktop.version + ".zip",
  size: 746945049, sha: "83c14e62bf4930b4bdc5b4c9898b6d4db389dbd9c1c976a88b4837afef9372cd",
};
// Raw DEFLATE members of this exact ZIP. Both compressed and expanded
// contents are pinned. The second check also applies to manual inputs.
const archives = [
  {name:"app.asar", start:155698912, size:8779815, expanded:29407003,
   sha:"c612274e21f8aba9a8688a493233b6f6295f8f27dd94ad1f40713ca182388a82", digest:currentDesktop.appSha256},
  {name:"webview.asar", start:215725958, size:221756601, expanded:430526714,
   sha:"5cd377bf157b0c6c37511ea05e4d0d16868451b588243e09af2f9b4fae46ee0d", digest:currentDesktop.webSha256},
];
const catalogs = [
  {name:"skills", size:1451583,
   url:"https://codeload.github.com/openai/skills/tar.gz/49f948faa9258a0c61caceaf225e179651397431",
   sha:"d0610c3eb29cfede17ba5aca1544817b317a03915a82037942958e2f54007ddf"},
  {name:"plugins", size:25800133,
   url:"https://codeload.github.com/openai/plugins/tar.gz/d420d13051bffe4543ed39e30fa46b87148e47dd",
   sha:"266a67df9a75cae0f58613ac2b47635b1d6779362804b0ba26e2c8674a249ca2"},
];

async function verified(path, pin) {
  const stat = fs.lstatSync(path);
  if (!stat.isFile() || stat.size !== pin.size) throw Error("Wrong input type or length: " + pin.name);
  const hash = createHash("sha256");
  for await (const chunk of fs.createReadStream(path)) hash.update(chunk);
  if (hash.digest("hex") !== pin.sha) throw Error("SHA-256 mismatch: " + pin.name);
}

function download(url, out, size, options = []) {
  execFileSync("curl", ["-qfsSL", "--proto", "=https", "--proto-redir", "=https",
    "--retry","2","--connect-timeout","20","--max-time","900","--max-filesize",String(size),
    ...options,"--output",out,url], {stdio:"inherit"});
}

export function checkRange(headers, start, end, size) {
  // Only the final response counts, including behind proxies and redirects.
  const response = headers.trim().split(/\r?\n\r?\n/).at(-1);
  const ranges = response.split(/\r?\n/).filter(line => /^content-range:/i.test(line));
  if (!/^HTTP\/[\d.]+ 206\b/.test(response) || ranges.length !== 1 ||
      ranges[0].slice(14).trim().toLowerCase() !== "bytes " + start + "-" + end + "/" + size)
    throw Error("Desktop server did not return the requested ZIP member");
}

function desktopFetcher(temp) {
  let full;
  return async (pin, out) => {
    if (pin.url) return download(pin.url, out, pin.size);
    const end = pin.start + pin.size - 1;
    if (!full) {
      const header = join(temp,"response");
      try {
        download(release.url, out, pin.size, ["--range",pin.start+"-"+end,"--dump-header",header]);
        checkRange(fs.readFileSync(header,"utf8"),pin.start,end,release.size);
        return;
      } catch {
        console.warn("Range unavailable. Checking the complete OpenAI desktop ZIP.");
        fs.rmSync(out,{force:true});
        full = join(temp,"desktop.zip");
        download(release.url, full, release.size);
        await verified(full, {...release,name:"desktop ZIP"});
      }
    }
    await pipeline(fs.createReadStream(full,{start:pin.start,end}),fs.createWriteStream(out,{flags:"wx"}));
  };
}

// Verify a private copy before parsing. Atomic cache updates allow concurrent
// builds to share the same directory even if one download is interrupted.
export async function cachedInput(cache, temp, pin, fetch) {
  const local = join(temp,pin.sha);
  const saved = join(cache,pin.sha);
  try {
    const stat = fs.lstatSync(saved);
    if (!stat.isFile()) throw Error("Not a regular file");
    if (stat.size !== pin.size) throw Error("Wrong cache entry length");
    fs.copyFileSync(saved,local,fs.constants.COPYFILE_EXCL);
    await verified(local,pin);
    return local;
  } catch (err) {
    if (!fetch) throw Error("Offline input missing or damaged: "+pin.name+" ("+err.message+")");
  }
  fs.rmSync(local,{force:true});
  console.log("Fetching verified desktop input",pin.name);
  await fetch(pin,local);
  await verified(local,pin);
  const incoming = fs.mkdtempSync(join(cache,".incoming-"));
  try {
    const file = join(incoming,pin.sha);
    fs.copyFileSync(local,file,fs.constants.COPYFILE_EXCL);
    fs.chmodSync(file,0o600);
    fs.renameSync(file,saved);
  } finally {
    fs.rmSync(incoming,{recursive:true,force:true});
  }
  return local;
}

export async function stageDesktop(cache, destination, offline) {
  if (![cache,destination].every(isAbsolute)) throw Error("Use absolute paths");
  fs.mkdirSync(cache,{recursive:true,mode:0o700});
  fs.mkdirSync(destination,{mode:0o700});
  let complete = false;
  try {
    const temp = fs.mkdtempSync(join(destination,".downloads-"));
    const fetch = offline ? null : desktopFetcher(temp);
    for (const pin of archives) {
      const source = await cachedInput(cache,temp,pin,fetch);
      const file = join(destination,pin.name);
      await pipeline(fs.createReadStream(source),createInflateRaw(),fs.createWriteStream(file,{flags:"wx",mode:0o600}));
      await verified(file,{name:pin.name,size:pin.expanded,sha:pin.digest});
    }
    for (const pin of catalogs) {
      const source = await cachedInput(cache,temp,pin,fetch);
      const dir = join(destination,pin.name);
      fs.mkdirSync(dir,{mode:0o700});
      execFileSync("bsdtar",["-xzf",source,"--strip-components","1","-C",dir],{stdio:"inherit"});
      // stageSkills and stageMarketplace verify each selected tree before use.
    }
    fs.rmSync(temp,{recursive:true,force:true});
    complete = true;
  } finally {
    // mkdir above used exclusive creation. Leave pre-existing paths untouched.
    if (!complete) fs.rmSync(destination,{recursive:true,force:true});
  }
  console.log("Verified official desktop archives",currentDesktop.version,currentDesktop.build);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const [cache, dest, ...options] = process.argv.slice(2);
  if (!dest || (options.length && (options.length !== 1 || options[0] !== "--offline")))
    throw Error("Usage: fetch-android-desktop.mjs CACHE DEST [--offline]");
  await stageDesktop(cache,dest,options[0] === "--offline");
}
