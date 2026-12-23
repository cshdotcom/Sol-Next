// Public fingerprints and apksigner formats from the signed 1043 release.
import assert from "node:assert/strict";
import test from "node:test";
import {checkLineage, checkSignerReport, parseMetadata} from "./solnext-release-check.mjs";

const legacy = "d7a6fed0ff42843a20329944f2b1741060048610546df6cf2ad8179cfe335478";
const current = "0537c3cdb0bc1b41eb0e32dc047dac8d1e50531eef0d6e0a164c739f701e19a4";
const unknown = "0".repeat(64);
const single = hash => "Signer #1 certificate SHA-256 digest: " + hash;
const older = "Signer (minSdkVersion=24, maxSdkVersion=32) certificate SHA-256 digest: " + legacy;
const newer = "Signer (minSdkVersion=33, maxSdkVersion=2147483647) certificate SHA-256 digest: " + current;
const rotated = newer + "\n" + older;
const chain = [legacy, current].map((hash, i) =>
  "Signer #" + (i + 1) + " in lineage certificate SHA-256 digest: " + hash +
  "\nHas installed data capability: true\nHas rollback capability      : false").join("\n");

test("Build Tools 34 reports the older signer alone and both SDK ranges for 1043", () => {
  checkSignerReport(single(legacy), "previous", 29);
  checkSignerReport(rotated, "previous", 33);
  checkSignerReport(older + "\r\n" + newer, "arm64", 29);
  checkSignerReport(single(current.toUpperCase()), "universal", 33);
  checkLineage(chain, "previous");
});

test("unknown or swapped certificates, incomplete coverage and overlapping ranges fail", () => {
  const invalid = [
    rotated.replace(legacy, unknown), rotated.replace(current, unknown),
    rotated.replace(legacy, current), rotated.replace(current, legacy),
    rotated.replace("=32)", "=33)"), rotated.replace("=33,", "=34,"),
    rotated.replace("=24,", "=30,"), rotated.replace("2147483647", "35"),
    rotated + "\n" + newer, rotated + "\n" + single(legacy),
    single(current) + "\n" + single(current), older, single(legacy), "",
  ];
  for (const sample of invalid) {
    assert.throws(() => checkSignerReport(sample, "arm64", 33), /untrusted signer/);
  }
  assert.throws(() => checkSignerReport(newer, "universal", 29), /untrusted signer/);
});

test("rotation proof requires both pinned certificates in order and installed-data capability", () => {
  for (const sample of [
    chain.replace(current, unknown), chain.replace(legacy, current),
    chain.replace("true", "false"), chain + "\n" + chain, "",
  ]) {
    assert.throws(() => checkLineage(sample, "arm64"), /signing lineage/);
  }
});

test("only previous metadata may omit packageName", () => {
  const previous = '{"versionCode":1043}';
  assert.equal(parseMetadata(previous, "previous").versionCode, 1043);
  assert.throws(() => parseMetadata(previous), /packageName/);
  assert.equal(parseMetadata('{"packageName":"ai.sol.next"}').packageName, "ai.sol.next");
});

test("reject private, empty and duplicate package names including escaped JSON keys", () => {
  for (const role of ["previous", "candidate"]) {
    for (const packageName of [null, "", "ai.sol.next.dev", "ai.sol.next.aurora", "ai.sol.next.coretest"]) {
      assert.throws(() => parseMetadata(JSON.stringify({packageName}), role), /packageName/);
    }
    assert.throws(() => parseMetadata('{"packageName":"ai.sol.next.dev","package\\u004eame":"ai.sol.next"}', role),
      /Duplicate JSON field/);
  }
});
