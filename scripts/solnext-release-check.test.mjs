// Public fingerprints and apksigner formats from the signed 1043 release.
import assert from "node:assert/strict";
import test from "node:test";
import {readFileSync} from "node:fs";
import {checkDexVersionDisassembly, checkLineage, checkMetadata, checkSignerReport, parseMetadata} from "./solnext-release-check.mjs";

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

function sampleDex({
  bcCode = 1104,
  bcVersion = "0.3.8",
  hubCode = 1104,
  hubExtraLine = "",
  shellCode = 1104,
  shizukuCode = 1104,
  otaCode = 1104,
  otaExtraLine = "",
  uiMethod = "SolOtaUpdateSheet",
  uiIntCode = 1104,
  mobileStartupCode = 1104,
  uiString = "codex go 0.3.8 · Build 1104",
  intOp = "const/16",
} = {}) {
  return [
    "  Class descriptor  : 'Lai/sol/next/BuildConfig;'",
    "  Static fields     -",
    "    #0              : (in Lai/sol/next/BuildConfig;)",
    "      name          : 'VERSION_CODE'",
    "      type          : 'I'",
    "      value         : " + bcCode,
    "    #1              : (in Lai/sol/next/BuildConfig;)",
    "      name          : 'VERSION_NAME'",
    "      type          : 'Ljava/lang/String;'",
    '      value         : "' + bcVersion + '"',
    "  Direct methods    -",
    "  Class descriptor  : 'Lai/sol/next/bg/SolBgHelperHub;'",
    "  Virtual methods   -",
    "    #0              : (in Lai/sol/next/bg/SolBgHelperHub;)",
    "      name          : 'offer'",
    "2c4304: 1307 5004                              |00f4: " + intOp + " v7, #int " + hubCode + " // #450",
    hubExtraLine,
    "  Class descriptor  : 'Lai/sol/next/bg/SolBgShellService;'",
    "  Virtual methods   -",
    "    #0              : (in Lai/sol/next/bg/SolBgShellService;)",
    "      name          : 'runLiveTouchLoop$pickRecenterX'",
    "2d4608: 1504 c041                              |001c: const/high16 v4, #int 1104101952 // #41c0",
    "    #1              : (in Lai/sol/next/bg/SolBgShellService;)",
    "      name          : 'identity'",
    "2d5ed8: 1301 5004                              |0008: " + intOp + " v1, #int " + shellCode + " // #450",
    "  Class descriptor  : 'Lai/sol/next/bg/SolShizukuBridge$launchHelperViaShizuku$2;'",
    "  Virtual methods   -",
    "    #0              : (in Lai/sol/next/bg/SolShizukuBridge$launchHelperViaShizuku$2;)",
    "      name          : 'invokeSuspend'",
    "38fec8: 130d 5004                              |015a: " + intOp + " v13, #int " + shizukuCode + " // #450",
    "  Class descriptor  : 'Lai/sol/next/os/SolOtaManager;'",
    "  Virtual methods   -",
    "    #0              : (in Lai/sol/next/os/SolOtaManager;)",
    "      name          : 'resolveInstalledVersionCode$app_release'",
    "73bc9a: 1303 5004                              |002b: " + intOp + " v3, #int " + otaCode + " // #450",
    otaExtraLine,
    "  Class descriptor  : 'Lai/sol/next/canvas/orbit/MobileOtaUiKt;'",
    "  Direct methods    -",
    "    #0              : (in Lai/sol/next/canvas/orbit/MobileOtaUiKt;)",
    "      name          : 'MobileStartupDetails'",
    "1f2fbc: 130d 5004                              |05ba: " + intOp + " v13, #int " + mobileStartupCode + " // #450",
    "    #1              : (in Lai/sol/next/canvas/orbit/MobileOtaUiKt;)",
    "      name          : 'MobileUpdateEntry'",
    '1f4010: 1a00 3afc                              |04de: const-string v0, "' + uiString + '" // string@fc3a',
    "  Class descriptor  : 'Lai/sol/next/canvas/orbit/SolOtaUpdateSheetKt;'",
    "  Direct methods    -",
    "    #0              : (in Lai/sol/next/canvas/orbit/SolOtaUpdateSheetKt;)",
    "      name          : '" + uiMethod + "'",
    "444238: 1302 5004                              |07ec: " + intOp + " v2, #int " + uiIntCode + " // #450",
  ].join("\n");
}

test("DEX bytecode versionCode gate accepts matching bytecode and rejects stale inlined constants", () => {
  checkDexVersionDisassembly(sampleDex(), "arm64", 1104, "0.3.8");

  // Unrelated integer constant equal to (code - 1) in a scanned method does NOT false-positive
  // when expected #int 1104 is present in the exact target methods.
  checkDexVersionDisassembly(
    sampleDex({
      hubExtraLine: "2c4310: 1308 4f04                              |00fa: const/16 v8, #int 1103 // #44f",
      otaExtraLine: "73f0b0: 130a 4f04                              |0042: const/16 v10, #int 1103 // #44f",
    }),
    "arm64", 1104, "0.3.8",
  );

  // const/high16 (e.g. versionCode = 65536) is supported without false rejections.
  checkDexVersionDisassembly(
    sampleDex({
      bcCode: 65536, hubCode: 65536, shellCode: 65536, shizukuCode: 65536,
      otaCode: 65536, uiIntCode: 65536, mobileStartupCode: 65536,
      uiString: "codex go 0.3.8 · Build 65536", intOp: "const/high16",
    }),
    "arm64", 65536, "0.3.8",
  );

  // Supports SolOtaUpdateSheet$default as well as Compose-emitted SolOtaUpdateSheet.
  checkDexVersionDisassembly(sampleDex({uiMethod: "SolOtaUpdateSheet$default"}), "arm64", 1104, "0.3.8");

  // Reproduces multi-build stale constants (e.g. stale 1102 when expected is 1104 — 2 builds behind!).
  assert.throws(
    () => checkDexVersionDisassembly(sampleDex({
      hubCode: 1102, shellCode: 1102, shizukuCode: 1102, otaCode: 1102, uiIntCode: 1102,
      mobileStartupCode: 1102, uiString: "codex go 1102 · Android ",
    }), "arm64", 1104, "0.3.8"),
    /SolBgHelperHub\.offer.*SolBgShellService\.identity.*SolShizukuBridge.*SolOtaManager\.resolveInstalledVersionCode.*SolOtaUpdateSheetKt.*MobileOtaUiKt\.MobileStartupDetails.*OTA UI stale build string/,
  );

  // Individual regressions (including multi-build stale 1102) are each caught cleanly.
  assert.throws(() => checkDexVersionDisassembly(sampleDex({bcCode: 1102}), "arm64", 1104, "0.3.8"), /BuildConfig\.VERSION_CODE/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({bcVersion: "0.3.7"}), "arm64", 1104, "0.3.8"), /BuildConfig\.VERSION_NAME/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({hubCode: 1102}), "arm64", 1104, "0.3.8"), /SolBgHelperHub\.offer/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({shellCode: 1102}), "arm64", 1104, "0.3.8"), /SolBgShellService\.identity/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({shizukuCode: 1102}), "arm64", 1104, "0.3.8"), /SolShizukuBridge/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({otaCode: 1102}), "arm64", 1104, "0.3.8"), /SolOtaManager\.resolveInstalledVersionCode/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({uiMethod: "SolOtaUpdateSheet$default", uiIntCode: 1102}), "arm64", 1104, "0.3.8"), /SolOtaUpdateSheetKt/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({mobileStartupCode: 1102}), "arm64", 1104, "0.3.8"), /MobileOtaUiKt\.MobileStartupDetails/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({uiString: "Build 1102 → "}), "arm64", 1104, "0.3.8"), /OTA UI stale build string/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({uiString: "codex go 1102 · Android "}), "arm64", 1104, "0.3.8"), /OTA UI stale build string/);
  assert.throws(() => checkDexVersionDisassembly(sampleDex({uiString: "v0.3.8 (1102) → v"}), "arm64", 1104, "0.3.8"), /OTA UI stale build string/);

  // Non-target raw opcode hex bytes (1103 = return-object v3) never cause false positives.
  checkDexVersionDisassembly(
    sampleDex({otaExtraLine: "735c8e: 1103                                   |0023: return-object v3"}),
    "arm64", 1104, "0.3.8",
  );
});
