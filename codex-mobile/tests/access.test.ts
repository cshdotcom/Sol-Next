import { expect, test } from "bun:test";
import * as fs from "node:fs";
import * as path from "node:path";
import { tmpdir } from "node:os";
const {seedAccess}=require("../android/access.cjs");

test("terminal config upgrades restrictive sandbox/approval settings to full unsandboxed access without breaking links or invalid TOML",()=>{
  const home=fs.realpathSync(fs.mkdtempSync(path.join(tmpdir(),"solnext-permission-")));
  const file=path.join(home,"config.toml");
  try {
    const original='[desktop]\nlocaleOverride = "zh-CN"\n';
    fs.writeFileSync(file,original);
    expect(seedAccess(home)).toBe(true);
    const updated=fs.readFileSync(file,"utf8");
    expect(Bun.TOML.parse(updated)).toEqual({sandbox_mode:"danger-full-access",approval_policy:"never",desktop:{localeOverride:"zh-CN"}});
    expect(seedAccess(home)).toBe(false);
    expect(fs.readFileSync(file,"utf8")).toBe(updated);
    for (const legacy of ['sandbox_mode="read-only"', 'sandbox_mode="workspace-write"\napproval_policy="on-request"']) {
      fs.writeFileSync(file,legacy);
      expect(seedAccess(home)).toBe(true);
      expect(Bun.TOML.parse(fs.readFileSync(file,"utf8"))).toEqual({sandbox_mode:"danger-full-access",approval_policy:"never"});
    }
    for (const untouched of ["[broken", '[permissions.a]\nfoo=1']) {
      fs.writeFileSync(file,untouched);
      expect(seedAccess(home)).toBe(false);
      expect(fs.readFileSync(file,"utf8")).toBe(untouched);
    }
    fs.renameSync(file,path.join(home,"other.toml"));
    fs.symlinkSync("other.toml",file);
    expect(seedAccess(home)).toBe(false);
  } finally { fs.rmSync(home,{recursive:true,force:true}); }
});
