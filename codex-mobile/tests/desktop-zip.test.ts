// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { execFileSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync,
  symlinkSync, utimesSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { writeDesktopZip } from "../prepare.mjs";

function fixture(runtime: string, variant: number) {
  const files = ["web.pack", "web.index.json", "skills.sha256", "boot.cjs", "access.cjs",
    "sqlite.cjs", "pty.cjs", "marketplace/.agents/plugins/marketplace.json", "skills/tool",
    "scratch/asar/a b.js", "src/server/main.ts", "src/server/sub/foo.d.ts", "src/server/a.map",
    "src/server/.DS_Store", "node_modules/electron/index.js", "unrelated.txt"];
  for (const name of variant ? files.reverse() : files) {
    const file = join(runtime, name);
    mkdirSync(dirname(file), {recursive: true});
    writeFileSync(file, name);
    chmodSync(file, (variant ? 0o644 : 0o600) | (name === "skills/tool" ? 0o100 : 0));
    utimesSync(file, 1_000_000_000 + variant * 60, 1_000_000_000 + variant * 60);
  }
  mkdirSync(join(runtime, "scratch/empty"));
}

test("desktop ZIP is stable across paths, times, creation order and umasks", () => {
  const root = mkdtempSync(join(tmpdir(), "desktop zip "));
  try {
    const archives = [0, 1].map(variant => {
      const runtime = join(root, "runtime " + variant);
      const archive = join(root, "desktop " + variant + ".zip");
      fixture(runtime, variant);
      const input = join(runtime, "node_modules/electron/index.js");
      const before = statSync(input);
      execFileSync("node", ["--input-type=module", "-e", `
        import {writeDesktopZip} from "./prepare.mjs";
        process.umask(${variant ? "0o022" : "0o077"});
        writeDesktopZip(process.argv[1], process.argv[2]);
      `, runtime, archive], {
        cwd: join(import.meta.dir, ".."),
        env: {...process.env, TZ: variant ? "Asia/Shanghai" : "Pacific/Honolulu", ZIP: "-0", ZIPOPT: "-D"},
      });
      expect(statSync(input).mtimeMs).toBe(before.mtimeMs);
      expect(statSync(input).mode).toBe(before.mode);
      return archive;
    });
    expect(readFileSync(archives[0]!).equals(readFileSync(archives[1]!))).toBe(true);
    const output = join(root, "unzipped");
    execFileSync("unzip", ["-qq", archives[0]!, "-d", output]);
    expect(readdirSync(join(output, "src/server")).sort()).toEqual(["main.ts", "sub"]);
    expect(readdirSync(join(output, "src/server/sub"))).toEqual([]);
    expect(readdirSync(join(output, "scratch/empty"))).toEqual([]);
    expect(readdirSync(output)).not.toContain("unrelated.txt");
    expect(readFileSync(join(output, "scratch/asar/a b.js"), "utf8")).toBe("scratch/asar/a b.js");
    expect(statSync(join(output, "skills/tool")).mode & 0o777).toBe(0o700);
    expect(statSync(join(output, "web.pack")).mode & 0o777).toBe(0o600);
  } finally {
    rmSync(root, {recursive: true, force: true});
  }
});

test("desktop ZIP rejects links without replacing a previous archive or touching the target", () => {
  const root = mkdtempSync(join(tmpdir(), "desktop zip "));
  try {
    const runtime = join(root, "runtime");
    const archive = join(root, "desktop.zip");
    fixture(runtime, 0);
    writeFileSync(archive, "previous");
    symlinkSync(archive, join(runtime, "node_modules/link"));
    expect(() => writeDesktopZip(runtime, archive)).toThrow("Unexpected desktop archive entry");
    expect(readFileSync(archive, "utf8")).toBe("previous");
    expect(readdirSync(root).sort()).toEqual(["desktop.zip", "runtime"]);
  } finally {
    rmSync(root, {recursive: true, force: true});
  }
});
