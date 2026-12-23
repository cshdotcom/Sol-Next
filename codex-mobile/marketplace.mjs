// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";

// 4096 runtime/openai-plugins, d420d13051bffe4543ed39e30fa46b87148e47dd.
// Includes each local package's original manifest, permissions, notices, and full supporting tree.
const inventory = "a9c411917f05e1c9d49df977812c9b5e264b23cf4be95ed831c2308761e75847";
const index = ".agents/plugins/marketplace.json";
const digest = data => createHash("sha256").update(data).digest("hex");
const sensitive = /^(?:\.git|\.ssh|\.env(?:\..+)?|node_modules|__pycache__|auth\.json|credentials\.json|.*\.(?:p12|pfx|pem|jks|key|keystore))$/i;

export function stageMarketplace(runtime) {
  const source = process.env.CODEX_4096_PLUGINS ||
    (process.env.CODEX_4096_SKILLS && path.resolve(process.env.CODEX_4096_SKILLS, "../openai-plugins"));
  if (!source || !fs.lstatSync(source).isDirectory()) throw Error("Set CODEX_4096_PLUGINS to runtime/openai-plugins");
  const input = fs.realpathSync(source);
  const files = new Map();
  let total = 0;
  function read(name) {
    const file = path.join(input, name);
    const stat = fs.lstatSync(file);
    if (stat.isDirectory()) {
      for (const entry of fs.readdirSync(file)) {
        if (!/^[a-z0-9._-]+$/i.test(entry) || sensitive.test(entry)) throw Error("Invalid plugin source entry");
        read(name + "/" + entry);
      }
      return;
    }
    if (!stat.isFile() || stat.size > 8 * 1024 * 1024 || files.size >= 5400) throw Error("Invalid plugin file");
    const data = fs.readFileSync(file);
    total += data.length;
    if (total > 57457622) throw Error("Plugin payload differs from the reviewed revision");
    files.set(name, data);
  }
  read(index);
  read("README.md");
  const original = JSON.parse(files.get(index).toString("utf8"));
  const plugins = original.plugins.filter(p => p.source?.source === "local");
  if (plugins.length !== 62 || new Set(plugins.map(p => p.name)).size !== plugins.length) throw Error("Unexpected local plugin list");
  for (const p of plugins) {
    if (!/^[a-z0-9-]+$/.test(p.name) || p.source.path !== "./plugins/" + p.name ||
        p.policy?.installation !== "AVAILABLE" || !["ON_USE", "ON_INSTALL"].includes(p.policy.authentication)) {
      throw Error("Only optional local plugins are eligible");
    }
    const folder = "plugins/" + p.name;
    read(folder);
    const info = JSON.parse(files.get(folder + "/.codex-plugin/plugin.json").toString("utf8"));
    if (info.name !== p.name) throw Error("Plugin manifest mismatch");
  }
  const manifest = [...files.keys()].sort().map(key => digest(files.get(key)) + "  " + key + "\n").join("");
  if (files.size !== 5400 || digest(manifest) !== inventory) throw Error("Unverified marketplace files");

  // The CLI reserves the upstream name. A separate local name avoids shadowing a signed-in catalog.
  // The three pinned upstream Git entries are catalog references only. Never clone,
  // authorize, or install them when preparing the signed offline payload.
  const remote = original.plugins.filter(p => p.source?.source !== "local");
  if (remote.length !== 3 || remote.some(p =>
    !["url", "git-subdir"].includes(p.source?.source) ||
    !/^https:\/\/github\.com\/[a-z0-9-]+\/[a-z0-9-]+\.git$/i.test(p.source.url) ||
    p.policy?.installation !== "AVAILABLE" || p.policy.authentication !== "ON_INSTALL"
  )) throw Error("Unexpected remote plugin sources");
  const catalog = { name: "sol-personal", interface: { displayName: "本机插件" }, plugins: original.plugins };
  files.set(index, Buffer.from(JSON.stringify(catalog, null, 2) + "\n"));
  fs.mkdirSync(runtime, { recursive: true });
  const root = fs.realpathSync(runtime);
  const target = path.join(root, "marketplace");
  if (target === input || target.startsWith(input + path.sep) || input.startsWith(target + path.sep)) {
    throw Error("Use a separate runtime staging directory");
  }
  const tmp = fs.mkdtempSync(path.join(root, ".local-plugins-"));
  try {
    for (const [name, bytes] of files) {
      const dest = path.join(tmp, name);
      fs.mkdirSync(path.dirname(dest), { recursive: true });
      fs.writeFileSync(dest, bytes, { flag: "wx", mode: 0o600 });
    }
    if (fs.existsSync(target)) {
      const previous = "233b1e70b53155889aad5f85e56973a63ebd38e17678a758cfd94ec5309d8e5e";
      if (!fs.lstatSync(target).isDirectory() ||
          ![previous, digest(files.get(index))].includes(digest(fs.readFileSync(path.join(target, index))))) {
        throw Error("Refusing to replace an unrelated marketplace");
      }
      fs.rmSync(target, { recursive: true });
    }
    fs.renameSync(tmp, target);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
  console.log("Verified optional plugins", plugins.length, "local", remote.length, "remote", "files", files.size, "catalog", digest(files.get(index)));
  return { name: catalog.name, plugins: catalog.plugins.length, local: plugins.length, remote: remote.length, files: files.size, catalog: digest(files.get(index)) };
}
