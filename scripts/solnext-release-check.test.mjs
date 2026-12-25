// Public fingerprints and apksigner formats from the signed 1043 release.
import assert from "node:assert/strict";
import test from "node:test";
import {readFileSync} from "node:fs";
import {checkLineage, checkMetadata, checkSignerReport, parseMetadata} from "./solnext-release-check.mjs";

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

const read = path => readFileSync(new URL("../" + path, import.meta.url), "utf8");
const publicFeed = () => parseMetadata(read("docs/ota/latest.json"));
const sums = read("SHA256SUMS.txt").split(/\r?\n/);
const {versionCode: code, versionName: version} = publicFeed();
const target = {code, version};

test("public OTA and checksum list agree on the sole ARM64 APK, index and patches", () => {
  const feed = publicFeed();
  checkMetadata(feed, sums, target);
  for (const file of [...feed.assets, feed.patchV1.index, ...feed.patchV1.from]) {
    const record = sums.find(line => line.endsWith(file.name));
    assert.throws(() => checkMetadata(feed, sums.filter(line => line !== record), target), /SHA256SUMS/);
    assert.throws(() => checkMetadata(feed, sums.concat(record), target), /SHA256SUMS/);
    assert.throws(() => checkMetadata(feed, sums.map(line => line === record ? unknown + "  " + file.name : line), target), /SHA256SUMS/);
  }
});

test("reject mixed release routes, unpublished assets, invalid patch targets and updater links", () => {
  for (const change of [
    m => m.assets.push(m.legacyUpdater),
    m => m.universalUrl = m.arm64Url,
    m => m.mirrors = [m.arm64GithubUrl],
    m => m.assets[0].browser_download_url = m.arm64GithubUrl,
    m => m.assets[0].state = "draft",
    m => m.assets[0].digest = "sha256:" + unknown,
    m => m.arm64SizeBytes++,
    m => m.arm64GithubUrl = m.arm64GithubUrl.replace("codex-go", "Sol-Next"),
    m => m.arm64Url = m.assets[0].browser_download_url = m.arm64Url.replace("/v", "/fast/v"),
    m => m.patchV1.index.name = "../index.sidx",
    m => m.patchV1.index.size = 16777217,
    m => m.patchV1.from.push(m.patchV1.from[0]),
    m => m.patchV1.from[0].versionCode = code,
    m => m.patchV1.from[0].size = m.arm64SizeBytes,
    m => m.patchV1.from[0].baseSha256 = "bad",
    m => m.legacyUpdater.url += "?wrong",
    m => m.legacyUpdater.name = m.assets[0].name,
    m => m.legacyUpdater.sha256 = "invalid",
  ]) {
    const m = publicFeed();
    change(m);
    assert.throws(() => checkMetadata(m, sums, target));
  }
  const m = publicFeed();
  assert.throws(() => checkMetadata(m, sums, target, false,
    new Map([[m.patchV1.from[0].versionCode, unknown]])), /patch base/);
});

test("dual release still requires matching GitHub assets and verified universal digest", () => {
  const m = publicFeed();
  delete m.patchV1;
  delete m.legacyUpdater;
  const name = m.assets[0].name.replace("-arm64.apk", "-universal.apk");
  const url = m.arm64GithubUrl.replace(m.assets[0].name, name);
  m.assets[0].browser_download_url = m.arm64GithubUrl;
  m.assets.push({...m.assets[0], name, browser_download_url: url, sha256: current, digest: "sha256:" + current});
  m.universalUrl = m.arm64Url.replace(m.assets[0].name, name);
  m.universalGithubUrl = url;
  m.universalSizeBytes = m.arm64SizeBytes;
  m.universalSha256 = current;
  const both = sums.concat(current + "  " + name);
  checkMetadata(m, both, target, true);
  const old = JSON.parse(JSON.stringify(m).replaceAll("/codex-go/releases/", "/Sol-Next/releases/"));
  checkMetadata(old, both, target, true);
  assert.throws(() => checkMetadata(m, both, target), /extra APK/);
  assert.throws(() => checkMetadata(m, sums, target, true), /SHA256SUMS/);
  m.assets.pop();
  assert.throws(() => checkMetadata(m, both, target, true), /APK assets/);
});
