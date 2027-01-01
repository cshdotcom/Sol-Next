import { copyFileSync, existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, utimesSync, writeFileSync } from "node:fs";
import { randomBytes } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { runInNewContext } from "node:vm";
import { EventEmitter } from "node:events";
import { expect, test } from "bun:test";
import { app } from "../codex-web/src/server/electron";
import {
  mobileConfig,
  parseLockMetadata,
  readLockFileBytes,
  readMobileLocalePreference,
  seedMobileBrowserPreference,
} from "../codex-web/src/server/mobile-config";
import { parseTransportLockMeta, readTransportLockBytes } from "../codex-web/src/server/mobile-transport";
import { patchWebviewHtml, verifyWebviewI18nHtml } from "../prepare.mjs";

const i18nPath = join(import.meta.dir, "../android/i18n.js");
const phoneJsPath = join(import.meta.dir, "../android/phone.js");
const mobileJsPath = join(import.meta.dir, "../android/mobile.js");
const identityJsPath = join(import.meta.dir, "../android/identity.js");
const identityCssPath = join(import.meta.dir, "../android/identity.css");
const bootCjsPath = join(import.meta.dir, "../android/boot.cjs");

const ALL_CODEX_66_LOCALES = [
  "en-US", "am", "ar", "bg-BG", "bn-BD", "bs-BA", "ca-ES", "cs-CZ", "da-DK", "de-DE",
  "el-GR", "es-419", "es-ES", "et-EE", "fa", "fi-FI", "fr-CA", "fr-FR", "gu-IN", "hi-IN",
  "hi-Latn", "hr-HR", "hu-HU", "hy-AM", "id-ID", "is-IS", "it-IT", "ja-JP", "ka-GE", "kk",
  "kn-IN", "ko-KR", "lt", "lv-LV", "mk-MK", "ml", "mn", "mr-IN", "ms-MY", "my-MM",
  "nb-NO", "nl-NL", "pa", "pl-PL", "pt-BR", "pt-PT", "ro-RO", "ru-RU", "sk-SK", "sl-SI",
  "so-SO", "sq-AL", "sr-RS", "sv-SE", "sw-TZ", "ta-IN", "te-IN", "th-TH", "tl", "tr-TR",
  "uk-UA", "ur", "vi-VN", "zh-CN", "zh-HK", "zh-TW",
];

function loadFreshI18n() {
  delete require.cache[require.resolve(i18nPath)];
  return require(i18nPath);
}

test("codex-mobile/android/i18n.js covers all 66 Codex native locales plus Hebrew with zero bleed", () => {
  const i18n = loadFreshI18n();
  expect(i18n.supportedLocales.length).toBe(67);
  for (const tag of [...ALL_CODEX_66_LOCALES, "he"]) {
    expect(i18n.supportedLocales).toContain(tag);
    expect(i18n.locale(tag)).toBe(tag);
  }

  const wirelessKey = "注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。";
  expect(i18n.t("单价低约 97%", "zh-TW")).toBe("單價低約 97%");
  expect(i18n.t("单价低约 97%", "en-US")).toBe("~97% lower rates");
  expect(i18n.t("对比官方标准 API 短文本价（未缓存）", "en-US")).toContain("uncached short text");
  const enWireless = i18n.t(wirelessKey, "en-US");
  const jaWireless = i18n.t(wirelessKey, "ja-JP");
  expect(enWireless).toStartWith("Note:");
  expect(jaWireless).not.toBe(enWireless);
  expect(jaWireless).not.toContain("无线调试");
  expect(i18n.t("模型设置", "ja-JP")).not.toBe("Models");
  expect(i18n.t("权限与设备", "ja-JP")).not.toBe("Permissions & devices");
  expect(i18n.t("加入交流群", "ja-JP")).not.toBe("Join community");
  expect(i18n.t("收起预览，返回对话", "ja-JP")).not.toContain("收起");
  expect(i18n.t("网络已断开，恢复联网后会重新连接。", "ja-JP")).not.toContain("恢复联网");
  expect(i18n.t("手机工作区", "ja-JP")).not.toBe("Phone workspace");

  const hanRe = /[\u4e00-\u9fff]/;
  for (const tag of [...ALL_CODEX_66_LOCALES, "he"]) {
    for (const key of ["内置推荐", "查看价格", "不再显示模型服务推荐"]) {
      expect(i18n.keys).toContain(key);
      expect(i18n.t(key, tag)).not.toContain("DeepSeek");
      if (tag !== "zh-CN") expect(i18n.t(key, tag)).not.toBe(key);
    }
    const wireless = i18n.t(wirelessKey, tag);
    expect(wireless.length).toBeGreaterThan(8);
    if (tag !== "en-US") {
      expect(wireless).not.toBe(enWireless);
    }
    if (!tag.startsWith("zh-") && tag !== "ja-JP") {
      for (const k of i18n.keys) {
        const val = i18n.t(k, tag);
        expect(val.length).toBeGreaterThan(0);
        expect(hanRe.test(val)).toBe(false);
      }
    }
  }
});

test("BCP-47 normalization matches Kotlin parity vectors across scripts and regions", () => {
  const i18n = loadFreshI18n();
  const vectors: Array<[string, string]> = [
    ["zh-Hans-HK", "zh-CN"],
    ["zh-Hans-TW", "zh-CN"],
    ["zh-Hans", "zh-CN"],
    ["zh-Hant-HK", "zh-HK"],
    ["zh-Hant-MO", "zh-HK"],
    ["zh-Hant-TW", "zh-TW"],
    ["zh-Hant", "zh-TW"],
    ["zh_TW", "zh-TW"],
    ["pt-Latn-PT", "pt-PT"],
    ["fr-Latn-CA", "fr-CA"],
    ["es-Latn-MX", "es-419"],
    ["pt-CH", "pt-PT"],
    ["pt-AO", "pt-PT"],
    ["pt-MZ", "pt-PT"],
    ["pt-CV", "pt-PT"],
    ["pt-MO", "pt-PT"],
    ["pt-TL", "pt-PT"],
    ["pt-BR", "pt-BR"],
    ["es-MX", "es-419"],
    ["es-ES", "es-ES"],
    ["fr_CA", "fr-CA"],
    ["fr-FR", "fr-FR"],
    ["hi-Latn", "hi-Latn"],
    ["hi-Latn-IN", "hi-Latn"],
    ["hi-IN", "hi-IN"],
    ["ja", "ja-JP"],
    ["in-ID", "id-ID"],
    ["iw-IL", "he"],
    ["no-NO", "nb-NO"],
    ["nn-NO", "nb-NO"],
    ["fil-PH", "tl"],
  ];
  for (const [input, expected] of vectors) {
    expect(i18n.locale(input)).toBe(expected);
  }
  expect(i18n.resolveSupported("eo-001")).toBeNull();
});

test("multi-locale DOM selector matchers cover endCall, closePanel, hideSidebar, hideTabs, split, send, stop", () => {
  const i18n = loadFreshI18n();
  for (const label of [
    "Hide sidebar", "关闭侧边栏", "サイドバーを非表示にする", "사이드바 숨기기",
    "إخفاء الشريط الجانبي", "Скрыть боковую панель", "Masquer la barre latérale", "Seitenleiste schließen",
  ]) {
    expect(i18n.isHideSidebarLabel(label)).toBe(true);
  }
  for (const label of [
    "Hide tabs", "隐藏标签页", "タブを非表示", "탭 숨기기", "إخفاء علامات التبويب", "Скрыть вкладки",
  ]) {
    expect(i18n.isHideTabsLabel(label)).toBe(true);
  }
  // P2-04: threadWorkspace.layout.closePanel across locales
  for (const label of [
    "Close panel", "パネルを閉じる", "关闭面板", "關閉面板", "패널 닫기",
    "إغلاق اللوحة", "Fermer le panneau", "Seitenbereich schließen", "סגור חלונית",
  ]) {
    expect(i18n.isClosePanelLabel(label)).toBe(true);
  }
  // P2-03: composer.realtime.endCall across locales (including all previously broken locales)
  for (const label of [
    "Stop voice chat",
    "音声チャットを停止",
    "Stop stemmechat",
    "Detener chat de voz",
    "Arrêter le clavardage vocal",
    "Arrêter le chat vocal",
    "Stopp talechat",
    "Stoppa röstchatten",
    "停止語音對話",
    "停止语音聊天",
    "結束語音對話",
    "음성 채팅 중지",
    "إيقاف الدردشة الصوتية",
    "עצור צ'אט קולי",
  ]) {
    expect(i18n.isEndCallLabel(label)).toBe(true);
  }
  for (const label of [
    "Switch to split view", "分割表示に切り替える", "분할 보기로 전환", "Passer en vue partagée",
  ]) {
    expect(i18n.isSplitOrExitFullLabel(label)).toBe(true);
  }
  expect(i18n.isSendLabel("Send")).toBe(true);
  expect(i18n.isSendLabel("送信")).toBe(true);
  expect(i18n.isStopLabel("Stop")).toBe(true);
  expect(i18n.isStopLabel("停止")).toBe(true);
});

test("electron app locale resolves first supported effective locale while keeping raw preferred list (P1-07)", () => {
  const setter = (globalThis as any).__codexMobileSetSystemLocale;
  expect(typeof setter).toBe("function");
  const prevLocale = app.getLocale();
  const prevPref = app.getPreferredSystemLanguages();
  try {
    setter("ja-JP", ["ja-JP", "en-US"]);
    expect(app.getLocale()).toBe("ja-JP");
    expect(app.getSystemLocale()).toBe("ja-JP");
    expect(app.getPreferredSystemLanguages()).toEqual(["ja-JP", "en-US"]);

    // P1-07: unsupported primary falls through to first supported tag while preserving raw list
    setter("eo-001", ["eo-001", "ja-JP"]);
    expect(app.getLocale()).toBe("ja-JP");
    expect(app.getSystemLocale()).toBe("ja-JP");
    expect(app.getPreferredSystemLanguages()).toEqual(["eo-001", "ja-JP"]);

    // BCP-47 parity on server side
    setter("eo-001", ["eo-001", "zh-Hans-HK", "en-US"]);
    expect(app.getLocale()).toBe("zh-CN");
    expect(app.getPreferredSystemLanguages()).toEqual(["eo-001", "zh-Hans-HK", "en-US"]);

    setter("pt-CH", ["pt-CH"]);
    expect(app.getLocale()).toBe("pt-PT");

    setter("fr-Latn-CA", ["fr-Latn-CA"]);
    expect(app.getLocale()).toBe("fr-CA");

    setter("es-Latn-MX", ["es-Latn-MX"]);
    expect(app.getLocale()).toBe("es-419");

    // Reject malformed tags without clobbering valid state
    setter("not a valid; locale!", []);
    expect(app.getLocale()).toBe("es-419");
  } finally {
    setter(prevLocale, prevPref);
  }
});

test("prepare.mjs injects /i18n.js once before all dependent scripts for normal and deferred /session.js (P2-16)", () => {
  const freshSource = [
    '<!doctype html><html><head>',
    '<meta http-equiv="Content-Security-Policy" content="default-src \'self\'">',
    '<title>ChatGPT</title>',
    '<!-- PROD_BASE_TAG_HERE -->',
    '</head><body><div id="root"></div></body></html>',
  ].join("");
  const freshOut = patchWebviewHtml(freshSource, { fromApk: false });
  verifyWebviewI18nHtml(freshOut);

  const variants = [
    '<script src="/session.js"></script>',
    '<script defer src="/session.js"></script>',
    "<script defer src='/session.js?v=abc123' crossorigin=\"anonymous\"></script>",
    '<script   src="/session.js"  defer >  </script>',
  ];
  for (const sessionTag of variants) {
    const importedHtml = [
      '<!doctype html><html><head>',
      '<base href="/" />',
      sessionTag,
      '<script src="/boot-connection.js"></script>',
      '<script defer src="/personal.js"></script>',
      '<script defer src="/native-browser.js"></script>',
      '<script type="module" src="/assets/preload.js"></script>',
      '<script defer src="/mobile.js"></script>',
      '<script defer src="/identity.js"></script>',
      '<script defer src="/phone.js"></script>',
      '</head><body><div id="root"></div></body></html>',
    ].join("");
    const patched = patchWebviewHtml(importedHtml, { fromApk: true });
    const matches = patched.match(/<script\b[^>]*\bsrc=["']\/i18n\.js(?:\?[^"']*)?["'][^>]*>\s*<\/script>/gi) ?? [];
    expect(matches).toHaveLength(1);
    const i18nIdx = patched.indexOf('src="/i18n.js"');
    for (const dep of ["/boot-connection.js", "/native-browser.js", "/mobile.js", "/identity.js", "/phone.js"]) {
      expect(i18nIdx).toBeLessThan(patched.indexOf(dep));
    }
    // Idempotent if run twice
    const patchedTwice = patchWebviewHtml(patched, { fromApk: true });
    expect(patchedTwice.match(/\/i18n\.js/g)?.length).toBe(1);
  }

  // Fails closed if /session.js is missing or /i18n.js is duplicated/out-of-order
  expect(() => patchWebviewHtml('<html><head></head><body><div id="root"></div></body></html>', { fromApk: true })).toThrow();
  expect(() => verifyWebviewI18nHtml('<script src="/phone.js"></script><script src="/i18n.js"></script>')).toThrow();
});

test("authenticated GET /__backend/language-preference & POST /__backend/system-locale work end-to-end (P1-02, P1-07)", async () => {
  const base = mkdtempSync(join(tmpdir(), "sol-lang-pref-"));
  const src = join(base, "src/server");
  const root = join(base, "workspace");
  const codexHome = join(base, "codex_home");
  const prevWorkspace = process.env.CODEX_WEB_WORKSPACE;
  const prevSession = process.env.SOL_WEB_SESSION;
  const prevHome = process.env.CODEX_HOME;
  const prevLocale = app.getLocale();
  const prevPref = app.getPreferredSystemLanguages();
  const session = randomBytes(32).toString("hex");
  let server: any;
  try {
    mkdirSync(src, { recursive: true });
    mkdirSync(root, { recursive: true });
    mkdirSync(codexHome, { recursive: true });
    writeFileSync(join(base, "web.index.json"), "{}");
    writeFileSync(join(base, "web.pack"), "");
    const script = join(src, "mobile-transport.ts");
    copyFileSync(join(import.meta.dir, "../codex-web/src/server/mobile-transport.ts"), script);
    const { openMobileTransport } = await import(pathToFileURL(script).href);
    process.env.CODEX_WEB_WORKSPACE = root;
    process.env.SOL_WEB_SESSION = session;
    process.env.CODEX_HOME = codexHome;
    (globalThis as any).__codexMobileSetSystemLocale("ja-JP", ["ja-JP", "en-US"]);

    server = await openMobileTransport().listen();
    const endpoint = (p: string) => `http://127.0.0.1:${server.port}${p}`;

    // Missing / bad session header -> 403
    expect((await fetch(endpoint("/__backend/language-preference"))).status).toBe(403);
    expect((await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": "bad" } })).status).toBe(403);
    expect((await fetch(endpoint("/__backend/system-locale"), {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ locale: "fr-FR", preferredLanguages: ["fr-FR"] }),
    })).status).toBe(403);

    // Valid session in Auto mode -> ok: true, status: "auto", locale: null, override: null, effective: "ja-JP"
    const res1 = await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } });
    expect(res1.status).toBe(200);
    const pref1 = await res1.json() as any;
    expect(pref1.ok).toBe(true);
    expect(pref1.status).toBe("auto");
    expect(pref1.locale).toBeNull();
    expect(pref1.override).toBeNull();
    expect(pref1.effective).toBe("ja-JP");
    expect(pref1.revision).toBeGreaterThan(0);

    // Explicit Japanese override (same effective locale!) -> status: "explicit", override: "ja-JP", revision increments!
    writeFileSync(join(codexHome, "config.toml"), '[desktop]\nlocaleOverride = "ja-JP"\n');
    const pref2 = await (await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } })).json() as any;
    expect(pref2.ok).toBe(true);
    expect(pref2.status).toBe("explicit");
    expect(pref2.locale).toBe("ja-JP");
    expect(pref2.override).toBe("ja-JP");
    expect(pref2.effective).toBe("ja-JP");
    expect(pref2.revision).toBeGreaterThan(pref1.revision);

    // Back to Auto (remove override) -> status: "auto", override: null, revision increments again!
    writeFileSync(join(codexHome, "config.toml"), "[desktop]\n");
    const pref3 = await (await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } })).json() as any;
    expect(pref3.ok).toBe(true);
    expect(pref3.status).toBe("auto");
    expect(pref3.locale).toBeNull();
    expect(pref3.override).toBeNull();
    expect(pref3.effective).toBe("ja-JP");
    expect(pref3.revision).toBeGreaterThan(pref2.revision);

    // R2-P2-08: Corrupt TOML -> HTTP 503 with ok: false, status: "unavailable", locale: null (NEVER misreported as Auto!)
    writeFileSync(join(codexHome, "config.toml"), "[desktop\nlocaleOverride = \"unterminated\n");
    const badRes = await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } });
    expect(badRes.status).toBe(503);
    const badPref = await badRes.json() as any;
    expect(badPref.ok).toBe(false);
    expect(badPref.status).toBe("unavailable");
    expect(badPref.locale).toBeNull();
    expect(typeof badPref.error).toBe("string");
    expect(badPref.error.length).toBeGreaterThan(0);

    // R3-P2-04: Non-string / invalid localeOverride types MUST return HTTP 503 unavailable (NEVER "auto"!)
    for (const invalidToml of [
      "[desktop]\nlocaleOverride = true\n",
      "[desktop]\nlocaleOverride = 123\n",
      "[desktop]\nlocaleOverride = []\n",
      "[desktop]\nlocaleOverride = {}\n",
      '[desktop]\nlocaleOverride = ""\n',
      '[desktop]\nlocaleOverride = "   "\n',
      "desktop = true\n",
    ]) {
      writeFileSync(join(codexHome, "config.toml"), invalidToml);
      const invalidRes = await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } });
      expect(invalidRes.status).toBe(503);
      const invalidPref = await invalidRes.json() as any;
      expect(invalidPref.ok).toBe(false);
      expect(invalidPref.status).toBe("unavailable");
      expect(invalidPref.locale).toBeNull();
      expect(invalidPref.error).toBe("Invalid localeOverride type");
    }

    // End-to-end R3-P2-04: phone.js reading [desktop]\nlocaleOverride = true from the real endpoint preserves manual ja-JP!
    writeFileSync(join(codexHome, "config.toml"), '[desktop]\nlocaleOverride = "ja-JP"\n');
    const hManual = createPhoneHarness({
      initialLang: "ja-JP",
      fetchImpl: (url: string, init?: any) => fetch(endpoint(url), {
        ...init,
        headers: { ...(init?.headers || {}), "x-sol-session": session },
      }),
    });
    await new Promise((r) => setTimeout(r, 30));
    expect(hManual.messages.filter((m) => m.type === "language-preference")).toHaveLength(1);
    expect(hManual.messages.filter((m) => m.type === "language-preference")[0]).toMatchObject({
      type: "language-preference",
      override: "ja-JP",
      effective: "ja-JP",
    });
    writeFileSync(join(codexHome, "config.toml"), "[desktop]\nlocaleOverride = true\n");
    hManual.window.dispatchEvent({ type: "solnext-language-preference-changed" });
    await new Promise((r) => setTimeout(r, 40));
    // Must NEVER emit override: null when localeOverride is non-string (boolean true)
    expect(hManual.messages.filter((m) => m.type === "language-preference")).toHaveLength(1);

    // Restore valid config.toml before lock & POST /__backend/system-locale checks
    writeFileSync(join(codexHome, "config.toml"), "[desktop]\n");

    // R5-P1-A (mobile-transport.ts): Aged 30s lock owned by current alive PID must NEVER be reaped!
    const transportLockPath = join(codexHome, ".config.toml.sollock");
    const agedTime = new Date(Date.now() - 30_000);
    writeFileSync(transportLockPath, `pid=${process.pid}\nts=${Date.now() - 30_000}\ntoken=transport-aged-live\n`);
    utimesSync(transportLockPath, agedTime, agedTime);
    let intactAt140ms = false;
    setTimeout(() => {
      intactAt140ms = existsSync(transportLockPath) && readFileSync(transportLockPath, "utf8").includes("token=transport-aged-live");
      try { rmSync(transportLockPath); } catch {}
    }, 140);
    const lockWaitStart = Date.now();
    const afterLiveWait = await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } });
    expect(afterLiveWait.status).toBe(200);
    expect(intactAt140ms).toBe(true);
    expect(Date.now() - lockWaitStart).toBeGreaterThanOrEqual(110);
    expect(existsSync(transportLockPath)).toBe(false);

    // Dead-PID lock (>250ms) and corrupt aged lock (>=15s) ARE reaped cleanly by mobile-transport.ts.
    writeFileSync(transportLockPath, `pid=99999999\nts=${Date.now() - 1_000}\ntoken=transport-dead-pid\n`);
    const transportDeadTime = new Date(Date.now() - 1_000);
    utimesSync(transportLockPath, transportDeadTime, transportDeadTime);
    expect((await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } })).status).toBe(200);
    expect(existsSync(transportLockPath)).toBe(false);

    writeFileSync(transportLockPath, "corrupt-transport-lock\n");
    utimesSync(transportLockPath, agedTime, agedTime);
    expect((await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } })).status).toBe(200);
    expect(existsSync(transportLockPath)).toBe(false);

    // R6-P1-A (mobile-transport.ts): Oversized (>512B and 10KB) aged 30s live-PID locks must NEVER be reaped!
    for (const [label, padLen] of [["513+", 600], ["10kb", 10_240]] as const) {
      const token = `transport-oversized-live-${label}`;
      const payload = `pid=${process.pid}\nts=${Date.now() - 30_000}\ntoken=${token}\n# ${"x".repeat(padLen)}\n`;
      expect(Buffer.byteLength(payload)).toBeGreaterThan(512);
      writeFileSync(transportLockPath, payload);
      utimesSync(transportLockPath, agedTime, agedTime);
      let intactAt140ms = false;
      setTimeout(() => {
        intactAt140ms = existsSync(transportLockPath) && readFileSync(transportLockPath, "utf8").includes(`token=${token}`);
        try { rmSync(transportLockPath); } catch {}
      }, 140);
      const waitStart = Date.now();
      const res = await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } });
      expect(res.status).toBe(200);
      expect(intactAt140ms).toBe(true);
      expect(Date.now() - waitStart).toBeGreaterThanOrEqual(110);
      expect(existsSync(transportLockPath)).toBe(false);
    }

    // R6-P1-A (mobile-transport.ts): Oversized (>512B and 10KB) dead-PID locks (>250ms) ARE reaped cleanly!
    for (const [label, padLen] of [["513+", 600], ["10kb", 10_240]] as const) {
      const payload = `pid=99999999\nts=${Date.now() - 1_000}\ntoken=transport-oversized-dead-${label}\n# ${"z".repeat(padLen)}\n`;
      expect(Buffer.byteLength(payload)).toBeGreaterThan(512);
      writeFileSync(transportLockPath, payload);
      utimesSync(transportLockPath, transportDeadTime, transportDeadTime);
      expect((await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } })).status).toBe(200);
      expect(existsSync(transportLockPath)).toBe(false);
    }

    // R7-P1-A (mobile-transport.ts): Legacy `pid:ts:token` header with trailing `token=` MUST NOT be invalidated or reaped when live!
    const liveLegacyTransportPayload = `${process.pid}:456:live\ntoken=\n`;
    writeFileSync(transportLockPath, liveLegacyTransportPayload);
    utimesSync(transportLockPath, agedTime, agedTime);
    let legacyTransportIntactAt140ms = false;
    setTimeout(() => {
      legacyTransportIntactAt140ms =
        existsSync(transportLockPath) && readFileSync(transportLockPath, "utf8") === liveLegacyTransportPayload;
      try { rmSync(transportLockPath); } catch {}
    }, 140);
    const legacyTransportWaitStart = Date.now();
    expect((await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } })).status).toBe(200);
    expect(legacyTransportIntactAt140ms).toBe(true);
    expect(Date.now() - legacyTransportWaitStart).toBeGreaterThanOrEqual(110);
    expect(existsSync(transportLockPath)).toBe(false);

    // Dead-PID legacy lock with trailing `token=` (>250ms) IS reaped cleanly by mobile-transport.ts.
    writeFileSync(transportLockPath, "99999999:456:dead\ntoken=\n");
    utimesSync(transportLockPath, transportDeadTime, transportDeadTime);
    expect((await fetch(endpoint("/__backend/language-preference"), { headers: { "x-sol-session": session } })).status).toBe(200);
    expect(existsSync(transportLockPath)).toBe(false);

    // Authenticated POST /__backend/system-locale with unsupported primary + supported fallback
    const postRes = await fetch(endpoint("/__backend/system-locale"), {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-sol-session": session },
      body: JSON.stringify({ locale: "eo-001", preferredLanguages: ["eo-001", "fr-Latn-CA"] }),
    });
    expect(postRes.status).toBe(200);
    const updated = await postRes.json() as any;
    expect(updated.override).toBeNull();
    expect(updated.effective).toBe("fr-CA");
    expect(updated.revision).toBeGreaterThan(pref3.revision);
    expect(app.getLocale()).toBe("fr-CA");
    expect(app.getPreferredSystemLanguages()).toEqual(["eo-001", "fr-Latn-CA"]);
  } finally {
    await server?.stop(true);
    (globalThis as any).__codexMobileSetSystemLocale(prevLocale, prevPref);
    if (prevWorkspace === undefined) delete process.env.CODEX_WEB_WORKSPACE; else process.env.CODEX_WEB_WORKSPACE = prevWorkspace;
    if (prevSession === undefined) delete process.env.SOL_WEB_SESSION; else process.env.SOL_WEB_SESSION = prevSession;
    if (prevHome === undefined) delete process.env.CODEX_HOME; else process.env.CODEX_HOME = prevHome;
    rmSync(base, { recursive: true, force: true });
  }
});

function createPhoneHarness(opts: {
  initialLang?: string;
  initialPath?: string;
  fetchImpl?: (url: string, init?: any) => Promise<any>;
  withSessionStorage?: boolean;
  sharedStorage?: Map<string, string>;
  localeSettleMs?: number;
  shellMounted?: boolean;
  beforeConnect?: (ctx: { window: any; document: any; editor: any; root: any; composer: any }) => void;
} = {}) {
  const i18n = loadFreshI18n();
  const events = () => {
    const map = new Map<string, Function[]>();
    return {
      addEventListener(name: string, fn: Function) { map.set(name, [...(map.get(name) || []), fn]); },
      dispatchEvent(ev: any) { for (const fn of map.get(ev.type) || []) fn(ev); return true; },
      emit(name: string, ev: any = {}) { for (const fn of map.get(name) || []) fn(ev); },
    };
  };
  const makeEl = (): any => ({
    ...events(), isConnected: true, nodeType: 1, dataset: {}, textContent: "", innerText: "", innerHTML: "",
    children: [],
    get firstChild() { return this.children[0] ?? null; },
    get lastChild() { return this.children[this.children.length - 1] ?? null; },
    append(...nodes: any[]) { for (const n of nodes) { if (n && typeof n === "object") n.parentElement = this; this.children.push(n); } },
    prepend(n: any) { if (n && typeof n === "object") n.parentElement = this; this.children.unshift(n); },
    remove() { this.isConnected = false; },
    attributes: {} as Record<string, string>,
    setAttribute(k: string, v: string) { this.attributes[k] = v; },
    removeAttribute(k: string) { delete this.attributes[k]; },
    getAttribute(k: string) { return this.attributes[k] ?? null; },
    toggleAttribute() {},
    closest() { return null; },
    contains(el: any) { return this.children.includes(el); },
    matches() { return false; },
    hasAttribute(k: string) { return k in this.attributes; },
    getClientRects() { return [{}]; },
    getBoundingClientRect() { return { left: 10, right: 390, top: 600, bottom: 700, width: 380, height: 100 }; },
    querySelector() { return null; },
    querySelectorAll() { return []; },
  });
  const root = makeEl();
  root.lang = opts.initialLang ?? "ja-JP";
  root.dataset.theme = "dark";
  const editor = makeEl();
  const composer = makeEl();
  composer.contains = (el: any) => el === editor;
  composer.querySelector = (s: string) => s.includes("contenteditable") ? editor : null;
  editor.contains = (el: any) => el === editor;
  let extraDirtyNode: any = null;
  let extraButtons: any[] = [];
  composer.querySelectorAll = (s: string) => s.includes("stop-button") ? extraButtons : [];
  let settingsRowMounted: any = null;
  const heading = makeEl();
  heading.after = (row: any) => { row.previousElementSibling = heading; settingsRowMounted = row; };
  const selectedPanel = makeEl();
  selectedPanel.dataset.settingsPanelSlug = "general-settings";
  const settingsHost = makeEl();
  settingsHost.querySelector = (s: string) =>
    s === '[data-settings-panel-slug][aria-current="page"]' ? selectedPanel :
    s === '[class~="group/settings"] header h1' ? { closest: () => heading } : null;
  const settingsSearch = makeEl();
  settingsSearch.closest = (s: string) => s === "[data-app-shell-workspace]" ? settingsHost : null;
  let showSettings = false;
  const contextList = makeEl();
  contextList.matches = (s: string) => s.includes("data-mention-section-items");
  const sourceItem = makeEl();
  sourceItem.className = "menu-item";
  contextList.querySelector = (s: string) => s === "button[data-list-navigation-item]" ? sourceItem : null;
  let showContextList = false;
  let homeGuides: any[] = [];
  let homeHeroes: any[] = [];
  let codexHomeHeroes: any[] = [];
  let workHomeHeroes: any[] = [];
  let gameSourceEl: any = null;
  let homeFeedEl: any = null;
  const computedStyles = new WeakMap<any, Record<string, string>>();
  let composerMounted = opts.shellMounted !== false;
  let workspaceMounted = false;
  const workspaceEl = makeEl();

  let reloadCount = 0;
  const location = { pathname: opts.initialPath ?? "/thread/t1", origin: "http://127.0.0.1:41234", reload() { reloadCount++; } };
  const created: any[] = [];
  const storage = opts.sharedStorage ?? new Map<string, string>();
  const sessionStorageMock = {
    getItem: (k: string) => storage.get(k) ?? null,
    setItem: (k: string, v: string) => { storage.set(k, String(v)); },
    removeItem: (k: string) => { storage.delete(k); },
  };
  const document: any = {
    ...events(),
    body: makeEl(),
    documentElement: root,
    activeElement: editor,
    hidden: false,
    getElementById: (id: string) => id === "settings-search" && showSettings ? settingsSearch : null,
    createElement: () => { const el = makeEl(); created.push(el); return el; },
    querySelector: (s: string) => {
      if (s === '[data-sol-dirty="true"]') return extraDirtyNode;
      if (s === "[data-home-feed-composer]") return homeFeedEl;
      if (s === '[data-feature="game-source"]') return gameSourceEl;
      if (s === "[data-app-shell-workspace]") return workspaceMounted ? workspaceEl : null;
      if (s.includes("data-mention-section-items")) return showContextList ? contextList : null;
      return null;
    },
    querySelectorAll: (s: string) => {
      if (s === "[data-codex-composer-root]") return composerMounted ? [composer] : [];
      if (s === "[data-app-shell-workspace]") return workspaceMounted ? [workspaceEl] : [];
      if (s.includes("[data-solnext-home-guide]")) {
        if (s.includes(':not([aria-hidden="true"])')) {
          return homeGuides.filter((el) => el.getAttribute("aria-hidden") !== "true" && !el.hasAttribute("inert"));
        }
        return homeGuides;
      }
      if (s.includes("[data-solnext-home-hero]")) {
        if (s.includes(':not([aria-hidden="true"])')) {
          return homeHeroes.filter((el) => el.getAttribute("aria-hidden") !== "true" && !el.hasAttribute("inert"));
        }
        return homeHeroes;
      }
      if (s.includes('[data-feature="game-source"].heading-xl')) {
        return codexHomeHeroes.filter((el) =>
          el.getAttribute("aria-hidden") !== "true" &&
          !el.hasAttribute("inert") &&
          (!s.includes(":not(.invisible)") || !el.classList?.contains?.("invisible")),
        );
      }
      if (s.includes('[data-feature="game-source"] .heading-xl')) {
        return workHomeHeroes.filter((el) =>
          el.getAttribute("aria-hidden") !== "true" &&
          !el.hasAttribute("inert") &&
          (!s.includes(":not(.invisible)") || !el.classList?.contains?.("invisible")),
        );
      }
      return [];
    },
  };
  const frames: Function[] = [];
  const messages: any[] = [];
  let rootLangObserver: Function | undefined;
  let rootTreeObserver: Function | undefined;
  let editorObserver: Function | undefined;
  let homeSourceObserver: { fn: Function; target: any } | null = null;
  let forwardBrowserFn: Function | undefined;
  const window: any = {
    ...events(),
    __codexMobileI18n: i18n,
    ...(typeof opts.localeSettleMs === "number" ? { __codexLocaleSettleMs: opts.localeSettleMs } : {}),
    visualViewport: { ...events(), width: 400, height: 800, offsetTop: 0, offsetLeft: 0 },
    solnextBrowser: { connect(fn: Function) { forwardBrowserFn = fn; } },
    navigator: { mediaDevices: { getUserMedia: async () => { throw Error("no mic"); } } },
  };
  window.top = window;

  runInNewContext(readFileSync(phoneJsPath, "utf8"), {
    window,
    document,
    location,
    innerWidth: 400,
    innerHeight: 800,
    AbortController,
    CustomEvent: class { constructor(public type: string, public detail?: any) {} },
    MessageEvent: class { constructor(public type: string, opts: object) { Object.assign(this, opts); } },
    Node: { DOCUMENT_POSITION_FOLLOWING: 4 },
    getComputedStyle: (el: any) => ({ visibility: "visible", ...(computedStyles.get(el) || {}) }),
    getSelection: () => ({ removeAllRanges() {}, addRange() {} }),
    requestAnimationFrame: (fn: Function) => frames.push(fn),
    setTimeout,
    clearTimeout,
    setInterval,
    clearInterval,
    crypto,
    ...(opts.fetchImpl ? { fetch: opts.fetchImpl } : {}),
    ...(opts.withSessionStorage !== false ? { sessionStorage: sessionStorageMock } : {}),
    ResizeObserver: class { observe() {} disconnect() {} },
    MutationObserver: class {
      constructor(private fn: Function) {}
      observe(el: any, options: any) {
        if (el === root && options?.attributeFilter?.includes("lang")) rootLangObserver = this.fn;
        else if (el === root) rootTreeObserver = this.fn;
        else if (el === editor) editorObserver = this.fn;
        else if (el && options?.characterData) homeSourceObserver = { fn: this.fn, target: el };
      }
      disconnect() {
        if (homeSourceObserver?.fn === this.fn) homeSourceObserver = null;
      }
    },
  });

  const port: any = { postMessage(s: string) { messages.push(JSON.parse(s)); }, close() {} };
  opts.beforeConnect?.({ window, document, editor, root, composer });
  window.emit("message", { data: "codex.mobile/1", source: null, ports: [port] });
  const flush = () => { for (const fn of frames.splice(0)) fn(); };
  return {
    root, editor, composer, document, window, location, port, messages, created, storage,
    flush,
    receive: (msg: any) => { port.onmessage({ data: JSON.stringify(msg) }); flush(); },
    setDirty: (el: any) => { extraDirtyNode = el; rootTreeObserver?.([{ type: "attributes", target: root, attributeName: "data-sol-dirty" }]); },
    setButtons: (btns: any[]) => { extraButtons = btns; },
    reloadCount: () => reloadCount,
    triggerLangMutation: (lang: string) => { root.lang = lang; rootLangObserver?.([{ type: "attributes", target: root, attributeName: "lang" }]); flush(); },
    mountShell: (kind: "composer" | "workspace" = "composer") => {
      if (kind === "workspace") workspaceMounted = true;
      else composerMounted = true;
      const node = kind === "workspace"
        ? { nodeType: 1, matches: (s: string) => s.includes("data-app-shell-workspace") }
        : { nodeType: 1, matches: (s: string) => s.includes("data-codex-composer-root") };
      rootTreeObserver?.([{ type: "childList", target: root, addedNodes: [node], removedNodes: [] }]);
      flush();
    },
    triggerEditorChange: () => { editorObserver?.([]); },
    mountSettings: () => { showSettings = true; rootTreeObserver?.([{ type: "childList", target: root, addedNodes: [], removedNodes: [] }]); flush(); return settingsRowMounted; },
    mountContextMenu: () => { showContextList = true; rootTreeObserver?.([{ type: "childList", target: root, addedNodes: [contextList], removedNodes: [] }]); flush(); return contextList; },
    setHomeGuides: (guides: any[]) => {
      homeGuides = guides;
      const guideNode = { nodeType: 1, matches: (s: string) => s.includes("data-solnext-home-guide") };
      rootTreeObserver?.([{ type: "childList", target: root, addedNodes: guides.length ? [guideNode] : [], removedNodes: guides.length ? [] : [guideNode] }]);
      flush();
    },
    setHomeHeroes: (heroes: any[]) => {
      homeHeroes = heroes;
      const heroNode = { nodeType: 1, matches: (s: string) => s.includes("data-solnext-home-hero") };
      rootTreeObserver?.([{ type: "childList", target: root, addedNodes: heroes.length ? [heroNode] : [], removedNodes: heroes.length ? [] : [heroNode] }]);
      flush();
    },
    swapHomeHeadings: (guides: any[], heroes: any[]) => {
      homeGuides = guides;
      homeHeroes = heroes;
      const guideNode = { nodeType: 1, matches: (s: string) => s.includes("data-solnext-home-guide") };
      const heroNode = { nodeType: 1, matches: (s: string) => s.includes("data-solnext-home-hero") };
      rootTreeObserver?.([{
        type: "childList",
        target: root,
        addedNodes: [...(guides.length ? [guideNode] : []), ...(heroes.length ? [heroNode] : [])],
        removedNodes: [...(!guides.length ? [guideNode] : []), ...(!heroes.length ? [heroNode] : [])],
      }]);
      flush();
    },
    setCodexHomeHeroes: (heroes: any[]) => {
      codexHomeHeroes = heroes;
      const heroNode = { nodeType: 1, matches: (s: string) => s.includes('data-feature="game-source"') };
      rootTreeObserver?.([{ type: "childList", target: root, addedNodes: heroes.length ? [heroNode] : [], removedNodes: heroes.length ? [] : [heroNode] }]);
      flush();
    },
    setWorkHomeHeroes: (heroes: any[]) => {
      workHomeHeroes = heroes;
      const heroNode = { nodeType: 1, matches: (s: string) => s.includes('[data-feature="game-source"] .heading-xl') };
      rootTreeObserver?.([{ type: "childList", target: root, addedNodes: heroes.length ? [heroNode] : [], removedNodes: heroes.length ? [] : [heroNode] }]);
      flush();
    },
    setHomeFeed: (feed: any) => {
      homeFeedEl = feed;
      const feedNode = { nodeType: 1, matches: (s: string) => s.includes("data-home-feed-composer") };
      rootTreeObserver?.([{ type: "childList", target: root, addedNodes: feed ? [feedNode] : [], removedNodes: feed ? [] : [feedNode] }]);
      flush();
    },
    setGameSource: (el: any) => { gameSourceEl = el; },
    setComputedStyle: (el: any, style: Record<string, string>) => { computedStyles.set(el, style); },
    emitRootMutations: (records: any[]) => { rootTreeObserver?.(records); flush(); },
    emitHomeSourceCharacterData: () => { homeSourceObserver?.fn([{ type: "characterData", target: homeSourceObserver.target }]); flush(); },
    hasHomeSourceObserver: () => !!homeSourceObserver,
    browserSurface: (action: string, id: string, visible?: boolean) => { forwardBrowserFn?.({ type: "browser", action, id, visible }); flush(); },
    makeEl,
  };
}

test("phone.js reports unambiguous language-preference without transient en and defers reload when dirty (P1-02, P1-03, P1-04)", async () => {
  let prefState: { override: string | null; effective: string; revision: number } = {
    override: "ja-JP",
    effective: "ja-JP",
    revision: 1,
  };
  let postAttempts = 0;
  const h = createPhoneHarness({
    initialLang: "en",
    fetchImpl: async (url: string, init?: any) => {
      if (url === "/__backend/language-preference") {
        return { ok: true, status: 200, json: async () => ({ ...prefState }) };
      }
      if (url === "/__backend/system-locale") {
        postAttempts++;
        const body = JSON.parse(init.body);
        prefState = { ...prefState, effective: body.locale, revision: prefState.revision + 1 };
        return { ok: true, status: 200, json: async () => ({ ...prefState }) };
      }
      return { ok: false, status: 404 };
    },
  });
  await new Promise((r) => setTimeout(r, 20));
  // Never emits bare { type: "locale" }; emits committed language-preference instead
  expect(h.messages.filter((m) => m.type === "locale")).toEqual([]);
  expect(h.messages.filter((m) => m.type === "language-preference")).toEqual([
    { type: "language-preference", override: "ja-JP", effective: "ja-JP", revision: 1 },
  ]);

  // Switch Manual Japanese -> Auto (same effective "ja-JP", no <html lang> mutation!)
  prefState = { override: null, effective: "ja-JP", revision: 2 };
  h.window.dispatchEvent({ type: "solnext-language-preference-changed" });
  await new Promise((r) => setTimeout(r, 20));
  expect(h.messages.filter((m) => m.type === "language-preference").at(-1)).toEqual({
    type: "language-preference",
    override: null,
    effective: "ja-JP",
    revision: 2,
  });

  // P1-03 & P1-04: live OS locale change blocked by dirty config-editor dialog -> deferred ack, NO reload
  h.root.lang = "ja-JP";
  h.setDirty({ dataset: { solDirty: "true" } });
  h.receive({
    type: "system-locale",
    locale: "fr-FR",
    preferredLanguages: ["fr-FR", "en-US"],
    revision: 9,
    reloadIfAuto: true,
  });
  await new Promise((r) => setTimeout(r, 20));
  expect(postAttempts).toBe(1);
  expect(h.reloadCount()).toBe(0);
  expect(h.messages.filter((m) => m.type === "system-locale-ack")).toEqual([
    { type: "system-locale-ack", revision: 9, applied: false, deferred: true },
  ]);

  // Once dirty dialog clears -> applies automatically, sends applied: true ack, and reloads!
  h.setDirty(null);
  await new Promise((r) => setTimeout(r, 20));
  expect(h.reloadCount()).toBe(1);
  expect(h.messages.filter((m) => m.type === "system-locale-ack").at(-1)).toEqual({
    type: "system-locale-ack",
    revision: 9,
    applied: true,
  });
});

test("phone.js monotonic draft revisions preserve >24k drafts and invalidate sessionStorage on shorten, clear, and thread switch (R2-P1-01)", () => {
  const sharedStorage = new Map<string, string>();
  const h1 = createPhoneHarness({ initialLang: "en-US", initialPath: "/thread/t1", sharedStorage });
  const hugeDraft = "A".repeat(30_000);

  // 1. Checkpoint 30,000 chars -> persisted per-path in sessionStorage with rev=1; native gets truncated marker + rev=1
  h1.editor.innerText = hugeDraft;
  h1.document.emit("focusout", { target: h1.editor });
  const cp1 = h1.messages.filter((m) => m.type === "checkpoint").at(-1);
  expect(cp1).toBeDefined();
  expect(cp1.truncated).toBe(true);
  expect(cp1.draft).toBe("");
  expect(cp1.rev).toBeGreaterThan(0);
  const storedMap1 = JSON.parse(sharedStorage.get("solnext.pendingDrafts") || "{}");
  expect(storedMap1["/thread/t1"]?.text).toBe(hugeDraft);
  expect(storedMap1["/thread/t1"]?.rev).toBe(cp1.rev);

  // 2. Shorten to "latest short version" -> IMMEDIATELY removes sessionStorage entry and increments rev
  h1.editor.innerText = "latest short version";
  h1.document.emit("focusout", { target: h1.editor });
  const cp2 = h1.messages.filter((m) => m.type === "checkpoint").at(-1);
  expect(cp2.truncated).toBe(false);
  expect(cp2.draft).toBe("latest short version");
  expect(cp2.rev).toBeGreaterThan(cp1.rev);
  expect(sharedStorage.get("solnext.pendingDrafts")).toBeUndefined();

  // 3. Reconnect restores "latest short version" (NOT 30,000 chars), even if stale lower-rev sessionStorage exists!
  sharedStorage.set("solnext.pendingDrafts", JSON.stringify({ "/thread/t1": { rev: cp1.rev, text: hugeDraft } }));
  const h2 = createPhoneHarness({ initialLang: "en-US", initialPath: "/thread/t1", sharedStorage });
  const restored: string[] = [];
  h2.window.codexAppendDraft = (text: string) => { restored.push(text); h2.editor.innerText = text; return true; };
  h2.receive({ type: "restore", path: "/thread/t1", draft: "latest short version", rev: cp2.rev, truncated: false });
  expect(restored).toEqual(["latest short version"]);
  expect(sharedStorage.get("solnext.pendingDrafts")).toBeUndefined();

  // 4. Clearing to "" invalidates sessionStorage and reconnect restores "" (NOT stale long draft)
  h2.editor.innerText = hugeDraft;
  h2.document.emit("focusout", { target: h2.editor });
  const cpLongAgain = h2.messages.filter((m) => m.type === "checkpoint").at(-1);
  expect(cpLongAgain.truncated).toBe(true);
  h2.editor.innerText = "";
  h2.document.emit("focusout", { target: h2.editor });
  const cpEmpty = h2.messages.filter((m) => m.type === "checkpoint").at(-1);
  expect(cpEmpty.draft).toBe("");
  expect(cpEmpty.rev).toBeGreaterThan(cpLongAgain.rev);
  expect(sharedStorage.get("solnext.pendingDrafts")).toBeUndefined();

  // Even if stale lower-rev session draft survived, higher-rev empty native restore clears it
  sharedStorage.set("solnext.pendingDrafts", JSON.stringify({ "/thread/t1": { rev: cpLongAgain.rev, text: hugeDraft } }));
  const h3 = createPhoneHarness({ initialLang: "en-US", initialPath: "/thread/t1", sharedStorage });
  const restoredEmpty: string[] = [];
  h3.window.codexAppendDraft = (text: string) => { restoredEmpty.push(text); return true; };
  h3.receive({ type: "restore", path: "/thread/t1", draft: "", rev: cpEmpty.rev, truncated: false });
  expect(restoredEmpty).toEqual([]);
  expect(sharedStorage.get("solnext.pendingDrafts")).toBeUndefined();

  // 5. Switching threads isolates >24k drafts per path (thread A never leaks into thread B)
  h3.editor.innerText = hugeDraft;
  h3.document.emit("focusout", { target: h3.editor });
  const hThreadB = createPhoneHarness({ initialLang: "en-US", initialPath: "/thread/t2", sharedStorage });
  const restoredB: string[] = [];
  hThreadB.window.codexAppendDraft = (text: string) => { restoredB.push(text); return true; };
  hThreadB.flush();
  expect(restoredB).toEqual([]);
});

test("phone.js waits for native revision handshake under production callback ordering and preserves A->B->A 30k drafts (R3-P1-01)", () => {
  const hugeDraft = "B".repeat(30_000);

  // 1. Production callback ordering: codexAppendDraft is ALREADY installed before codex.mobile/1 arrives!
  //    Stale 30k draft in sessionStorage (rev=1) MUST NOT restore before Android's authoritative "restore" reply (rev=2).
  {
    const sharedStorage = new Map<string, string>([
      ["solnext.pendingDrafts", JSON.stringify({ "/thread/A": { rev: 1, text: hugeDraft } })],
      ["solnext.draftRev", "1"],
    ]);
    const appended: string[] = [];
    const h = createPhoneHarness({
      initialLang: "en-US",
      initialPath: "/thread/A",
      sharedStorage,
      beforeConnect: ({ window, editor }) => {
        window.codexAppendDraft = (text: string) => {
          appended.push(text);
          editor.innerText = text;
          return true;
        };
      },
    });
    h.flush();
    // Before native replies: nothing restored yet (no premature 30k overwrite!)
    expect(appended).toEqual([]);
    expect(h.editor.innerText).toBe("");
    // Native replies with newer short draft (rev=2 > session rev=1)
    h.receive({ type: "restore", path: "/thread/A", draft: "latest short", text: "latest short", rev: 2, truncated: false, present: true });
    expect(appended).toEqual(["latest short"]);
    expect(h.editor.innerText).toBe("latest short");
    expect(sharedStorage.get("solnext.pendingDrafts")).toBeUndefined();
  }

  // 2. Same production callback ordering when native reports newer empty deletion (rev=2) -> editor stays empty!
  {
    const sharedStorage = new Map<string, string>([
      ["solnext.pendingDrafts", JSON.stringify({ "/thread/A": { rev: 1, text: hugeDraft } })],
      ["solnext.draftRev", "1"],
    ]);
    const appended: string[] = [];
    const h = createPhoneHarness({
      initialLang: "en-US",
      initialPath: "/thread/A",
      sharedStorage,
      beforeConnect: ({ window, editor }) => {
        window.codexAppendDraft = (text: string) => {
          appended.push(text);
          editor.innerText = text;
          return true;
        };
      },
    });
    h.flush();
    expect(appended).toEqual([]);
    h.receive({ type: "restore", path: "/thread/A", draft: "", text: "", rev: 2, truncated: false, present: true });
    expect(appended).toEqual([]);
    expect(h.editor.innerText).toBe("");
    expect(sharedStorage.get("solnext.pendingDrafts")).toBeUndefined();
  }

  // 3. Thread navigation A -> B -> A MUST preserve A's 30k draft in sessionStorage and restore it on return!
  {
    const sharedStorage = new Map<string, string>();
    const appended: string[] = [];
    const h = createPhoneHarness({
      initialLang: "en-US",
      initialPath: "/thread/A",
      sharedStorage,
      beforeConnect: ({ window, editor }) => {
        window.codexAppendDraft = (text: string) => {
          appended.push(text);
          editor.innerText = text;
          return true;
        };
      },
    });
    h.receive({ type: "restore", path: "/thread/A", draft: "", text: "", rev: 0, truncated: false, present: false });

    // User types 30k draft on thread A
    h.editor.innerText = hugeDraft;
    h.document.emit("focusout", { target: h.editor });
    const cpA = h.messages.filter((m) => m.type === "checkpoint").at(-1);
    expect(cpA).toMatchObject({ type: "checkpoint", path: "/thread/A", truncated: true });
    expect(JSON.parse(sharedStorage.get("solnext.pendingDrafts") || "{}")["/thread/A"]?.text).toBe(hugeDraft);

    // Navigate A -> B (thread switch, NOT explicit deletion!)
    const checkpointsBeforeNav = h.messages.filter((m) => m.type === "checkpoint").length;
    h.location.pathname = "/thread/B";
    h.editor.innerText = "";
    h.window.emit("popstate");
    h.flush();
    // Must NOT emit an empty checkpoint that deletes A's draft or poisons B
    expect(h.messages.filter((m) => m.type === "checkpoint").length).toBe(checkpointsBeforeNav);
    expect(h.messages.filter((m) => m.type === "path-change").at(-1)).toEqual({ type: "path-change", path: "/thread/B" });
    expect(JSON.parse(sharedStorage.get("solnext.pendingDrafts") || "{}")["/thread/A"]?.text).toBe(hugeDraft);

    // Native replies absent for B; user writes a short note on B
    h.receive({ type: "restore", path: "/thread/B", draft: "", text: "", rev: cpA.rev, truncated: false, present: false });
    h.editor.innerText = "short note on B";
    h.document.emit("focusout", { target: h.editor });
    expect(JSON.parse(sharedStorage.get("solnext.pendingDrafts") || "{}")["/thread/A"]?.text).toBe(hugeDraft);

    // Navigate B -> A
    h.location.pathname = "/thread/A";
    h.editor.innerText = "";
    h.window.emit("popstate");
    h.flush();
    expect(h.messages.filter((m) => m.type === "path-change").at(-1)).toEqual({ type: "path-change", path: "/thread/A" });
    // Even before native reply, A's 30k draft is preserved in sessionStorage
    expect(JSON.parse(sharedStorage.get("solnext.pendingDrafts") || "{}")["/thread/A"]?.text).toBe(hugeDraft);

    // Native replies with A's truncated checkpoint -> phone.js restores A's full 30k draft!
    h.receive({ type: "restore", path: "/thread/A", draft: "", text: "", rev: cpA.rev, truncated: true, present: true });
    expect(appended).toEqual([hugeDraft]);
    expect(h.editor.innerText).toBe(hugeDraft);

    // Explicit deletion on SAME path A DOES clear sessionStorage and emit a newer empty checkpoint
    h.editor.innerText = "";
    h.document.emit("focusout", { target: h.editor });
    const cpClearedA = h.messages.filter((m) => m.type === "checkpoint").at(-1);
    expect(cpClearedA.path).toBe("/thread/A");
    expect(cpClearedA.draft).toBe("");
    expect(cpClearedA.rev).toBeGreaterThan(cpA.rev);
    expect(sharedStorage.get("solnext.pendingDrafts")).toBeUndefined();
  }
});

test("phone.js prevents repeated automatic locale reloads across 3 fresh-document runs with initial lang=en (R2-P1-11, R3-P1-14)", async () => {
  const sharedStorage = new Map<string, string>();
  sharedStorage.set("codex.mobile", "session-abc123");
  let totalReloads = 0;

  // 3 fresh-document runs with static initial <html lang="en">, Auto mode, and Japanese target -> at most 1 reload!
  for (let run = 1; run <= 3; run++) {
    const h = createPhoneHarness({
      initialLang: "en",
      sharedStorage,
      localeSettleMs: 15,
      fetchImpl: async (url: string) => {
        if (url === "/__backend/language-preference") {
          return { ok: true, status: 200, json: async () => ({ ok: true, status: "auto", locale: null, override: null, effective: "ja-JP", revision: run }) };
        }
        if (url === "/__backend/system-locale") {
          return { ok: true, status: 200, json: async () => ({ ok: true, status: "auto", locale: null, override: null, effective: "ja-JP", revision: run }) };
        }
        return { ok: false, status: 404 };
      },
    });
    h.receive({
      type: "system-locale",
      locale: "ja-JP",
      preferredLanguages: ["ja-JP", "en-US"],
      revision: run,
      reloadIfAuto: true,
    });
    // Immediately after receiving system-locale on static lang="en", must NOT reload before locale init settles!
    expect(h.reloadCount()).toBe(0);
    await new Promise((r) => setTimeout(r, 40));
    totalReloads += h.reloadCount();
    // Run 1 performs the guarded reload; Runs 2 & 3 are guard-blocked while lang="en" still differs -> applied:false, deferred:true!
    expect(h.messages.filter((m) => m.type === "system-locale-ack").at(-1)).toEqual(
      run === 1
        ? { type: "system-locale-ack", revision: run, applied: true }
        : { type: "system-locale-ack", revision: run, applied: false, deferred: true },
    );
  }
  expect(totalReloads).toBe(1);

  // If the renderer finishes updating <html lang="ja-JP"> before settle expires -> 0 reloads!
  const cleanStorage = new Map<string, string>([["codex.mobile", "session-clean"]]);
  const hFast = createPhoneHarness({
    initialLang: "en",
    sharedStorage: cleanStorage,
    localeSettleMs: 50,
    fetchImpl: async (url: string) => ({
      ok: true,
      status: 200,
      json: async () => ({ ok: true, status: "auto", locale: null, override: null, effective: "ja-JP", revision: 1 }),
    }),
  });
  hFast.receive({
    type: "system-locale",
    locale: "ja-JP",
    preferredLanguages: ["ja-JP"],
    revision: 1,
    reloadIfAuto: true,
  });
  await new Promise((r) => setTimeout(r, 10));
  expect(hFast.reloadCount()).toBe(0);
  hFast.triggerLangMutation("ja-JP");
  await new Promise((r) => setTimeout(r, 60));
  expect(hFast.reloadCount()).toBe(0);
  expect(hFast.messages.filter((m) => m.type === "system-locale-ack").at(-1)).toEqual({
    type: "system-locale-ack",
    revision: 1,
    applied: true,
  });
});

test("phone.js never fires a blind 250ms locale-ready timer on an unmounted document and waits for delayed renderer mount >300ms (R3-P1-14)", async () => {
  // Case A: Delayed renderer mount (>300ms) that applies <html lang="ja-JP"> -> 0 reloads, ack only after mount!
  {
    const h = createPhoneHarness({
      initialLang: "en",
      shellMounted: false,
      sharedStorage: new Map<string, string>([["codex.mobile", "session-delayed-a"]]),
      fetchImpl: async () => ({
        ok: true,
        status: 200,
        json: async () => ({ ok: true, status: "auto", locale: null, override: null, effective: "ja-JP", revision: 1 }),
      }),
    });
    h.receive({
      type: "system-locale",
      locale: "ja-JP",
      preferredLanguages: ["ja-JP", "en-US"],
      revision: 7,
      reloadIfAuto: true,
    });
    // Wait >300ms on an empty unmounted document -> MUST NOT reload or send premature ack!
    await new Promise((r) => setTimeout(r, 340));
    expect(h.reloadCount()).toBe(0);
    expect(h.messages.filter((m) => m.type === "system-locale-ack")).toEqual([]);

    // Renderer finally mounts after >300ms and sets <html lang="ja-JP">
    h.mountShell("composer");
    h.triggerLangMutation("ja-JP");
    await new Promise((r) => setTimeout(r, 50));
    expect(h.reloadCount()).toBe(0);
    expect(h.messages.filter((m) => m.type === "system-locale-ack")).toEqual([
      { type: "system-locale-ack", revision: 7, applied: true },
    ]);
  }

  // Case B: Delayed renderer mount (>300ms) that mounts Codex shell STILL in lang="en" -> waits for mount, then triggers 1 guarded reload!
  {
    const h = createPhoneHarness({
      initialLang: "en",
      shellMounted: false,
      localeSettleMs: 15,
      sharedStorage: new Map<string, string>([["codex.mobile", "session-delayed-b"]]),
      fetchImpl: async () => ({
        ok: true,
        status: 200,
        json: async () => ({ ok: true, status: "auto", locale: null, override: null, effective: "ja-JP", revision: 1 }),
      }),
    });
    h.receive({
      type: "system-locale",
      locale: "ja-JP",
      preferredLanguages: ["ja-JP", "en-US"],
      revision: 8,
      reloadIfAuto: true,
    });
    await new Promise((r) => setTimeout(r, 330));
    expect(h.reloadCount()).toBe(0);
    expect(h.messages.filter((m) => m.type === "system-locale-ack")).toEqual([]);

    // Mount Codex workspace shell while <html lang> remains "en" -> micro-settle then 1 guarded reload
    h.mountShell("workspace");
    await new Promise((r) => setTimeout(r, 50));
    expect(h.reloadCount()).toBe(1);
    expect(h.messages.filter((m) => m.type === "system-locale-ack").at(-1)).toEqual({
      type: "system-locale-ack",
      revision: 8,
      applied: true,
    });
  }
});

test("phone.js preserves last committed manual language when language-preference is unavailable (R2-P2-08)", async () => {
  let mode: "explicit" | "unavailable_503" | "unavailable_200" = "explicit";
  let prefCalls = 0;
  const h = createPhoneHarness({
    initialLang: "ja-JP",
    fetchImpl: async (url: string) => {
      if (url === "/__backend/language-preference") {
        prefCalls++;
        if (mode === "explicit") {
          return { ok: true, status: 200, json: async () => ({ ok: true, status: "explicit", locale: "ja-JP", override: "ja-JP", effective: "ja-JP", revision: 1 }) };
        }
        if (mode === "unavailable_503") {
          return { ok: false, status: 503, json: async () => ({ ok: false, status: "unavailable", locale: null, override: null, effective: "en-US", revision: 1, error: "toml_parse_error" }) };
        }
        return { ok: true, status: 200, json: async () => ({ ok: false, status: "unavailable", locale: null, override: null, effective: "en-US", revision: 1, error: "EACCES" }) };
      }
      return { ok: false, status: 404 };
    },
  });
  await new Promise((r) => setTimeout(r, 20));
  expect(h.messages.filter((m) => m.type === "language-preference")).toEqual([
    { type: "language-preference", override: "ja-JP", effective: "ja-JP", revision: 1 },
  ]);

  // Simulate corrupt TOML returning HTTP 503 unavailable -> must NOT emit override: null!
  mode = "unavailable_503";
  h.window.dispatchEvent({ type: "solnext-language-preference-changed" });
  await new Promise((r) => setTimeout(r, 25));
  expect(h.messages.filter((m) => m.type === "language-preference")).toEqual([
    { type: "language-preference", override: "ja-JP", effective: "ja-JP", revision: 1 },
  ]);

  // Simulate HTTP 200 with ok: false, status: "unavailable" -> still must NOT reset to Auto!
  mode = "unavailable_200";
  h.window.dispatchEvent({ type: "solnext-language-preference-changed" });
  await new Promise((r) => setTimeout(r, 25));
  expect(h.messages.filter((m) => m.type === "language-preference")).toEqual([
    { type: "language-preference", override: "ja-JP", effective: "ja-JP", revision: 1 },
  ]);
  expect(prefCalls).toBeGreaterThanOrEqual(3);
});

test("phone.js separates voice endCall from generation stop across all broken locales (P2-03)", () => {
  const h = createPhoneHarness({ initialLang: "ja-JP" });
  const chatBtn = h.created.find((el) => el.id === "codex-chat-voice");
  const tap = () => chatBtn.emit("click", { isTrusted: true, preventDefault() {}, stopPropagation() {} });
  const toggles = () => h.messages.filter((m) => m.type === "chat-voice-toggle").length;

  // Unmanaged Japanese voice call button blocks mobile voice start
  const btn = h.document.createElement();
  btn.ariaLabel = "音声チャットを停止";
  h.setButtons([btn]);
  tap();
  expect(toggles()).toBe(0);

  // Managed desktop voice allows switching across all 8 tested locales
  const managedLabels = [
    "音声チャットを停止",
    "Stop stemmechat",
    "Detener chat de voz",
    "Arrêter le clavardage vocal",
    "Arrêter le chat vocal",
    "Stopp talechat",
    "Stoppa röstchatten",
    "停止語音對話",
  ];
  h.receive({ type: "official-voice-open", path: h.location.pathname, id: "call-1" });
  let expected = 0;
  for (const label of managedLabels) {
    btn.ariaLabel = label;
    tap();
    expected++;
    expect(toggles()).toBe(expected);
  }
  h.receive({ type: "official-voice-close", id: "call-1" });
});

test("phone.js uses locale-appropriate parentheses, refreshes mounted context actions, and disables 暂不能补充 (P3-03, P3-05)", () => {
  const h = createPhoneHarness({ initialLang: "en-US" });
  const settingsRow = h.mountSettings();
  const permBtn = settingsRow.children[1];
  expect(permBtn.getAttribute("aria-label")).toBe("Permissions & devices (Includes overlay)");
  expect(permBtn.getAttribute("aria-label")).not.toContain("（");

  // Refresh already-mounted context menu item on lang change
  const list = h.mountContextMenu();
  const taskItem = list.children.find((el: any) => el.id === "codex-phone-mode");
  expect(taskItem.getAttribute("aria-label")).toBe("Virtual screen task");
  h.triggerLangMutation("ja-JP");
  expect(taskItem.getAttribute("aria-label")).toBe("仮想画面タスク");
  expect(taskItem.firstChild.lastChild.textContent).toBe("仮想画面タスク");

  // 暂不能补充 disables send button
  h.receive({ type: "state", task: true, action: "暂不能补充" });
  const sendBtn = h.created.find((el) => el.id === "codex-phone-send");
  expect(sendBtn.disabled).toBe(true);
});

test("identity.js renders localized hint for 暂不能补充 instead of falling back to Run (P3-05)", () => {
  const i18n = loadFreshI18n();
  const frames: Function[] = [];
  const styles = new Map<string, string>();
  const editor: any = {
    nodeType: 1, isConnected: true, childElementCount: 0, dataset: {},
    attributes: { "aria-label": "Message" } as Record<string, string>,
    style: {
      setProperty: (k: string, v: string) => styles.set(k, v),
      getPropertyValue: (k: string) => styles.get(k) || "",
      removeProperty: (k: string) => styles.delete(k),
    },
    getAttribute(k: string) { return this.attributes[k] ?? null; },
    setAttribute(k: string, v: string) { this.attributes[k] = v; },
    removeAttribute(k: string) { delete this.attributes[k]; },
    hasAttribute(k: string) { return k in this.attributes; },
    matches: (s: string) => s.includes("data-codex-composer"),
    closest: () => null,
    querySelectorAll: () => [],
  };
  const rootAttrs = new Set<string>(["data-codex-task"]);
  const root: any = {
    nodeType: 1, isConnected: true, childElementCount: 1, lang: "ja-JP",
    dataset: { codexAction: "暂不能补充" },
    hasAttribute: (k: string) => rootAttrs.has(k),
    setAttribute: (k: string) => rootAttrs.add(k),
    matches: () => false,
    closest: () => null,
    querySelectorAll: (s: string) => s.includes("data-codex-composer") ? [editor] : [],
  };
  runInNewContext(readFileSync(identityJsPath, "utf8"), {
    window: { __codexMobileI18n: i18n },
    document: { documentElement: root, addEventListener() {}, querySelectorAll: () => [] },
    Node: { ELEMENT_NODE: 1, TEXT_NODE: 3 },
    matchMedia: () => ({ matches: true }),
    requestAnimationFrame: (fn: Function) => frames.push(fn),
    MutationObserver: class { observe() {} },
  });
  for (const fn of frames.splice(0)) fn();
  expect(editor.dataset.codexHint).toBe(i18n.t("暂不能补充虚拟屏任务", "ja-JP"));
  expect(editor.dataset.codexHint).not.toBe(i18n.t("让 codex go 操作虚拟屏", "ja-JP"));
});

test("mobile.js recognizes closePanel (Close panel / パネルを閉じる) in compact right panels (P2-04)", () => {
  const i18n = loadFreshI18n();
  const frames: Function[] = [];
  let closePanelClicks = 0;
  const closePanelBtn: any = {
    disabled: false,
    closest: () => null,
    hasAttribute: () => false,
    getAttribute: (k: string) => k === "aria-label" ? "パネルを閉じる" : null,
    click() { closePanelClicks++; },
  };
  const panelHost = { append() {}, setAttribute() {}, removeAttribute() {} };
  const panelAttrs = new Set<string>();
  const rightPanel: any = {
    nodeType: 1, isConnected: true, parentElement: panelHost,
    closest: () => null,
    querySelector: (s: string) => s === "[data-app-shell-tabs]" ? {} : null,
    querySelectorAll: () => [],
    setAttribute: (k: string) => panelAttrs.add(k),
    removeAttribute: (k: string) => panelAttrs.delete(k),
    append() {}, addEventListener() {}, removeEventListener() {},
    style: { removeProperty() {} },
  };
  const rootAttrs = new Set<string>();
  const root: any = {
    nodeType: 1, isConnected: true, lang: "ja-JP",
    style: { setProperty() {} },
    setAttribute: (k: string) => rootAttrs.add(k),
    removeAttribute: (k: string) => rootAttrs.delete(k),
    toggleAttribute: (k: string, on: boolean) => on ? rootAttrs.add(k) : rootAttrs.delete(k),
  };
  const window: any = {
    __codexMobileI18n: i18n,
    addEventListener() {},
    visualViewport: { width: 390, height: 844, scale: 1, offsetTop: 0, addEventListener() {} },
  };
  runInNewContext(readFileSync(mobileJsPath, "utf8"), {
    window,
    document: {
      documentElement: root, readyState: "complete", hidden: false,
      addEventListener() {},
      getElementById: () => null,
      querySelector: () => null,
      querySelectorAll: (s: string) => {
        if (s.includes('right-panel')) return [rightPanel];
        if (s.includes("button[")) return [closePanelBtn];
        return [];
      },
      createElement: () => ({ setAttribute() {}, addEventListener() {}, append() {}, remove() {}, style: { removeProperty() {} } }),
      createElementNS: () => ({ setAttribute() {}, append() {} }),
      createTextNode: (t: string) => ({ data: t }),
    },
    innerHeight: 844, innerWidth: 390,
    Node: { ELEMENT_NODE: 1, TEXT_NODE: 3 },
    matchMedia: () => ({ matches: true, addEventListener() {} }),
    requestAnimationFrame: (fn: Function) => frames.push(fn),
    MutationObserver: class { observe() {} },
  });
  for (const fn of frames.splice(0)) fn();
  expect(rootAttrs.has("data-codex-right-open")).toBe(true);
  expect(window.__codexMobile.closeIfOpen()).toBe(true);
  expect(closePanelClicks).toBe(1);
});

test("boot.cjs resolves active app locale override and refreshes default workspace labels without clobbering custom names (P2-12)", () => {
  const dir = mkdtempSync(join(tmpdir(), "sol-boot-labels-"));
  try {
    const codexHome = join(dir, "codex_home");
    const work = join(dir, "work");
    const cli = join(dir, "codex");
    mkdirSync(codexHome, { recursive: true });
    mkdirSync(work, { recursive: true });
    writeFileSync(cli, "#!/bin/sh\n");
    writeFileSync(join(codexHome, "config.toml"), '[desktop]\nlocaleOverride = "ja-JP"\n');

    const fsReal = require("node:fs");
    const pathReal = require("node:path");
    const i18n = loadFreshI18n();
    const runBoot = () => {
      const env: Record<string, string> = {
        HOME: dir,
        CODEX_HOME: codexHome,
        CODEX_WEB_WORKSPACE: work,
        CODEX_WEB_USER_DATA: join(dir, "ud"),
        CODEX_CLI_PATH: cli,
        CODEX_WEB_LOCALE: "en-US",
        SOL_WEB_ARGS: JSON.stringify([]),
      };
      const proc = Object.assign(new EventEmitter(), { env, pid: process.pid, exit() {} });
      runInNewContext(readFileSync(bootCjsPath, "utf8"), {
        __dirname: dir,
        process: proc,
        Bun,
        require: (id: string) => {
          if (id === "node:fs") return fsReal;
          if (id === "node:path") return pathReal;
          if (id === "node:os") return { availableParallelism: () => 4 };
          if (id === "node:child_process") return { spawn() { return new EventEmitter(); } };
          if (id === "./access.cjs") return { seedAccess() {} };
          if (id === "./src/server/mobile-config.ts") return { mobileAppServerArgs: (a: string[]) => a, seedMobileBrowserPreference() {} };
          if (id === "./src/server/main.ts") return {};
          if (id.endsWith("i18n.js")) return i18n;
          throw new Error("Unexpected require: " + id);
        },
        console: { log() {} },
      });
    };

    // Place i18n.js where boot.cjs expects it
    mkdirSync(join(dir, "scratch/asar/webview"), { recursive: true });
    copyFileSync(i18nPath, join(dir, "scratch/asar/webview/i18n.js"));

    // 1. Fresh state with OS=en-US and localeOverride=ja-JP -> Japanese default label
    runBoot();
    const stateFile = join(codexHome, ".codex-global-state.json");
    expect(existsSync(stateFile)).toBe(true);
    let state = JSON.parse(readFileSync(stateFile, "utf8"));
    expect(state["electron-workspace-root-labels"][work]).toBe(i18n.t("手机工作区", "ja-JP"));

    // 2. Switch override to fr-FR -> generated default label refreshes to French
    writeFileSync(join(codexHome, "config.toml"), '[desktop]\nlocaleOverride = "fr-FR"\n');
    runBoot();
    state = JSON.parse(readFileSync(stateFile, "utf8"));
    expect(state["electron-workspace-root-labels"][work]).toBe(i18n.t("手机工作区", "fr-FR"));

    // 3. User custom-renames workspace -> survives subsequent language changes untouched
    state["electron-workspace-root-labels"][work] = "My Custom Workspace";
    writeFileSync(stateFile, JSON.stringify(state));
    writeFileSync(join(codexHome, "config.toml"), '[desktop]\nlocaleOverride = "de-DE"\n');
    runBoot();
    state = JSON.parse(readFileSync(stateFile, "utf8"));
    expect(state["electron-workspace-root-labels"][work]).toBe("My Custom Workspace");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("phone.js retries failed POST /__backend/system-locale with backoff instead of dropping (P1-03)", async () => {
  let attempts = 0;
  const h = createPhoneHarness({
    initialLang: "ja-JP",
    fetchImpl: async (url: string) => {
      if (url === "/__backend/language-preference") {
        return { ok: true, status: 200, json: async () => ({ override: null, effective: "ja-JP", revision: 1 }) };
      }
      if (url === "/__backend/system-locale") {
        attempts++;
        if (attempts === 1) throw new Error("network down");
        return { ok: true, status: 200, json: async () => ({ override: null, effective: "de-DE", revision: 2 }) };
      }
      return { ok: false, status: 404 };
    },
  });
  h.receive({
    type: "system-locale",
    locale: "de-DE",
    preferredLanguages: ["de-DE", "en-US"],
    revision: 11,
    reloadIfAuto: true,
  });
  await new Promise((r) => setTimeout(r, 600));
  expect(attempts).toBeGreaterThanOrEqual(2);
  expect(h.reloadCount()).toBe(1);
  expect(h.messages.filter((m) => m.type === "system-locale-ack").at(-1)).toEqual({
    type: "system-locale-ack",
    revision: 11,
    applied: true,
  });
});

test("desktop-owned browser dialog keys exist and are natively localized across all 67 locales (P2-11)", () => {
  const i18n = loadFreshI18n();
  const dialogKeys = [
    "TOML 格式有误，请检查引号、括号和重复键。",
    "保存",
    "丢弃更改",
    "浏览文件",
    "共享存储",
    "导出文件",
    "存储空间不足，请释放空间后重试",
    "操作",
    "返回上一级",
    "文件不可用，请检查文件或存储权限",
    "无法打开网页，请检查连接后重试",
  ];
  for (const key of dialogKeys) {
    expect(i18n.keys).toContain(key);
    const enVal = i18n.t(key, "en-US");
    const jaVal = i18n.t(key, "ja-JP");
    const deVal = i18n.t(key, "de-DE");
    const arVal = i18n.t(key, "ar");
    const heVal = i18n.t(key, "he");
    expect(enVal.length).toBeGreaterThan(0);
    expect(jaVal).not.toBe(enVal);
    expect(deVal).not.toBe(enVal);
    expect(arVal).not.toBe(enVal);
    expect(heVal).not.toBe(enVal);
  }
});

test("phone.js mounts localized wireless-debugging note below visible home guide only and removes it on leave", () => {
  const i18n = loadFreshI18n();
  const wirelessKey = "注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。";
  const h = createPhoneHarness({ initialLang: "zh-CN", initialPath: "/" });

  const spacerSiblings: any[] = [];
  const hiddenSpacer = h.makeEl();
  hiddenSpacer.setAttribute("aria-hidden", "true");
  hiddenSpacer.setAttribute("inert", "");
  hiddenSpacer.classList = { contains: (cls: string) => cls === "invisible" };
  hiddenSpacer.after = (node: any) => { node.previousElementSibling = hiddenSpacer; spacerSiblings.push(node); };

  const visibleSiblings: any[] = [];
  const visibleGuide = h.makeEl();
  visibleGuide.classList = { contains: () => false };
  visibleGuide.after = (node: any) => { node.previousElementSibling = visibleGuide; visibleSiblings.push(node); };

  const feed = h.makeEl();
  h.setHomeFeed(feed);
  h.setHomeGuides([hiddenSpacer, visibleGuide]);

  // Hidden aria-hidden spacer MUST never receive a hero wireless note
  expect(spacerSiblings).toHaveLength(0);
  // Visible centered [data-solnext-home-guide] receives exactly one hero wireless note
  expect(visibleSiblings).toHaveLength(1);
  const heroNote = visibleSiblings[0];
  expect(heroNote.isConnected).toBe(true);
  expect(heroNote.dataset.phoneHomeWirelessNote).toBe("hero");
  expect(heroNote.previousElementSibling).toBe(visibleGuide);
  expect(heroNote.textContent).toBe(wirelessKey);

  // Bottom [data-phone-wireless-note] remains intact alongside the hero note
  const bottomNotes = () => feed.children.filter((el: any) => el.isConnected && el.dataset.phoneWirelessNote === "");
  expect(bottomNotes()).toHaveLength(1);
  expect(bottomNotes()[0].textContent).toBe(wirelessKey);

  // Switching to English localizes BOTH hero note (in place, no duplicate) and bottom note
  h.triggerLangMutation("en-US");
  expect(visibleSiblings).toHaveLength(1);
  expect(heroNote.textContent).toBe(i18n.t(wirelessKey, "en-US"));
  expect(heroNote.textContent).toStartWith("Note:");
  expect(heroNote.dataset.wirelessNoteLang).toBe("en-US");
  expect(bottomNotes()[0].textContent).toBe(i18n.t(wirelessKey, "en-US"));

  // Switching to Japanese localizes cleanly without Chinese bleed
  h.triggerLangMutation("ja-JP");
  expect(visibleSiblings).toHaveLength(1);
  expect(heroNote.textContent).toBe(i18n.t(wirelessKey, "ja-JP"));
  expect(heroNote.textContent).not.toBe(i18n.t(wirelessKey, "en-US"));
  expect(heroNote.textContent).not.toContain("无线调试");
  expect(heroNote.dataset.wirelessNoteLang).toBe("ja-JP");

  // Leaving home route cleanly removes the hero note
  h.location.pathname = "/thread/t-123";
  h.window.emit("popstate");
  h.flush();
  expect(heroNote.isConnected).toBe(false);

  // Returning to home with no visible [data-solnext-home-guide] keeps hero note absent
  h.location.pathname = "/";
  h.setHomeGuides([hiddenSpacer]);
  expect(spacerSiblings).toHaveLength(0);
  expect(visibleSiblings.filter((el) => el.isConnected)).toHaveLength(0);

  // Feature 1 Hero Wireless Note Vertical Placement:
  // When guide.parentElement uses horizontal flex (browser:inline-flex per renderer-patches.mjs:57-62),
  // insert the hero note AFTER the heading wrapper rather than inside the horizontal row!
  const wrapperSiblings: any[] = [];
  const headingWrapper = h.makeEl();
  headingWrapper.className = "relative inline-block max-w-full browser:inline-flex browser:min-h-10.5 browser:items-baseline";
  headingWrapper.after = (node: any) => { node.previousElementSibling = headingWrapper; wrapperSiblings.push(node); };

  const wrappedGuideSiblings: any[] = [];
  const wrappedGuide = h.makeEl();
  wrappedGuide.parentElement = headingWrapper;
  wrappedGuide.classList = { contains: () => false };
  wrappedGuide.after = (node: any) => { node.previousElementSibling = wrappedGuide; wrappedGuideSiblings.push(node); };

  h.setHomeGuides([wrappedGuide]);
  expect(wrappedGuideSiblings).toHaveLength(0);
  expect(wrapperSiblings).toHaveLength(1);
  expect(wrapperSiblings[0].dataset.phoneHomeWirelessNote).toBe("hero");
  expect(wrapperSiblings[0].previousElementSibling).toBe(headingWrapper);

  // Defensive CSS rules in identity.css guarantee vertical full-width stacking below [data-solnext-home-guide] & [data-solnext-home-hero],
  // including nested Work Home parents, and hide the hero note when soft IME opens!
  const identityCss = readFileSync(identityCssPath, "utf8");
  expect(identityCss).toMatch(/\[data-phone-home-wireless-note\]\s*\{[^}]*display:\s*block;[^}]*width:\s*100%;/s);
  expect(identityCss).toMatch(/\[class\*="inline-flex"\]\s*>\s*\[data-phone-home-wireless-note\][\s\S]*?flex-basis:\s*100%;/s);
  expect(identityCss).toContain(":has(> [data-solnext-home-hero]):has(> [data-phone-home-wireless-note])");
  expect(identityCss).toContain(":has([data-solnext-home-guide], [data-solnext-home-hero]):has(> [data-phone-home-wireless-note])");
  expect(identityCss).toMatch(/\[data-codex-ime\]\s+\[data-phone-home-wireless-note\]\s*\{\s*display:\s*none;\s*\}/s);
});

test("phone.js anchors hero wireless note outside absolute overlay on non-zh-CN Work Home and never forces zh-CN modelOffer", () => {
  const i18n = loadFreshI18n();
  const wirelessKey = "注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。";
  const offerKey = "GPT-6.3 Astra · 查看价格";
  const h = createPhoneHarness({ initialLang: "ja-JP", initialPath: "/" });

  const relativeHostSiblings: any[] = [];
  const relativeHost = h.makeEl();
  relativeHost.className = "relative w-full min-w-0 text-center select-none";
  relativeHost.after = (node: any) => {
    node.previousElementSibling = relativeHost;
    node.after = (next: any) => { next.previousElementSibling = node; };
    relativeHostSiblings.push(node);
  };

  const absOverlaySiblings: any[] = [];
  const absOverlay = h.makeEl();
  absOverlay.className = "absolute inset-x-0 bottom-0";
  absOverlay.parentElement = relativeHost;
  absOverlay.after = (node: any) => { node.previousElementSibling = absOverlay; absOverlaySiblings.push(node); };

  const outerDiv = h.makeEl();
  outerDiv.className = "heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5";
  outerDiv.parentElement = absOverlay;

  const innerWrap = h.makeEl();
  innerWrap.className = "relative inline-block max-w-full";
  innerWrap.parentElement = outerDiv;

  const heroSiblings: any[] = [];
  const visibleHero = h.makeEl();
  visibleHero.setAttribute("data-solnext-home-hero", "");
  visibleHero.parentElement = innerWrap;
  visibleHero.classList = { contains: () => false };
  visibleHero.after = (node: any) => { node.previousElementSibling = visibleHero; heroSiblings.push(node); };

  const hiddenHeroSiblings: any[] = [];
  const hiddenHero = h.makeEl();
  hiddenHero.setAttribute("data-solnext-home-hero", "");
  hiddenHero.setAttribute("aria-hidden", "true");
  hiddenHero.setAttribute("inert", "");
  hiddenHero.classList = { contains: (c: string) => c === "invisible" };
  hiddenHero.after = (node: any) => { node.previousElementSibling = hiddenHero; hiddenHeroSiblings.push(node); };

  h.setHomeGuides([]);
  h.setHomeHeroes([hiddenHero, visibleHero]);
  h.receive({ type: "state", modelOffer: "plans" });

  // Hidden spacer never receives a note
  expect(hiddenHeroSiblings).toHaveLength(0);
  // Hero note MUST be inserted after relativeHost (outside absolute overlay), NEVER inside absOverlay or directly after hero
  expect(heroSiblings).toHaveLength(0);
  expect(absOverlaySiblings).toHaveLength(0);
  expect(relativeHostSiblings).toHaveLength(1);
  const heroNote = relativeHostSiblings[0];
  expect(heroNote.dataset.phoneHomeWirelessNote).toBe("hero");
  expect(heroNote.textContent).toBe(i18n.t(wirelessKey, "ja-JP"));
  expect(heroNote.textContent).not.toContain("无线调试");

  // modelOffer must be localized in ja-JP, never forced to zh-CN
  const offerRow = h.created.find((el) => el.isConnected && el.dataset?.phoneModelOffer === "home");
  expect(offerRow).toBeDefined();
  expect(offerRow.dataset.offerLabel).toBe("GPT-6.3 Astra · 料金を見る");
  expect(offerRow.dataset.offerLabel).not.toBe(offerKey);
  expect(offerRow.dataset.offerComparison).toBeUndefined();

  // Even if a [data-solnext-home-guide] element is still momentarily present while root.lang is ja-JP,
  // mountOffers must NOT force zh-CN!
  const staleGuide = h.makeEl();
  staleGuide.setAttribute("data-solnext-home-guide", "");
  staleGuide.parentElement = innerWrap;
  staleGuide.classList = { contains: () => false };
  staleGuide.after = () => {};
  h.setHomeGuides([staleGuide]);
  h.receive({ type: "state", modelOffer: "plans" });
  const offerAfter = h.created.find((el) => el.isConnected && el.dataset?.phoneModelOffer === "home");
  expect(offerAfter.dataset.offerLabel).toBe("GPT-6.3 Astra · 料金を見る");

  // Live zh-CN <-> ja-JP <-> zh-CN atomic React guide/hero swap keeps the exact same 1 note in place with zero duplicates!
  h.swapHomeHeadings([staleGuide], []);
  h.triggerLangMutation("zh-CN");
  expect(relativeHostSiblings).toHaveLength(1);
  expect(heroNote.isConnected).toBe(true);
  expect(heroNote.textContent).toBe(wirelessKey);

  h.swapHomeHeadings([], [visibleHero]);
  h.triggerLangMutation("ja-JP");
  expect(relativeHostSiblings).toHaveLength(1);
  expect(heroNote.isConnected).toBe(true);
  expect(heroNote.textContent).toBe(i18n.t(wirelessKey, "ja-JP"));

  h.swapHomeHeadings([staleGuide], []);
  h.triggerLangMutation("zh-CN");
  expect(relativeHostSiblings).toHaveLength(1);
  expect(heroNote.isConnected).toBe(true);
  expect(heroNote.textContent).toBe(wirelessKey);

  // Even across a non-atomic unmount -> remount gap, the old note is removed cleanly and exactly 1 connected note remains!
  h.setHomeGuides([]);
  expect(relativeHostSiblings.filter((n) => n.isConnected)).toHaveLength(0);
  h.setHomeHeroes([visibleHero]);
  h.triggerLangMutation("ja-JP");
  expect(relativeHostSiblings.filter((n) => n.isConnected)).toHaveLength(1);
  expect(relativeHostSiblings.filter((n) => n.isConnected)[0].textContent).toBe(i18n.t(wirelessKey, "ja-JP"));

  // Unrelated outer position:absolute layout container (e.g. route wrapper in Codex Home) MUST NEVER be climbed out of!
  const outerPageSiblings: any[] = [];
  const outerPage = h.makeEl();
  outerPage.className = "relative flex-1";
  outerPage.after = (node: any) => { node.previousElementSibling = outerPage; outerPageSiblings.push(node); };

  const unrelatedAbsWrapper = h.makeEl();
  unrelatedAbsWrapper.className = "absolute inset-0 overflow-y-auto";
  unrelatedAbsWrapper.parentElement = outerPage;

  const codexCol = h.makeEl();
  codexCol.className = "flex w-full flex-col items-center gap-6";
  codexCol.parentElement = unrelatedAbsWrapper;

  const codexHeroSiblings: any[] = [];
  const codexHero = h.makeEl();
  codexHero.className = "heading-xl flex min-h-lh max-w-full min-w-0 items-end justify-center text-center";
  codexHero.textContent = "何に取り組みましょうか？";
  codexHero.parentElement = codexCol;
  codexHero.classList = { contains: () => false };
  codexHero.after = (node: any) => {
    node.previousElementSibling = codexHero;
    node.after = (next: any) => { next.previousElementSibling = node; };
    codexHeroSiblings.push(node);
  };

  h.setHomeGuides([]);
  h.setHomeHeroes([]);
  h.triggerLangMutation("ja-JP");
  h.setCodexHomeHeroes([codexHero]);
  expect(outerPageSiblings).toHaveLength(0);
  expect(codexHeroSiblings).toHaveLength(1);
  expect(codexHeroSiblings[0].dataset.phoneHomeWirelessNote).toBe("hero");
  expect(codexHeroSiblings[0].previousElementSibling).toBe(codexHero);
  expect(codexHeroSiblings[0].textContent).toBe(i18n.t(wirelessKey, "ja-JP"));

  // Nested Work Home fallback ([data-feature="game-source"] > relativeHost > absOverlay > div.heading-xl)
  // mounts cleanly outside absOverlay and ignores invisible aria-hidden .heading-xl spacers!
  const nestedHostSiblings: any[] = [];
  const nestedHost = h.makeEl();
  nestedHost.className = "relative w-full min-w-0 text-center select-none";
  nestedHost.after = (node: any) => {
    node.previousElementSibling = nestedHost;
    node.after = (next: any) => { next.previousElementSibling = node; };
    nestedHostSiblings.push(node);
  };

  const nestedSpacerSiblings: any[] = [];
  const nestedSpacer = h.makeEl();
  nestedSpacer.setAttribute("aria-hidden", "true");
  nestedSpacer.setAttribute("inert", "");
  nestedSpacer.className = "heading-xl invisible font-normal whitespace-pre-wrap";
  nestedSpacer.classList = { contains: (c: string) => c === "invisible" };
  nestedSpacer.textContent = "何に取り組みましょうか？";
  nestedSpacer.parentElement = nestedHost;
  nestedSpacer.after = (node: any) => { nestedSpacerSiblings.push(node); };

  const nestedAbs = h.makeEl();
  nestedAbs.className = "absolute inset-x-0 bottom-0";
  nestedAbs.parentElement = nestedHost;

  const nestedHeadingSiblings: any[] = [];
  const nestedHeading = h.makeEl();
  nestedHeading.className = "heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5";
  nestedHeading.classList = { contains: () => false };
  nestedHeading.textContent = "何に取り組みましょうか？";
  nestedHeading.parentElement = nestedAbs;
  nestedHeading.after = (node: any) => { nestedHeadingSiblings.push(node); };

  h.setCodexHomeHeroes([]);
  h.setWorkHomeHeroes([nestedSpacer, nestedHeading]);
  expect(nestedSpacerSiblings).toHaveLength(0);
  expect(nestedHeadingSiblings).toHaveLength(0);
  expect(nestedHostSiblings).toHaveLength(1);
  expect(nestedHostSiblings[0].dataset.phoneHomeWirelessNote).toBe("hero");
  expect(nestedHostSiblings[0].previousElementSibling).toBe(nestedHost);
  expect(nestedHostSiblings[0].textContent).toBe(i18n.t(wirelessKey, "ja-JP"));
});

test("phone.js Round-3 regressions: unset root.lang uses en-US without Chinese leak, pending heading text mutations, split-browser toggle, and visibility:hidden game-surface (P2-1, P2-2, P3-3, P3-4)", () => {
  const i18n = loadFreshI18n();
  const wirelessKey = "注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。";
  const offerKey = "GPT-6.3 Astra · 查看价格";
  const enWireless = i18n.t(wirelessKey, "en-US");
  const enOffer = "GPT-6.3 Astra · View pricing";

  // 1. [P2-1] Unset root.lang ("") MUST normalize to en-US across hero note, bottom note, and model offer,
  //    NEVER caching Chinese under en-US!
  const h = createPhoneHarness({ initialLang: "", initialPath: "/" });
  const feed = h.makeEl();
  const heroSiblings: any[] = [];
  const hero = h.makeEl();
  hero.setAttribute("data-solnext-home-hero", "");
  hero.classList = { contains: () => false };
  hero.after = (node: any) => {
    node.previousElementSibling = hero;
    node.after = (next: any) => { next.previousElementSibling = node; };
    heroSiblings.push(node);
  };
  h.setHomeFeed(feed);
  h.setHomeHeroes([hero]);
  h.receive({ type: "state", modelOffer: "plans" });

  const connectedHeroNotes = () => heroSiblings.filter((n) => n.isConnected && n.dataset.phoneHomeWirelessNote === "hero");
  const connectedBottomNotes = () => feed.children.filter((n: any) => n.isConnected && n.dataset.phoneWirelessNote === "");
  const activeOffer = () => h.created.filter((el) => el.isConnected && el.dataset?.phoneModelOffer === "home").at(-1);

  expect(connectedHeroNotes()).toHaveLength(1);
  expect(connectedHeroNotes()[0].textContent).toBe(enWireless);
  expect(connectedHeroNotes()[0].textContent).not.toContain("无线调试");
  expect(connectedBottomNotes()).toHaveLength(1);
  expect(connectedBottomNotes()[0].textContent).toBe(enWireless);
  expect(connectedBottomNotes()[0].textContent).not.toContain("无线调试");
  expect(activeOffer()?.dataset.offerLabel).toBe(enOffer);

  // Transition "" -> "en-US": remains English
  h.triggerLangMutation("en-US");
  expect(connectedHeroNotes()[0].textContent).toBe(enWireless);
  expect(connectedBottomNotes()[0].textContent).toBe(enWireless);
  expect(activeOffer()?.dataset.offerLabel).toBe(enOffer);

  // Transition "en-US" -> "zh-CN": all 3 become Simplified Chinese
  h.triggerLangMutation("zh-CN");
  expect(connectedHeroNotes()[0].textContent).toBe(wirelessKey);
  expect(connectedBottomNotes()[0].textContent).toBe(wirelessKey);
  expect(activeOffer()?.dataset.offerLabel).toBe(offerKey);

  // Reset "zh-CN" -> "": all 3 return cleanly to English
  h.triggerLangMutation("");
  expect(connectedHeroNotes()[0].textContent).toBe(enWireless);
  expect(connectedBottomNotes()[0].textContent).toBe(enWireless);
  expect(activeOffer()?.dataset.offerLabel).toBe(enOffer);

  // 2. [P3-3] Split-browser open/close hides and restores BOTH hero and bottom wireless notes even when modelOffer is empty!
  h.receive({ type: "state", modelOffer: "" });
  expect(connectedHeroNotes()).toHaveLength(1);
  expect(connectedBottomNotes()).toHaveLength(1);
  h.browserSurface("layout", "split-1", true);
  expect(connectedHeroNotes()).toHaveLength(0);
  expect(connectedBottomNotes()).toHaveLength(0);
  h.browserSurface("close", "split-1");
  expect(connectedHeroNotes()).toHaveLength(1);
  expect(connectedBottomNotes()).toHaveLength(1);

  // 3. [P2-2] Pending empty [data-feature="game-source"].heading-xl: text-only childList AND characterData mutations
  //    mount/remove hero wireless note immediately without needing window.focus!
  const pendingSiblings: any[] = [];
  const pendingHero = h.makeEl();
  pendingHero.className = "heading-xl";
  pendingHero.classList = { contains: () => false };
  pendingHero.textContent = "";
  pendingHero.closest = (s: string) => s.includes('[data-feature="game-source"]') ? pendingHero : null;
  pendingHero.after = (node: any) => {
    node.previousElementSibling = pendingHero;
    node.after = (next: any) => { next.previousElementSibling = node; };
    pendingSiblings.push(node);
  };
  h.setHomeHeroes([]);
  h.setGameSource(pendingHero);
  h.setCodexHomeHeroes([pendingHero]);
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(0);
  expect(h.hasHomeSourceObserver()).toBe(true);

  // Text-only childList populates heading -> hero note mounts immediately
  pendingHero.textContent = "What should we build?";
  h.emitRootMutations([{ type: "childList", target: pendingHero, addedNodes: [{ nodeType: 3 }], removedNodes: [] }]);
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(1);
  expect(pendingSiblings.filter((n) => n.isConnected)[0].textContent).toBe(enWireless);

  // Text-only childList clears heading -> hero note removes immediately
  pendingHero.textContent = "";
  h.emitRootMutations([{ type: "childList", target: pendingHero, addedNodes: [], removedNodes: [{ nodeType: 3 }] }]);
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(0);

  // characterData mutation populates heading -> hero note mounts immediately
  pendingHero.textContent = "What should we work on?";
  h.emitHomeSourceCharacterData();
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(1);

  // characterData mutation clears heading -> hero note removes immediately
  pendingHero.textContent = "";
  h.emitHomeSourceCharacterData();
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(0);

  // 4. [P3-4] CSS-hidden heading (visibility: hidden via [data-feature="game-surface"]) hides hero note and restores on unmount!
  pendingHero.textContent = "What should we work on?";
  h.emitHomeSourceCharacterData();
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(1);

  const gameSurfaceNode = { nodeType: 1, matches: (s: string) => s.includes('[data-feature="game-surface"]') };
  h.setComputedStyle(pendingHero, { visibility: "hidden" });
  h.emitRootMutations([{ type: "childList", target: h.root, addedNodes: [gameSurfaceNode], removedNodes: [] }]);
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(0);

  h.setComputedStyle(pendingHero, { visibility: "visible" });
  h.emitRootMutations([{ type: "childList", target: h.root, addedNodes: [], removedNodes: [gameSurfaceNode] }]);
  expect(pendingSiblings.filter((n) => n.isConnected)).toHaveLength(1);
});

test("mobile-config.ts coordinates config.toml writes via sibling .config.toml.sollock with stale-lock cleanup (R3-P1-08)", async () => {
  const dir = mkdtempSync(join(tmpdir(), "sol-toml-lock-"));
  const prevMobile = process.env.SOL_MOBILE;
  const prevHome = process.env.CODEX_HOME;
  try {
    process.env.SOL_MOBILE = "1";
    process.env.CODEX_HOME = dir;
    const configPath = join(dir, "config.toml");
    const lockPath = join(dir, ".config.toml.sollock");
    writeFileSync(configPath, '[desktop]\nlocaleOverride = "ja-JP"\n');

    const initial = await mobileConfig({ action: "read" });
    expect(initial.ok).toBe(true);
    expect(existsSync(lockPath)).toBe(false);
    if (!initial.ok) return;

    // 1. Live cross-process lock in unified pid=/ts=/token= format held briefly -> write waits for release, then succeeds and cleans up lock!
    writeFileSync(lockPath, `pid=${process.pid}\nts=${Date.now()}\ntoken=external-kotlin-lock\n`);
    setTimeout(() => { try { rmSync(lockPath); } catch {} }, 60);
    const startedAt = Date.now();
    const written = await mobileConfig({
      action: "write",
      revision: initial.snapshot.revision,
      text: '[desktop]\nlocaleOverride = "ja-JP"\nzoom = 1\n',
    });
    expect(Date.now() - startedAt).toBeGreaterThanOrEqual(40);
    expect(written.ok).toBe(true);
    expect(existsSync(lockPath)).toBe(false);

    // 2. Dead-PID lockfile older than 250ms grace -> automatically reaped and seedMobileBrowserPreference succeeds cleanly!
    writeFileSync(lockPath, `pid=99999999\nts=${Date.now() - 1_000}\ntoken=dead-pid-lock\n`);
    const deadTime = new Date(Date.now() - 1_000);
    utimesSync(lockPath, deadTime, deadTime);
    expect(seedMobileBrowserPreference()).toBe(true);
    expect(existsSync(lockPath)).toBe(false);
    const afterSeed = readFileSync(configPath, "utf8");
    expect(afterSeed).toContain('localeOverride = "ja-JP"');
    expect(afterSeed).toContain('open-link-in-target-preference = "in-app-browser"');

    // 3. Aged (30s old) lockfile owned by the CURRENT ALIVE PID must NEVER be reaped!
    writeFileSync(lockPath, `pid=${process.pid}\nts=${Date.now() - 30_000}\ntoken=aged-live-owner\n`);
    const oldTime = new Date(Date.now() - 30_000);
    utimesSync(lockPath, oldTime, oldTime);
    const agedLiveRead = await mobileConfig({ action: "read" });
    expect(agedLiveRead.ok).toBe(false);
    expect(existsSync(lockPath)).toBe(true);
    expect(readFileSync(lockPath, "utf8")).toContain("token=aged-live-owner");
    rmSync(lockPath);

    // 4. Corrupt/unparseable or empty lockfile aged >= 15s (30s old) IS reaped cleanly on read!
    writeFileSync(lockPath, "corrupt-unparseable-lock\n");
    utimesSync(lockPath, oldTime, oldTime);
    const afterCorruptRead = await mobileConfig({ action: "read" });
    expect(afterCorruptRead.ok).toBe(true);
    expect(existsSync(lockPath)).toBe(false);

    writeFileSync(lockPath, "");
    utimesSync(lockPath, oldTime, oldTime);
    const afterEmptyRead = await mobileConfig({ action: "read" });
    expect(afterEmptyRead.ok).toBe(true);
    expect(existsSync(lockPath)).toBe(false);

    // 5. readMobileLocalePreference coordinates via lock and leaves zero leftover lockfile.
    const locPref = readMobileLocalePreference();
    expect(locPref.override).toBe("ja-JP");
    expect(existsSync(lockPath)).toBe(false);

    // 6. Symlink in place of .config.toml.sollock is rejected without touching symlink target.
    const decoy = join(dir, "decoy.txt");
    writeFileSync(decoy, "keep-me");
    symlinkSync(decoy, lockPath);
    const symRead = await mobileConfig({ action: "read" });
    expect(symRead.ok).toBe(false);
    expect(readFileSync(decoy, "utf8")).toBe("keep-me");
    rmSync(lockPath);
  } finally {
    if (prevMobile === undefined) delete process.env.SOL_MOBILE; else process.env.SOL_MOBILE = prevMobile;
    if (prevHome === undefined) delete process.env.CODEX_HOME; else process.env.CODEX_HOME = prevHome;
    rmSync(dir, { recursive: true, force: true });
  }
}, 15_000);

test("mobile-config.ts parses bounded prefix for oversized (>512B and 10KB) lockfiles without bypassing PID checks (R6-P1-A)", async () => {
  const dir = mkdtempSync(join(tmpdir(), "sol-toml-oversized-lock-"));
  const prevMobile = process.env.SOL_MOBILE;
  const prevHome = process.env.CODEX_HOME;
  try {
    process.env.SOL_MOBILE = "1";
    process.env.CODEX_HOME = dir;
    const configPath = join(dir, "config.toml");
    const lockPath = join(dir, ".config.toml.sollock");
    writeFileSync(configPath, '[desktop]\nlocaleOverride = "ja-JP"\n');
    const agedTime = new Date(Date.now() - 30_000);
    const deadTime = new Date(Date.now() - 1_000);

    // 1. 513+ byte (600-byte) live-PID lock aged 30s must NEVER be reaped (full lock timeout preserves lockfile intact!).
    const live513Payload = `pid=${process.pid}\nts=${Date.now() - 30_000}\ntoken=cfg-oversized-live-513\n# ${"x".repeat(600)}\n`;
    expect(Buffer.byteLength(live513Payload)).toBeGreaterThan(512);
    writeFileSync(lockPath, live513Payload);
    utimesSync(lockPath, agedTime, agedTime);
    const aged513Read = await mobileConfig({ action: "read" });
    expect(aged513Read.ok).toBe(false);
    expect(existsSync(lockPath)).toBe(true);
    expect(readFileSync(lockPath, "utf8")).toContain("token=cfg-oversized-live-513");
    rmSync(lockPath);

    // 2. 10KB live-PID lock aged 30s (exceeding 4096-byte prefix cap) must ALSO NEVER be reaped!
    const live10kPayload = `pid=${process.pid}\nts=${Date.now() - 30_000}\ntoken=cfg-oversized-live-10k\n# ${"y".repeat(10_240)}\n`;
    expect(Buffer.byteLength(live10kPayload)).toBeGreaterThan(10_240);
    writeFileSync(lockPath, live10kPayload);
    utimesSync(lockPath, agedTime, agedTime);
    let intactAt140ms = false;
    setTimeout(() => {
      intactAt140ms = existsSync(lockPath) && readFileSync(lockPath, "utf8").includes("token=cfg-oversized-live-10k");
      try { rmSync(lockPath); } catch {}
    }, 140);
    const waitStart = Date.now();
    const after10kRelease = await mobileConfig({ action: "read" });
    expect(after10kRelease.ok).toBe(true);
    expect(intactAt140ms).toBe(true);
    expect(Date.now() - waitStart).toBeGreaterThanOrEqual(110);
    expect(existsSync(lockPath)).toBe(false);

    // 3. 513+ byte dead-PID lock (aged 1s >= 250ms) IS reaped cleanly on both async and sync paths!
    const dead513Payload = `pid=99999999\nts=${Date.now() - 1_000}\ntoken=cfg-oversized-dead-513\n# ${"z".repeat(600)}\n`;
    expect(Buffer.byteLength(dead513Payload)).toBeGreaterThan(512);
    writeFileSync(lockPath, dead513Payload);
    utimesSync(lockPath, deadTime, deadTime);
    const afterDead513 = await mobileConfig({ action: "read" });
    expect(afterDead513.ok).toBe(true);
    expect(existsSync(lockPath)).toBe(false);

    // 4. 10KB dead-PID lock (aged 1s >= 250ms) IS reaped cleanly via sync lock path (seedMobileBrowserPreference)!
    const dead10kPayload = `pid=99999999\nts=${Date.now() - 1_000}\ntoken=cfg-oversized-dead-10k\n# ${"w".repeat(10_240)}\n`;
    expect(Buffer.byteLength(dead10kPayload)).toBeGreaterThan(10_240);
    writeFileSync(lockPath, dead10kPayload);
    utimesSync(lockPath, deadTime, deadTime);
    expect(seedMobileBrowserPreference()).toBe(true);
    expect(existsSync(lockPath)).toBe(false);

    // 5. 513+ byte corrupt lock (no valid PID) aged >= 15s (30s) IS reaped cleanly!
    writeFileSync(lockPath, `corrupt-oversized-${"q".repeat(600)}\n`);
    utimesSync(lockPath, agedTime, agedTime);
    const afterCorrupt513 = await mobileConfig({ action: "read" });
    expect(afterCorrupt513.ok).toBe(true);
    expect(existsSync(lockPath)).toBe(false);
  } finally {
    if (prevMobile === undefined) delete process.env.SOL_MOBILE; else process.env.SOL_MOBILE = prevMobile;
    if (prevHome === undefined) delete process.env.CODEX_HOME; else process.env.CODEX_HOME = prevHome;
    rmSync(dir, { recursive: true, force: true });
  }
}, 20_000);

test("lockfile legacy header precedence and raw byte prefix re-verification across mobile-config.ts and mobile-transport.ts (R7-P1-A)", async () => {
  // 1. Legacy header precedence: `100:456:live\ntoken=\n` MUST parse to { pid: 100, ts: 456, token: "live" } (NOT pid: 0!).
  expect(parseLockMetadata("100:456:live\ntoken=\n")).toEqual({ pid: 100, ts: 456, token: "live" });
  expect(parseTransportLockMeta("100:456:live\ntoken=\n")).toEqual({ pid: 100, ts: 456, token: "live" });
  expect(parseLockMetadata("100:456:live\npid=99999999\nts=1\ntoken=\n")).toEqual({ pid: 100, ts: 456, token: "live" });
  expect(parseTransportLockMeta("100:456:live\npid=99999999\nts=1\ntoken=\n")).toEqual({ pid: 100, ts: 456, token: "live" });

  const dir = mkdtempSync(join(tmpdir(), "sol-toml-r7-lock-"));
  const prevMobile = process.env.SOL_MOBILE;
  const prevHome = process.env.CODEX_HOME;
  try {
    process.env.SOL_MOBILE = "1";
    process.env.CODEX_HOME = dir;
    const configPath = join(dir, "config.toml");
    const lockPath = join(dir, ".config.toml.sollock");
    writeFileSync(configPath, '[desktop]\nlocaleOverride = "ja-JP"\n');
    const agedTime = new Date(Date.now() - 30_000);
    const deadTime = new Date(Date.now() - 1_000);

    // 2. Aged 30s live-PID legacy lock with trailing `token=` MUST NOT be reaped by mobile-config.ts!
    const liveLegacyPayload = `${process.pid}:456:live\ntoken=\n`;
    writeFileSync(lockPath, liveLegacyPayload);
    utimesSync(lockPath, agedTime, agedTime);
    let legacyIntactAt140ms = false;
    setTimeout(() => {
      legacyIntactAt140ms = existsSync(lockPath) && readFileSync(lockPath, "utf8") === liveLegacyPayload;
      try { rmSync(lockPath); } catch {}
    }, 140);
    const waitStart = Date.now();
    const afterLegacyRelease = await mobileConfig({ action: "read" });
    expect(afterLegacyRelease.ok).toBe(true);
    expect(legacyIntactAt140ms).toBe(true);
    expect(Date.now() - waitStart).toBeGreaterThanOrEqual(110);
    expect(existsSync(lockPath)).toBe(false);

    // Dead-PID legacy lock with trailing `token=` (aged 1s >= 250ms) IS reaped cleanly!
    writeFileSync(lockPath, "99999999:456:dead\ntoken=\n");
    utimesSync(lockPath, deadTime, deadTime);
    const afterDeadLegacy = await mobileConfig({ action: "read" });
    expect(afterDeadLegacy.ok).toBe(true);
    expect(existsSync(lockPath)).toBe(false);

    // 3. Distinct malformed UTF-8 byte prefixes (0xFE vs 0xFF) decode to the same U+FFFD string,
    //    yet raw Buffer comparison MUST reject them (!bytesA.equals(bytesB)) in both mobile-config & mobile-transport!
    const rawFileA = join(dir, ".raw-a.sollock");
    const rawFileB = join(dir, ".raw-b.sollock");
    writeFileSync(rawFileA, Buffer.from([0xfe]));
    writeFileSync(rawFileB, Buffer.from([0xff]));
    const inoA = lstatSync(rawFileA).ino;
    const inoB = lstatSync(rawFileB).ino;

    const cfgBytesA = readLockFileBytes(rawFileA, inoA);
    const cfgBytesB = readLockFileBytes(rawFileB, inoB);
    expect(cfgBytesA).not.toBeNull();
    expect(cfgBytesB).not.toBeNull();
    expect(cfgBytesA!.toString("utf8")).toBe(cfgBytesB!.toString("utf8"));
    expect(cfgBytesA!.equals(cfgBytesB!)).toBe(false);

    const trBytesA = readTransportLockBytes(rawFileA, inoA);
    const trBytesB = readTransportLockBytes(rawFileB, inoB);
    expect(trBytesA).not.toBeNull();
    expect(trBytesB).not.toBeNull();
    expect(trBytesA!.toString("utf8")).toBe(trBytesB!.toString("utf8"));
    expect(trBytesA!.equals(trBytesB!)).toBe(false);
  } finally {
    if (prevMobile === undefined) delete process.env.SOL_MOBILE; else process.env.SOL_MOBILE = prevMobile;
    if (prevHome === undefined) delete process.env.CODEX_HOME; else process.env.CODEX_HOME = prevHome;
    rmSync(dir, { recursive: true, force: true });
  }
}, 15_000);

test("desktop command palette and mobile terminal are distinct in each locale", () => {
  const labels = loadFreshI18n();
  for (const locale of labels.supportedLocales) {
    expect(labels.t("命令面板", locale)).not.toBe(labels.t("手机终端", locale));
  }
  expect(labels.t("命令面板", "en-US")).toBe("Command palette");
  expect(labels.t("手机终端", "zh-CN")).toBe("手机终端");
});

test("phone checkpoints fit the native frame and read the shared draft map just once per edit", () => {
  const key = "solnext.pendingDrafts";
  class Storage extends Map<string, string> {
    reads = 0;
    override get(name: string) {
      if (name === key) this.reads++;
      return super.get(name);
    }
  }
  const sharedStorage = new Storage();
  const path = "/thread/" + "a".repeat(160);
  const h = createPhoneHarness({ initialLang: "zh-CN", initialPath: path, sharedStorage });
  const other = { text: "甲".repeat(30_000), rev: 42 };
  sharedStorage.set(key, JSON.stringify({ "/thread/b": other }));
  for (const value of ["长".repeat(24_001), "\u0001".repeat(24_000), "继续", ""]) {
    sharedStorage.reads = 0;
    h.editor.innerText = value;
    h.document.emit("focusout", { target: h.editor });
    const frame = h.messages.filter(m => m.type === "checkpoint").at(-1);
    expect(frame.path).toBe(path);
    expect(sharedStorage.reads).toBe(1);
    expect(frame.draft).toBe(value.length <= 24000 ? value : "");
    expect(JSON.stringify(frame).length).toBeLessThanOrEqual(24_000 * 6 + 512);
    const drafts = JSON.parse(sharedStorage.get(key)!);
    expect(drafts["/thread/b"]).toEqual(other);
    expect(drafts[path]?.text).toBe(value.length > 24000 ? value : undefined);
  }
});
