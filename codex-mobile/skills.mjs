// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";

// Audited personal runtime/skills set from 26.1103.60933. Never copy a tenant home or marketplace.
const names = [
  "aspnet-core", "chatgpt-apps", "cli-creator", "cloudflare-deploy", "define-goal", "figma",
  "figma-code-connect-components", "figma-create-design-system-rules", "figma-create-new-file",
  "figma-generate-design", "figma-generate-library", "figma-implement-design", "figma-use",
  "gh-address-comments", "gh-fix-ci", "hatch-pet", "jupyter-notebook", "linear", "migrate-to-codex",
  "netlify-deploy", "notion-knowledge-capture", "notion-meeting-intelligence",
  "notion-research-documentation", "notion-spec-to-implementation", "openai-docs", "pdf",
  "playwright", "playwright-interactive", "render-deploy", "screenshot", "security-best-practices",
  "security-ownership-map", "security-threat-model", "sentry", "speech", "transcribe",
  "vercel-deploy", "winui-app", "yeet",
];
const expected = "4796d98f0828f000f6f13266584b7f24543baaa28fdc14efe5c61544cac7c1fd";
const sha = data => createHash("sha256").update(data).digest("hex");
const blocked = /xuchang[-_]dip|solred[-_]dip|hospital[-_]workspace|shared[-_]workspace|共享工作区|DIP专家|__dsh\/|__openblue\/|-----BEGIN [^\n]*PRIVATE KEY-----|\b(?:sk-|gh[pousr]_|github_pat_)[0-9a-zA-Z_-]{30,}\b/i;

/** Stage the original, unmodified files only after the full path-and-content digest matches. */
export function stageSkills(runtime) {
  const source = process.env.CODEX_4096_SKILLS;
  if (!source || !fs.lstatSync(source).isDirectory()) throw Error("Set CODEX_4096_SKILLS to the original runtime/skills directory");
  const input = fs.realpathSync(source);
  const files = new Map();
  let total = 0;
  function scan(relative) {
    const file = path.join(input, relative);
    const stat = fs.lstatSync(file);
    if (stat.isDirectory()) {
      for (const name of fs.readdirSync(file)) {
        if (!/^[A-Za-z0-9_-][A-Za-z0-9_.-]*$/.test(name)) throw Error("Unexpected entry in personal skill");
        scan(relative + "/" + name);
      }
      return;
    }
    if (!stat.isFile() || stat.size > 512 * 1024 || files.size >= 739) throw Error("Invalid skill file");
    const data = fs.readFileSync(file);
    total += data.length;
    if (total > 4295463 || blocked.test(relative) || blocked.test(data.toString("utf8"))) {
      throw Error("Unexpected private or modified skill content");
    }
    files.set(relative, data);
  }
  for (const name of names) {
    scan(name);
    const header = files.get(name + "/SKILL.md")?.toString("utf8").split("---")[1];
    if (header?.match(/^name:\s*["']?([\w-]+)["']?\s*$/m)?.[1] !== name) throw Error("Missing or mismatched skill " + name);
  }
  const manifest = [...files.keys()].sort().map(key => sha(files.get(key)) + "  " + key + "\n").join("");
  if (files.size !== 739 || sha(manifest) !== expected) throw Error("Personal skill inventory differs from 26.1103.60933");

  fs.mkdirSync(runtime, { recursive: true });
  const root = fs.realpathSync(runtime);
  const target = path.join(root, "skills");
  const index = target + ".sha256";
  if (input === target || input.startsWith(target + path.sep) || target.startsWith(input + path.sep)) {
    throw Error("Use a separate runtime staging directory");
  }
  const tmp = fs.mkdtempSync(path.join(root, ".personal-skills-"));
  try {
    for (const [name, bytes] of files) {
      const file = path.join(tmp, name);
      fs.mkdirSync(path.dirname(file), { recursive: true });
      fs.writeFileSync(file, bytes, { flag: "wx", mode: 0o600 });
    }
    if (fs.existsSync(target)) {
      if (!fs.lstatSync(target).isDirectory() || !fs.existsSync(index) || !fs.lstatSync(index).isFile() ||
          sha(fs.readFileSync(index)) !== expected) throw Error("Refusing to replace an unrelated skill directory");
      fs.rmSync(target, { recursive: true });
    }
    if (fs.existsSync(index)) fs.unlinkSync(index);
    fs.writeFileSync(index, manifest, { flag: "wx", mode: 0o600 });
    fs.renameSync(tmp, target);
  } finally {
    fs.rmSync(tmp, { force: true, recursive: true });
  }
  console.log("Verified personal skills", names.length, "files", files.size, "bytes", total, expected);
  return { names: [...names], files: files.size, bytes: total, sha256: expected };
}
