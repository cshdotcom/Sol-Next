// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { homeLayoutHook, mobileChatHomeHeadline, mobileHomeChildren, upgradeChatHomeHeadline, upgradeHomeHero, upgradeIntlStore } from "../renderer-patches.mjs";

const i18n = require(new URL("../android/i18n.js", import.meta.url).pathname);

// Execute the same standalone function that is embedded into the home renderer.
const render = Function("return (" + mobileHomeChildren.toString() + ")")();
const renderChatHeadline = Function("return (" + mobileChatHomeHeadline.toString() + ")")();
const jsx = (type:string, props:unknown, key:string) => ({type,props,key});
const jsxs = jsx;
const cls = (...parts: any[]) => parts.filter(Boolean).join(" ");
const logo = {}, heading = {};
const copy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
const workMessage = { props: {id:"home.hero.workModeWhatShouldWeWorkOn"} };

test("wide layout switches the live chat headline and its spacer without changing the renderer message", () => {
  const g = globalThis as any;
  const keys = ["__codexUseHomeWide", "__codexUseIntl", "__codexMobileHomeHeadlineComp", "document", "MutationObserver"];
  const saved = keys.map(k => g[k]);
  try {
    let wide = false, disconnects = 0, updates = 0;
    let onChange: Function, subscribe: Function;
    g.document = { documentElement: { hasAttribute: (name: string) => name === "data-phone-wide" && wide } };
    g.MutationObserver = class {
      constructor(fn: Function) { onChange = fn; }
      observe(root: unknown, options: any) {
        expect(root).toBe(g.document.documentElement);
        expect(options.attributeFilter).toEqual(["data-phone-wide"]);
      }
      disconnect() { disconnects++; }
    };
    g.__codexUseHomeWide = homeLayoutHook({
      useSyncExternalStore(sub: Function, snapshot: Function) { subscribe = sub; return snapshot(); }
    });
    g.__codexUseIntl = () => ({locale: "zh-CN"});
    delete g.__codexMobileHomeHeadlineComp;
    const msg = {props: {id: "home.hero.noProjectWhatShouldWeBuild"}};
    const leading = {type: "button"};
    const visible = renderChatHeadline(jsx, msg, false, leading, cls, jsxs);
    const spacer = renderChatHeadline(jsx, msg, true);
    expect(spacer.type(spacer.props).props["data-solnext-home-guide"]).toBe("");
    const unsubscribe = subscribe!(() => updates++);
    wide = true;
    onChange!();
    const desktop = visible.type(visible.props);
    expect(desktop.props.className).toBe("heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5");
    const children = desktop.props.children.props.children;
    expect(children[0]).toBe(leading);
    expect(children[1].props.className).toBe("inline");
    expect(children[1].props.children).toBe(msg);
    expect(spacer.type(spacer.props).props.children).toBe(msg);
    wide = false;
    onChange!();
    expect(visible.type(visible.props).props.children.props.children[1].props["data-solnext-home-guide"]).toBe("");
    expect(updates).toBe(2);
    unsubscribe();
    expect(disconnects).toBe(1);
  } finally {
    keys.forEach((key, i) => { if (saved[i] === undefined) delete g[key]; else g[key] = saved[i]; });
  }
});

test("Chinese new chat shows the exact heading once, with or without a logo", () => {
  for (const locale of ["zh-CN", "zh", "zh_Hans_CN","zh-SG"]) {
    for (const icon of [logo,null]) {
      for (const title of ["我们要做什么？",copy,workMessage,["我们要","做什么？"]]) {
        const result = render(jsx, icon, heading, title, locale);
        expect(result).toHaveLength(2);
        expect(result[0]).toBe(icon);
        const guide = result[1];
        expect(guide.type).toBe("h1");
        expect(guide.props["data-solnext-home-guide"]).toBe("");
        expect(guide.props.children.map((x:any) => x.props.children)).toEqual([
          "自然语言对话，","Codex 自主判断调用 CLI 或虚拟屏执行任务"
        ]);
        expect(guide.props.children.map((x:any) => x.props.children).join("")).toBe(copy);
      }
    }
  }
});
test("keep pending, interactive project, custom and non-simplified headings unchanged", () => {
  const project = {key:"project-select", props:{children:"我们要做什么？"}};
  for (const title of [null,undefined,["选择",project],project,"其他",{props:{id:"custom.title"}}]) {
    expect(render(jsx, logo, heading, title, "zh-CN")).toEqual([logo,heading]);
    expect(render(jsx, null, heading, title, "zh-CN")[1]).toBe(heading);
  }
  for (const locale of ["en-US","ja","ko","zh-Hant","zh_TW","zh-HK","zh-MO",""]) {
    expect(render(jsx, logo, heading, workMessage, locale)).toEqual([logo,heading]);
  }
});
test("migrate only the legacy injected hero, keeping unrelated strings and project controls", () => {
  const stock = "variants:tY,children:[d,p]},P)";
  const unrelated = 'children:"我们要做什么？",projectSelect:button';
  for (const brand of ["solnext","codex go"]) {
    const old = 'variants:tY,children:(function mobileHomeChildren(jsx, logo, heading, title, locale) {\n' +
      'const copy = "直接用自然语言说出需求，' + brand + ' 会自行判断调用cli或者虚拟屏";\n' +
      'return jsx("p",{"data-solnext-home-guide":""});\n})(l.jsx,d,p,t,k.locale)},P)';
    const result = upgradeHomeHero(unrelated+old+unrelated);
    expect(result).toBe(unrelated+stock+unrelated);
    expect(upgradeHomeHero(result)).toBe(result);
    expect(() => upgradeHomeHero(old.replace("data-solnext-home-guide","data-other"))).toThrow();
  }
});

test("chat home headline renderer splits Chinese guide copy cleanly into two lines in zh-CN and never leaks Chinese on unset/non-zh-CN locales", () => {
  const prevIntl = (globalThis as any).__codexUseIntl;
  const prevComp = (globalThis as any).__codexMobileHomeHeadlineComp;
  const prevDoc = (globalThis as any).document;
  try {
    delete (globalThis as any).__codexMobileHomeHeadlineComp;
    delete (globalThis as any).__codexUseIntl;

    // 1. Explicit zh-CN renders balanced 2-line guide (visible + hidden spacer)
    (globalThis as any).document = { documentElement: { lang: "zh-CN" } };
    const hiddenWrap = renderChatHeadline(jsx, copy, true);
    expect(typeof hiddenWrap.type).toBe("function");
    const hidden = hiddenWrap.type(hiddenWrap.props);
    expect(hidden.type).toBe("h1");
    expect(hidden.props["data-solnext-home-guide"]).toBe("");
    expect(hidden.props.className).toBe("invisible");
    expect(hidden.props.children.map((x: any) => x.props.children)).toEqual([
      "自然语言对话，", "Codex 自主判断调用 CLI 或虚拟屏执行任务",
    ]);
    const visibleWrap = renderChatHeadline(jsx, copy, false, null, cls, jsxs);
    const visible = visibleWrap.type(visibleWrap.props);
    const guide = visible.props.children.props.children[1];
    expect(guide.type).toBe("h1");
    expect(guide.props["data-solnext-home-guide"]).toBe("");
    expect(guide.props.children.map((x: any) => x.props.children).join("")).toBe(copy);

    // 2. Unset/empty <html lang=""> AND missing document MUST NOT treat unset locale as zh-CN or leak Chinese text!
    for (const unsetDoc of [{ documentElement: { lang: "" } }, undefined]) {
      if (unsetDoc === undefined) delete (globalThis as any).document;
      else (globalThis as any).document = unsetDoc;
      for (const strInput of [copy, "我们要做什么？"]) {
        const visEl = renderChatHeadline(jsx, strInput, false, null, cls, jsxs);
        const vis = visEl.type(visEl.props);
        const h1 = vis.props.children.props.children[1];
        expect(vis.props.className).toContain("heading-xl");
        expect(h1.props["data-solnext-home-hero"]).toBe("");
        expect(h1.props["data-solnext-home-guide"]).toBeUndefined();
        expect(h1.props.children).toBe("What should we work on?");
        expect(String(h1.props.children)).not.toContain("自然语言对话");
        expect(String(h1.props.children)).not.toContain("我们要做什么");

        const hidEl = renderChatHeadline(jsx, strInput, true);
        const hid = hidEl.type(hidEl.props);
        expect(hid.props["data-solnext-home-hero"]).toBe("");
        expect(hid.props["data-solnext-home-guide"]).toBeUndefined();
        expect(hid.props.children).toBe("What should we work on?");
      }
    }

    // 3. English or custom headline keeps stock heading-xl untouched
    const english = renderChatHeadline(jsx, "What should we work on?", false, null, cls, jsxs);
    expect(english.props.className).toContain("heading-xl");
  } finally {
    if (prevIntl === undefined) delete (globalThis as any).__codexUseIntl; else (globalThis as any).__codexUseIntl = prevIntl;
    if (prevComp === undefined) delete (globalThis as any).__codexMobileHomeHeadlineComp; else (globalThis as any).__codexMobileHomeHeadlineComp = prevComp;
    if (prevDoc === undefined) delete (globalThis as any).document; else (globalThis as any).document = prevDoc;
  }
});

test("work home FormattedMessage headline uses a stable live-locale component for all 67 locales", () => {
  const prevIntl = (globalThis as any).__codexUseIntl;
  const prevComp = (globalThis as any).__codexMobileHomeHeadlineComp;
  const prevDoc = (globalThis as any).document;
  try {
    delete (globalThis as any).__codexMobileHomeHeadlineComp;
    let activeLocale = "zh-CN";
    const formatMock = (loc: string) => (desc: { id: string; defaultMessage?: string }) =>
      loc === "ja-JP" ? "何に取り組みましょうか？"
        : loc === "zh-CN" ? copy
        : loc ? `[${loc}] ${desc.defaultMessage || "What should we work on?"}`
        : (desc.defaultMessage || "What should we work on?");
    (globalThis as any).__codexUseIntl = () => ({ locale: activeLocale, formatMessage: formatMock(activeLocale) });
    (globalThis as any).document = { documentElement: { lang: activeLocale } };

    for (const msgId of ["home.hero.workModeWhatShouldWeWorkOn", "home.hero.noProjectWhatShouldWeBuild"]) {
      const workEl = { type: "FormattedMessage", props: { id: msgId } };
      const first = renderChatHeadline(jsx, workEl, false, null, cls, jsxs);
      const second = renderChatHeadline(jsx, workEl, false, null, cls, jsxs);
      // Must return the exact same component reference so React never remounts it
      expect(typeof first.type).toBe("function");
      expect(first.type).toBe(second.type);
      expect(first.key).toBe("home-guide");

      // String path also returns the exact same stable component reference!
      const strWrap = renderChatHeadline(jsx, copy, false, null, cls, jsxs);
      expect(strWrap.type).toBe(first.type);

      // Simplified Chinese renders balanced 2-line guide (visible + hidden spacer)
      for (const loc of ["zh-CN", "zh", "zh-Hans-CN", "zh-SG"]) {
        activeLocale = loc;
        const vis = first.type(first.props);
        const guide = vis.props.children.props.children[1];
        expect(guide.type).toBe("h1");
        expect(guide.props["data-solnext-home-guide"]).toBe("");
        expect(guide.props.children.map((x: any) => x.props.children).join("")).toBe(copy);

        const spacerWrap = renderChatHeadline(jsx, workEl, true);
        expect(spacerWrap.key).toBe("home-guide-spacer");
        const spacer = spacerWrap.type(spacerWrap.props);
        expect(spacer.type).toBe("h1");
        expect(spacer.props["data-solnext-home-guide"]).toBe("");
        expect(spacer.props["aria-hidden"]).toBe(true);
        expect(spacer.props.inert).toBe(true);
        expect(spacer.props.className).toBe("invisible");
      }

      // Live switch to ja-JP, en-US, zh-TW, zh-HK, ko-KR, empty renders native localized headline
      for (const loc of ["ja-JP", "en-US", "zh-TW", "zh-HK", "zh-MO", "ko-KR", ""]) {
        activeLocale = loc;
        (globalThis as any).document = { documentElement: { lang: loc } };
        const vis = first.type(first.props);
        expect(vis.props.className).toContain("heading-xl");
        const h1 = vis.props.children.props.children[1];
        expect(h1.type).toBe("h1");
        expect(h1.props["data-solnext-home-hero"]).toBe("");
        expect(h1.props["data-solnext-home-guide"]).toBeUndefined();
        expect(h1.props.children).toBe(workEl);

        const spacerWrap = renderChatHeadline(jsx, workEl, true);
        const spacer = spacerWrap.type(spacerWrap.props);
        expect(spacer.type).toBe("h1");
        expect(spacer.props["data-solnext-home-hero"]).toBe("");
        expect(spacer.props["aria-hidden"]).toBe(true);
        expect(spacer.props.inert).toBe(true);
        expect(spacer.props.className).toContain("heading-xl invisible");
      }

      // Switching back to zh-CN restores the guide dynamically without re-calling renderChatHeadline
      activeLocale = "zh-CN";
      const backToZh = first.type(first.props);
      expect(backToZh.props.children.props.children[1].props["data-solnext-home-guide"]).toBe("");

      // Test ALL 67 supported locales from i18n.js on BOTH FormattedMessage element AND string paths,
      // asserting BOTH attributes AND actual displayed text (zero Simplified Chinese leak!).
      expect(i18n.supportedLocales.length).toBe(67);
      for (const loc of i18n.supportedLocales as string[]) {
        activeLocale = loc;
        (globalThis as any).document = { documentElement: { lang: loc } };
        const isZhCn = loc === "zh-CN";

        // 1. FormattedMessage element path
        const visEl = first.type(first.props);
        const spacerWrapEl = renderChatHeadline(jsx, workEl, true);
        const spacerEl = spacerWrapEl.type(spacerWrapEl.props);
        if (isZhCn) {
          const g = visEl.props.children.props.children[1];
          expect(g.props["data-solnext-home-guide"]).toBe("");
          expect(g.props["data-solnext-home-hero"]).toBeUndefined();
          expect(g.props.children.map((x: any) => x.props.children).join("")).toBe(copy);
          expect(spacerEl.props["data-solnext-home-guide"]).toBe("");
          expect(spacerEl.props.children.map((x: any) => x.props.children).join("")).toBe(copy);
        } else {
          expect(visEl.props.className).toContain("heading-xl");
          const h1 = visEl.props.children.props.children[1];
          expect(h1.props["data-solnext-home-hero"]).toBe("");
          expect(h1.props["data-solnext-home-guide"]).toBeUndefined();
          expect(h1.props.children).toBe(workEl);
          expect(spacerEl.props["data-solnext-home-hero"]).toBe("");
          expect(spacerEl.props["data-solnext-home-guide"]).toBeUndefined();
          expect(spacerEl.props.children).toBe(workEl);
        }

        // 2. String path (even if given Chinese copy or "我们要做什么？", non-zh-CN NEVER emits Chinese text!)
        for (const strInput of [copy, "我们要做什么？"]) {
          const visStrWrap = renderChatHeadline(jsx, strInput, false, null, cls, jsxs);
          const hidStrWrap = renderChatHeadline(jsx, strInput, true);
          const visStr = visStrWrap.type(visStrWrap.props);
          const hidStr = hidStrWrap.type(hidStrWrap.props);
          if (isZhCn) {
            const g = visStr.props.children.props.children[1];
            expect(g.props["data-solnext-home-guide"]).toBe("");
            expect(g.props.children.map((x: any) => x.props.children).join("")).toBe(copy);
            expect(hidStr.props["data-solnext-home-guide"]).toBe("");
            expect(hidStr.props.children.map((x: any) => x.props.children).join("")).toBe(copy);
          } else {
            const expectedText = formatMock(loc)({ id: "home.hero.workModeWhatShouldWeWorkOn", defaultMessage: "What should we work on?" });
            const h1 = visStr.props.children.props.children[1];
            expect(visStr.props.className).toContain("heading-xl");
            expect(h1.props["data-solnext-home-hero"]).toBe("");
            expect(h1.props["data-solnext-home-guide"]).toBeUndefined();
            expect(h1.props.children).toBe(expectedText);
            expect(String(h1.props.children)).not.toContain("自然语言对话");
            expect(String(h1.props.children)).not.toContain("我们要做什么");
            expect(hidStr.props["data-solnext-home-hero"]).toBe("");
            expect(hidStr.props["data-solnext-home-guide"]).toBeUndefined();
            expect(hidStr.props.children).toBe(expectedText);
          }
        }
      }

      // Even if intl.formatMessage returns stale Simplified Chinese under ja-JP, guard falls back to English default!
      (globalThis as any).__codexUseIntl = () => ({ locale: "ja-JP", formatMessage: () => copy });
      (globalThis as any).document = { documentElement: { lang: "ja-JP" } };
      const guardedStr = renderChatHeadline(jsx, copy, false, null, cls, jsxs);
      const guardedVis = guardedStr.type(guardedStr.props);
      expect(guardedVis.props.children.props.children[1].props.children).toBe("What should we work on?");

      // Missing <IntlProvider> (where __codexUseIntl throws) NEVER crashes MobileHomeHeadline and NEVER returns a raw
      // <FormattedMessage> element (which would throw inside React without a provider) — always returns a safe plain string!
      (globalThis as any).__codexUseIntl = () => {
        throw new Error("[React Intl] Could not find required `intl` object.");
      };
      const workElWithDefault = { type: "FormattedMessage", props: { id: msgId, defaultMessage: "What should we work on?" } };
      const wrappedWithDefault = renderChatHeadline(jsx, workElWithDefault, false, null, cls, jsxs);
      for (const fallbackLoc of ["ja-JP", "en-US", ""]) {
        (globalThis as any).document = { documentElement: { lang: fallbackLoc } };
        const fallbackEl = first.type(first.props);
        expect(fallbackEl.props.className).toContain("heading-xl");
        const fallbackH1 = fallbackEl.props.children.props.children[1];
        expect(fallbackH1.props["data-solnext-home-hero"]).toBe("");
        expect(typeof fallbackH1.props.children).toBe("string");
        expect(fallbackH1.props.children).toBe("What should we work on?");

        const fallbackWithDm = wrappedWithDefault.type(wrappedWithDefault.props);
        const dmH1 = fallbackWithDm.props.children.props.children[1];
        expect(typeof dmH1.props.children).toBe("string");
        expect(dmH1.props.children).toBe("What should we work on?");

        const fallbackSpacer = renderChatHeadline(jsx, workEl, true);
        const spacerOut = fallbackSpacer.type(fallbackSpacer.props);
        expect(typeof spacerOut.props.children).toBe("string");
        expect(spacerOut.props.children).toBe("What should we work on?");

        const fallbackStr = renderChatHeadline(jsx, copy, false, null, cls, jsxs);
        expect(fallbackStr.type(fallbackStr.props).props.children.props.children[1].props.children).toBe("What should we work on?");
      }
      (globalThis as any).document = { documentElement: { lang: "zh-CN" } };
      const fallbackZh = first.type(first.props);
      expect(fallbackZh.props.children.props.children[1].props["data-solnext-home-guide"]).toBe("");
      (globalThis as any).__codexUseIntl = () => ({ locale: activeLocale, formatMessage: formatMock(activeLocale) });
    }
  } finally {
    if (prevIntl === undefined) delete (globalThis as any).__codexUseIntl; else (globalThis as any).__codexUseIntl = prevIntl;
    if (prevComp === undefined) delete (globalThis as any).__codexMobileHomeHeadlineComp; else (globalThis as any).__codexMobileHomeHeadlineComp = prevComp;
    if (prevDoc === undefined) delete (globalThis as any).document; else (globalThis as any).document = prevDoc;
  }
});

test("patched 451501 react-intl per-provider snapshot store avoids double renders on active consumers, wakes hidden <Activity> once, and isolates sibling providers (P2-4, R4-P3-1)", () => {
  const patchesSrc = readFileSync(new URL("../renderer-patches.mjs", import.meta.url), "utf8");
  const yBefore = patchesSrc.match(/const intlYBefore = "(.*?)";/)?.[1];
  const yLegacy = patchesSrc.match(/const intlYLegacy = "(.*?)";/)?.[1];
  const yAfter = patchesSrc.match(/const intlYAfter = "(.*?)";/)?.[1];
  const tBefore = patchesSrc.match(/const intlTBefore = "(.*?)";/)?.[1];
  const tLegacy = patchesSrc.match(/const intlTLegacy = "(.*?)";/)?.[1];
  const tR4Legacy = patchesSrc.match(/const intlTR4Legacy = "(.*?)";/)?.[1];
  const tAfter = patchesSrc.match(/const intlTAfter = "(.*?)";/)?.[1];
  expect(yBefore).toBeDefined();
  expect(yLegacy).toBeDefined();
  expect(yAfter).toBeDefined();
  expect(tBefore).toBeDefined();
  expect(tLegacy).toBeDefined();
  expect(tR4Legacy).toBeDefined();
  expect(tAfter).toBeDefined();

  // Verify upgradeIntlStore cleanly normalizes BOTH Round-1/2/3 global-store AND Round-4 counter-store patches back to stock
  const legacyChunk = `prefix;${yLegacy}middle;${tLegacy}suffix`;
  const normalizedLegacy = upgradeIntlStore(legacyChunk);
  expect(normalizedLegacy).toBe(`prefix;${yBefore}middle;${tBefore}suffix`);
  expect(upgradeIntlStore(normalizedLegacy)).toBe(normalizedLegacy);

  const r4Chunk = `prefix;${yAfter}middle;${tR4Legacy}suffix`;
  const normalizedR4 = upgradeIntlStore(r4Chunk);
  expect(normalizedR4).toBe(`prefix;${yAfter}middle;${tBefore}suffix`);
  expect(upgradeIntlStore(normalizedR4)).toBe(normalizedR4);

  const prevGlobalUseIntl = (globalThis as any).__codexUseIntl;
  try {
    // Lightweight multi-provider mock React faithfully modeling BOTH:
    //  1) useContext(p) propagation to active visible consumers on provider render
    //  2) useSyncExternalStore Object.is(cachedSnapshot, getSnapshot()) bailout on store notify
    type ConsumerState = {
      fiber: ProviderFiber;
      hidden: boolean;
      unsubscribe: Function;
      lastSnap: any;
      renders: number;
      locale: string;
      rerenderFromContext: () => void;
    };
    type ProviderFiber = {
      refs: any[];
      refIdx: number;
      lastEffectDeps: any[] | null;
      pendingEffects: Array<{ fn: Function; deps: any[] }>;
      ctxValues: Map<any, any>;
      consumers: Set<ConsumerState>;
    };
    const makeFiber = (): ProviderFiber => ({
      refs: [],
      refIdx: 0,
      lastEffectDeps: null,
      pendingEffects: [],
      ctxValues: new Map(),
      consumers: new Set(),
    });
    let activeFiber: ProviderFiber | null = null;
    let activeCtxMap: Map<any, any> = new Map();
    const subCounts = new WeakMap<any, number>();

    const mockReact = {
      createContext: (init: any) => {
        const ctx: any = { _default: init };
        ctx.Provider = { __ctx: ctx };
        return ctx;
      },
      useContext: (ctx: any) => (activeCtxMap.has(ctx) ? activeCtxMap.get(ctx) : ctx._default),
      useRef: (init: any) => {
        const f = activeFiber!;
        const idx = f.refIdx++;
        if (!(idx in f.refs)) f.refs[idx] = { current: init };
        return f.refs[idx];
      },
      useEffect: (fn: Function, deps: any[]) => {
        const f = activeFiber!;
        if (!f.lastEffectDeps || deps.some((d, i) => d !== f.lastEffectDeps![i])) {
          f.lastEffectDeps = deps;
          f.pendingEffects.push({ fn, deps });
        }
      },
      useSyncExternalStore: (subscribe: Function, getSnapshot: Function) => {
        const snap = getSnapshot();
        (mockReact as any).__lastSub = { subscribe, getSnapshot, snap };
        return snap;
      },
    };
    const mockJsx = {
      jsx: (type: any, props: any) => {
        if (type && type.__ctx && activeFiber) {
          activeFiber.ctxValues.set(type.__ctx, props.value);
        }
        return { type, props };
      },
    };
    const createIntl = (cfg: any) => ({ ...cfg, formatMessage: (d: any) => `${cfg.locale}:${d.id}` });
    const shallowEq = (a: any, b: any) => a === b || (a && b && Object.keys(a).length === Object.keys(b).length && Object.keys(a).every((k) => a[k] === b[k]));
    const assertIntl = (x: any) => { if (!x) throw new Error("Missing intl"); };

    const snippet = `
      const o = mockReact, s = mockJsx, a = { M: () => ({}) }, u = { defaultLocale: "en-US" };
      const c = assertIntl, f = shallowEq, C = createIntl;
      ${yAfter}
      function T(e) {
        var t;
        let r = o.useRef(a.M()), i = o.useRef(void 0), n = o.useRef(void 0), l = {};
        for (let k in e) void 0 !== e[k] && (l[k] = e[k]);
        let h = { locale: (t = { ...u, ...l }).locale, messages: t.messages };
        ${tAfter}
      }
      return { y, T, intlCtx: p, storeCtx: __sp };
    `;
    const mod = Function("mockReact", "mockJsx", "assertIntl", "shallowEq", "createIntl", snippet)(
      mockReact, mockJsx, assertIntl, shallowEq, createIntl,
    );

    const renderProvider = (fiber: ProviderFiber, locale: string, messages: Record<string, string>) => {
      const prevIntl = fiber.ctxValues.get(mod.intlCtx);
      activeFiber = fiber;
      fiber.refIdx = 0;
      mod.T({ locale, messages, children: null });
      activeFiber = null;
      const nextIntl = fiber.ctxValues.get(mod.intlCtx);
      // React propagates changed context value (p) synchronously to active (non-hidden) consumers during render;
      // hidden <Activity mode="hidden"> consumers bail out (modeling the React 19 lazy context bug!).
      if (!Object.is(prevIntl, nextIntl)) {
        for (const consumer of fiber.consumers) {
          if (!consumer.hidden) consumer.rerenderFromContext();
        }
      }
      const effects = fiber.pendingEffects.splice(0);
      return {
        intl: nextIntl,
        store: fiber.ctxValues.get(mod.storeCtx),
        flushEffects: () => { for (const ef of effects) ef.fn(); },
      };
    };

    const mountConsumer = (fiber: ProviderFiber) => {
      activeCtxMap = fiber.ctxValues;
      const intl = mod.y();
      const { subscribe, getSnapshot, snap } = (mockReact as any).__lastSub;
      const store = fiber.ctxValues.get(mod.storeCtx);
      const entry: ConsumerState = {
        fiber,
        hidden: false,
        unsubscribe: () => {},
        lastSnap: snap,
        renders: 1,
        locale: intl.locale,
        rerenderFromContext: () => {
          activeCtxMap = fiber.ctxValues;
          const fresh = mod.y();
          entry.lastSnap = (mockReact as any).__lastSub.snap;
          entry.renders++;
          entry.locale = fresh.locale;
        },
      };
      const trackedSub = (fn: Function) => {
        subCounts.set(store, (subCounts.get(store) ?? 0) + 1);
        const rawUnsub = subscribe(fn);
        return () => {
          subCounts.set(store, Math.max(0, (subCounts.get(store) ?? 1) - 1));
          rawUnsub();
        };
      };
      // Models React's handleStoreChange: checks Object.is(cachedSnap, getSnapshot()) before forcing re-render!
      const onChange = () => {
        const nextSnap = getSnapshot();
        if (!Object.is(nextSnap, entry.lastSnap)) {
          entry.lastSnap = nextSnap;
          entry.renders++;
          activeCtxMap = fiber.ctxValues;
          entry.locale = mod.y().locale;
        }
      };
      entry.unsubscribe = trackedSub(onChange);
      fiber.consumers.add(entry);
      return { entry, subscribe: trackedSub, getSnapshot, onChange, store };
    };

    // 1. Mount sibling Provider A (stable main app in zh-CN) and Provider B (widget in en-US)
    const fiberA = makeFiber();
    const fiberB = makeFiber();
    const a1 = renderProvider(fiberA, "zh-CN", { a: "你好" });
    const b1 = renderProvider(fiberB, "en-US", { w: "Widget" });
    expect(a1.store).not.toBe(b1.store);
    expect(a1.store.get()).toBe(a1.intl);
    expect(b1.store.get()).toBe(b1.intl);
    a1.flushEffects();
    b1.flushEffects();

    const activeA = mountConsumer(fiberA);
    const hiddenA = mountConsumer(fiberA);
    const activeB = mountConsumer(fiberB);
    expect(activeA.entry.renders).toBe(1);
    expect(activeA.entry.locale).toBe("zh-CN");
    expect(activeB.entry.renders).toBe(1);
    expect(activeB.entry.locale).toBe("en-US");

    // 2. Sibling-provider isolation: Provider B re-renders 3x with fresh messages: {} objects.
    //    Provider B renders activeB once per update (NO double render: 1 -> 2 -> 3 -> 4),
    //    while Provider A's consumers stay strictly at 1 -> 1 -> 1 -> 1!
    for (let step = 1; step <= 3; step++) {
      const bn = renderProvider(fiberB, "en-US", {});
      expect(bn.store).toBe(b1.store); // constant-identity store ref!
      expect(activeB.entry.renders).toBe(1 + step); // 1 render via useContext
      bn.flushEffects();
      // ZERO 2nd render after useEffect notify because Object.is(cachedSnap, get()) === true!
      expect(activeB.entry.renders).toBe(1 + step);
      expect(activeA.entry.renders).toBe(1);
      expect(hiddenA.entry.renders).toBe(1);
    }

    // 3. Simulate <Activity mode="hidden"> under Provider A: unsubscribe while keeping cached snapshot (intl_zh)
    hiddenA.entry.hidden = true;
    hiddenA.entry.unsubscribe();
    expect(subCounts.get(a1.store)).toBe(1);

    // 4. Provider A switches live zh-CN -> ja-JP while hiddenA is hidden:
    //    activeA renders ONCE via useContext(p) (1 -> 2), and flushEffects() causes ZERO 2nd render (stays 2)!
    const a2 = renderProvider(fiberA, "ja-JP", { a: "こんにちは" });
    expect(a2.store).toBe(a1.store);
    expect(a1.store.get()).toBe(a2.intl);
    expect(activeA.entry.renders).toBe(2);
    expect(activeA.entry.locale).toBe("ja-JP");
    expect(hiddenA.entry.renders).toBe(1);
    expect(hiddenA.entry.locale).toBe("zh-CN");
    a2.flushEffects();
    // Critical R4-P3-1 invariant: activeA stays strictly at 2 (ZERO 2nd render after useEffect!)
    expect(activeA.entry.renders).toBe(2);
    expect(activeA.entry.locale).toBe("ja-JP");
    // Provider B was completely unaffected by Provider A's locale switch!
    expect(activeB.entry.renders).toBe(4);

    // 5. Simulate <Activity mode="visible"> reveal: re-subscribe & detect Object.is(intl_zh, intl_ja) === false -> wakes ONCE!
    hiddenA.entry.hidden = false;
    expect(Object.is(hiddenA.getSnapshot(), hiddenA.entry.lastSnap)).toBe(false);
    hiddenA.entry.unsubscribe = hiddenA.subscribe(hiddenA.onChange);
    hiddenA.onChange();
    expect(hiddenA.entry.renders).toBe(2);
    expect(hiddenA.entry.locale).toBe("ja-JP");
    // Subsequent notify causes zero extra render
    a1.store.notify();
    expect(hiddenA.entry.renders).toBe(2);
    expect(activeA.entry.renders).toBe(2);

    // 6. StrictMode double-effect & unmount cleanup leaves zero leaked subscribers on both providers
    const strictUnsub = hiddenA.subscribe(() => {});
    strictUnsub();
    activeA.entry.unsubscribe();
    hiddenA.entry.unsubscribe();
    activeB.entry.unsubscribe();
    expect(subCounts.get(a1.store)).toBe(0);
    expect(subCounts.get(b1.store)).toBe(0);
    expect((globalThis as any).__codexUseIntl).toBe(mod.y);
  } finally {
    if (prevGlobalUseIntl === undefined) delete (globalThis as any).__codexUseIntl;
    else (globalThis as any).__codexUseIntl = prevGlobalUseIntl;
  }
});

test("upgradeChatHomeHeadline migrates legacy Build 1102 patched slots idempotently", () => {
  const legacyBody = 'function mobileChatHomeHeadline(jsx, headline, hidden, leading, cls, jsxs) {\n' +
    '  const copy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";\n' +
    '  return jsx("h1",{"data-solnext-home-guide":""});\n}';
  const legacySrc =
    'before;n=(' + legacyBody + ')(o.jsx,m,!0),d[1]=m;' +
    'children:(' + legacyBody + ')(o.jsx,m,!1,h,a.A,o.jsxs)},"chat-home-headline")';
  const upgraded = upgradeChatHomeHeadline(legacySrc);
  expect(upgraded).toContain('n=(0,o.jsx)("h1",{"aria-hidden":!0,inert:!0,className:"heading-xl invisible font-normal whitespace-pre-wrap browser:min-h-10.5",children:m})');
  expect(upgraded).toContain('children:(0,o.jsx)("div",{className:"heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5"');
  expect(upgraded).not.toContain("mobileChatHomeHeadline");
  expect(upgradeChatHomeHeadline(upgraded)).toBe(upgraded);
  expect(() => upgradeChatHomeHeadline(legacySrc.replaceAll("data-solnext-home-guide", "data-other"))).toThrow();
});
