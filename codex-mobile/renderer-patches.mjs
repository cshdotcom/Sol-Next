// Apply only to the user's pinned desktop version. The same function handles
// the original archive and rebuilding a previously produced private APK.
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import {createHash} from "node:crypto";
import {checkWebIndex} from "./web-pack.mjs";

// Both previous choices use the same local composer. Do not dispatch a mode
// change on upgrade: it navigates, can replace drafts and writes the user's
// conversation detail preference. Keep normal project selection and formatting.
const homePrompt = [
  'id:"home.hero.noProjectWhatShouldWeBuild",defaultMessage:"What should we build?"',
  'id:/*mobile-home*/"home.hero.workModeWhatShouldWeWorkOn",defaultMessage:"What should we work on?"',
];
const homeCopy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
const zhLocaleAsset = "/assets/locales/zh-CN.keys.9a4479b386f00385.1d8f3847cbd1412d.json.codex-gzip";
const zhHomeIndex = 23423;

// Serialize into the pinned hero. Its actual child is either a string, a
// FormattedMessage (work mode has no logo), or the live project selector.
export function mobileHomeChildren(jsx, logo, heading, title, locale) {
  if (!/^zh(?:[-_]|$)/i.test(locale || "") || /^zh[-_](?:Hant|TW|HK|MO)(?:[-_]|$)/i.test(locale))
    return [logo, heading];
  const copy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
  // Never inspect a project name or descend into nested interactive children.
  const text = Array.isArray(title) && title.every(x => typeof x === "string") ? title.join("") : title;
  if (text !== copy && text !== "我们要做什么？" && text?.props?.id !== "home.hero.workModeWhatShouldWeWorkOn")
    return [logo, heading];
  const split = copy.indexOf("，") + 1;
  const guide = jsx("h1", {
    "data-solnext-home-guide": "",
    children: [
      jsx("span", {children: copy.slice(0, split)}, "intro"),
      jsx("span", {children: copy.slice(split)}, "detail"),
    ],
  }, "home-guide");
  return [logo, guide];
}

export function mobileChatHomeHeadline(jsx, headline, hidden, leading, cls, jsxs) {
  const copy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
  const text = Array.isArray(headline) && headline.every(x => typeof x === "string") ? headline.join("") : headline;
  const isZhString = text === copy || text === "我们要做什么？";
  const msgId = headline?.props?.id;
  if (isZhString || msgId === "home.hero.workModeWhatShouldWeWorkOn" || msgId === "home.hero.noProjectWhatShouldWeBuild") {
    const Comp = (globalThis.__codexMobileHomeHeadlineComp ??= function MobileHomeHeadline(p) {
      const guideCopy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
      const fallbackDefault = "What should we work on?";
      let intl;
      try { intl = globalThis.__codexUseIntl?.(); } catch {}
      const loc = intl?.locale || globalThis.document?.documentElement?.lang || "";
      const isZhCn = /^zh(?:[-_]|$)/i.test(loc) && !/^zh[-_](?:Hant|TW|HK|MO)(?:[-_]|$)/i.test(loc);
      if (isZhCn) {
        const split = guideCopy.indexOf("，") + 1;
        const hProps = p.hidden
          ? {"aria-hidden": true, inert: true, "data-solnext-home-guide": "", className: "invisible"}
          : {"data-solnext-home-guide": ""};
        const guide = p.jsx("h1", {
          ...hProps,
          children: [
            p.jsx("span", {children: guideCopy.slice(0, split)}, "intro"),
            p.jsx("span", {children: guideCopy.slice(split)}, "detail"),
          ],
        }, p.hidden ? "home-guide-spacer" : "home-guide");
        if (p.hidden) return guide;
        return p.jsx("div", {
          className: "text-default browser:min-h-10.5",
          children: p.jsxs("div", {
            className: p.cls("relative inline-block max-w-full", p.leading != null && "browser:inline-flex browser:min-h-10.5 browser:items-baseline"),
            children: [p.leading, guide],
          }),
        });
      }
      let child = p.headline;
      if (p.isZhString) {
        let formatted = "";
        try {
          if (typeof intl?.formatMessage === "function") {
            formatted = intl.formatMessage({
              id: "home.hero.workModeWhatShouldWeWorkOn",
              defaultMessage: fallbackDefault,
            });
          }
        } catch {}
        child = typeof formatted === "string" && formatted && formatted !== guideCopy && formatted !== "我们要做什么？"
          ? formatted
          : fallbackDefault;
      } else if (!intl) {
        const dm = p.headline?.props?.defaultMessage;
        child = typeof dm === "string" && dm && dm !== guideCopy && dm !== "我们要做什么？"
          ? dm
          : fallbackDefault;
      }
      if (p.hidden) {
        return p.jsx("h1", {
          "aria-hidden": true,
          inert: true,
          "data-solnext-home-hero": "",
          className: "heading-xl invisible font-normal whitespace-pre-wrap browser:min-h-10.5",
          children: child,
        });
      }
      return p.jsx("div", {
        className: "heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5",
        children: p.jsxs("div", {
          className: p.cls("relative inline-block max-w-full", p.leading != null && "browser:inline-flex browser:min-h-10.5 browser:items-baseline"),
          children: [p.leading, p.jsx("h1", {className: "inline", "data-solnext-home-hero": "", children: child})],
        }),
      });
    });
    return jsx(Comp, {headline, hidden, leading, cls, jsx, jsxs, isZhString}, hidden ? "home-guide-spacer" : "home-guide");
  }
  if (hidden) {
    return jsx("h1", {
      "aria-hidden": true,
      inert: true,
      className: "heading-xl invisible font-normal whitespace-pre-wrap browser:min-h-10.5",
      children: headline,
    });
  }
  return jsx("div", {
    className: "heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5",
    children: jsxs("div", {
      className: cls("relative inline-block max-w-full", leading != null && "browser:inline-flex browser:min-h-10.5 browser:items-baseline"),
      children: [leading, jsx("h1", {className: "inline", children: headline})],
    }),
  });
}

const desktopHero = "variants:tY,children:[d,p]},P)";
// Pass u (the rendered title), not t (which can refer to a different project
// while switching). Replace only an older injected function on APK rebuilds.
const phoneHero = `variants:tY,children:(${mobileHomeChildren.toString()})(l.jsx,d,p,u,k.locale)},P)`;
const desktopChatSpacer = 'n=(0,o.jsx)("h1",{"aria-hidden":!0,inert:!0,className:"heading-xl invisible font-normal whitespace-pre-wrap browser:min-h-10.5",children:m})';
const phoneChatSpacer = `n=(${mobileChatHomeHeadline.toString()})(o.jsx,m,!0)`;
const desktopChatVisible = 'children:(0,o.jsx)("div",{className:"heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5",children:(0,o.jsxs)("div",{className:a.A("relative inline-block max-w-full",null!=h&&"browser:inline-flex browser:min-h-10.5 browser:items-baseline"),children:[h,(0,o.jsx)("h1",{className:"inline",children:m})]})})';
const phoneChatVisible = `children:(${mobileChatHomeHeadline.toString()})(o.jsx,m,!1,h,a.A,o.jsxs)`;
export function upgradeHomeHero(source) {
  if (source.includes(desktopHero) || source.includes(phoneHero)) return source;
  const start = source.indexOf("variants:tY,children:(function mobileHomeChildren(");
  const tail = ")(l.jsx,d,p,t,k.locale)},P)";
  const end = source.indexOf(tail, start);
  if (start < 0 || end < start || end - start > 1200 ||
      !source.slice(start,end).includes('"data-solnext-home-guide"')) throw Error("Incompatible mobile home hero");
  return source.slice(0,start) + desktopHero + source.slice(end + tail.length);
}

export function upgradeChatHomeHeadline(source) {
  const slots = [
    ["n=(function mobileChatHomeHeadline(", ")(o.jsx,m,!0)", desktopChatSpacer, phoneChatSpacer],
    ["children:(function mobileChatHomeHeadline(", ")(o.jsx,m,!1,h,a.A,o.jsxs)", desktopChatVisible, phoneChatVisible],
  ];
  let out = source;
  for (const [prefix, tail, desktop, phone] of slots) {
    if (out.includes(desktop) || out.includes(phone)) continue;
    const start = out.indexOf(prefix);
    const end = start < 0 ? -1 : out.indexOf(tail, start);
    if (start < 0 || end < start || end - start > 8000 ||
        !out.slice(start, end).includes('"data-solnext-home-guide"')) {
      throw Error("Incompatible mobile chat home headline");
    }
    out = out.slice(0, start) + desktop + out.slice(end + tail.length);
  }
  return out;
}

// React 19 <Activity mode="hidden"> can skip lazy context propagation for
// bailed-out FormattedMessage consumers when IntlProvider updates while hidden
// and a second commit occurs before reveal. Notify useIntl subscribers via a
// per-IntlProvider external snapshot store (constant-identity context ref whose
// snapshot is `n.current` itself) so active visible consumers avoid a 2nd render
// via Object.is(n.current, get()) while hidden <Activity> consumers wake once on reveal.
const intlYBefore = "let p=o.createContext(null),m=p.Provider;function y(){let e=o.useContext(p);return c(e),e}";
const intlYLegacy = "let p=o.createContext(null),m=p.Provider,__intlRev=0,__intlSubs=new Set;const __subIntl=fn=>(__intlSubs.add(fn),()=>__intlSubs.delete(fn)),__getIntlRev=()=>__intlRev;function y(){o.useSyncExternalStore(__subIntl,__getIntlRev,__getIntlRev);let e=o.useContext(p);return c(e),e}globalThis.__codexUseIntl=y;";
const intlYAfter = "let p=o.createContext(null),m=p.Provider,__sp=o.createContext(null),__np=()=>()=>{},__nz=()=>0;function y(){let __st=o.useContext(__sp);o.useSyncExternalStore(__st?__st.sub:__np,__st?__st.get:__nz,__st?__st.get:__nz);let e=o.useContext(p);return c(e),e}globalThis.__codexUseIntl=y;";
const intlTBefore = "return i.current&&f(i.current,h)||(i.current=h,n.current=C(h,r.current)),c(n.current),(0,s.jsx)(m,{value:n.current,children:e.children})";
const intlTLegacy = "i.current&&f(i.current,h)||(i.current=h,n.current=C(h,r.current)),c(n.current);let __prev=o.useRef(n.current);return o.useEffect(()=>{if(__prev.current!==n.current){__prev.current=n.current;__intlRev++;__intlSubs.forEach(fn=>fn())}},[n.current]),(0,s.jsx)(m,{value:n.current,children:e.children})";
const intlTR4Legacy = "i.current&&f(i.current,h)||(i.current=h,n.current=C(h,r.current)),c(n.current);let __prev=o.useRef(n.current),__st=o.useRef(null);if(!__st.current){let __r=0,__s=new Set;__st.current={sub:fn=>(__s.add(fn),()=>{__s.delete(fn)}),get:()=>__r,bump:()=>{__r++;__s.forEach(fn=>fn())}}}return o.useEffect(()=>{if(__prev.current!==n.current){__prev.current=n.current;__st.current.bump()}},[n.current]),(0,s.jsx)(__sp.Provider,{value:__st.current,children:(0,s.jsx)(m,{value:n.current,children:e.children})})";
const intlTAfter = "i.current&&f(i.current,h)||(i.current=h,n.current=C(h,r.current)),c(n.current);let __prev=o.useRef(n.current),__st=o.useRef(null);if(!__st.current){let __s=new Set;__st.current={sub:fn=>(__s.add(fn),()=>{__s.delete(fn)}),get:()=>n.current,notify:()=>{__s.forEach(fn=>fn())}}}return o.useEffect(()=>{if(__prev.current!==n.current){__prev.current=n.current;__st.current.notify()}},[n.current]),(0,s.jsx)(__sp.Provider,{value:__st.current,children:(0,s.jsx)(m,{value:n.current,children:e.children})})";

export function upgradeIntlStore(source) {
  return source
    .replace(intlYLegacy, () => intlYBefore)
    .replace(intlTLegacy, () => intlTBefore)
    .replace(intlTR4Legacy, () => intlTBefore);
}

// Keep the user's animation preference in both stages of the pinned renderer.
// Desktop 26.1218 already performs native settled-paragraph compaction in this
// chunk (`compacted:!0`), so only gate the streaming queue and fade stage.
const chatAsset = "509236.8d4d50043d.js";
const chatDigest = "e0faedbcb46973350f51a666a1c934a42803a797d90087b0ddc8854868c04466";
const chatOriginal = "p=t.isStreaming&&(t.animate??!0)&&!d,h=null==n";
const chatMobile = chatOriginal.replace(",h=null==n",
  '&&(t.textStyle?.kind!=="assistant-message"||globalThis.__mobileReplyAnimation===true),h=null==n');

const fadeOriginal = 'adaptiveStreaming:p,readerActivation:n,readerStreamId:null==n?void 0:r,reducedMotionStreamId:d&&t.textStyle?.kind==="assistant-message"?r:void 0,receivedCodeCloser:"`"===t.children[e.length]&&/[ \\t\\r\\n]/.test(t.children.charAt(e.length+1)),animate:!d&&t.animate,fadeSegmentDelayMs';
const fadeMobile = fadeOriginal.replace("!d&&t.animate",
  '!p&&t.isStreaming&&t.textStyle?.kind==="assistant-message"?!1:!d&&t.animate');
const pasteHtmlOriginal = 'transformPastedHTML(e){if(tS.transformPastedHTML(e),e.length>1e5)return" ";';
const pasteHtmlMobile = 'transformPastedHTML(e){if(tS.transformPastedHTML(e),e.length>1e5){try{return new DOMParser().parseFromString(e,"text/html").body?.innerText||" "}catch{return e.replace(/<[^>]*>/g," ")}}';

// Retained helper for settled-text prefix compaction tests.
export const compactTextSource = String.raw`function compactSettledText(entry, timeline) {
  const part = entry?.parts?.[0], keys = entry?.segmentKeys;
  if (!keys || keys.length < 4 || entry.parts?.length !== 1 ||
      part?.kind !== "text" || part.segments?.length !== keys.length || !timeline?.settledKeys) return entry;
  const values = part.segments;
  let end = 0;
  while (end < keys.length && typeof values[end] === "string" && timeline.settledKeys.has(keys[end])) end++;
  if (end < 4) return entry;
  const ranges = timeline.phoneTextRanges ??= new Map();
  const old = ranges.get(keys[0]);
  if (!old || old.size !== end || old.last !== keys[end - 1]) {
    if (globalThis.getSelection?.()?.isCollapsed === false) {
      if (!old || old.size > end || old.last !== keys[old.size - 1]) return entry;
      end = old.size;
    } else {
      ranges.set(keys[0], {size:end, last:keys[end - 1]});
    }
  }
  const segments = [values.slice(0, end).join(""), ...values.slice(end)];
  const segmentKeys = [keys[0], ...keys.slice(end)];
  return {...entry, parts:[{...part, segments}], segmentKeys};
}`;

export function patchReplyAnimation(source) {
  // Applying the patch twice must be safe. A new build or a second match
  // must never be interpreted as the pinned conversation renderer.
  if (source.includes(fadeMobile) && !source.includes(chatMobile))
    throw Error("Unexpected chat renderer " + chatAsset);
  const original = source
    .replace(chatMobile, chatOriginal)
    .replace(fadeMobile, fadeOriginal)
    .replace(pasteHtmlMobile, pasteHtmlOriginal);
  if (original.split(chatOriginal).length !== 2 || original.split(fadeOriginal).length !== 2 ||
      original.split(pasteHtmlOriginal).length !== 2 ||
      createHash("sha256").update(original).digest("hex") !== chatDigest)
    throw Error("Unexpected chat renderer " + chatAsset);
  return original
    .replace(chatOriginal, chatMobile)
    .replace(fadeOriginal, fadeMobile)
    .replace(pasteHtmlOriginal, pasteHtmlMobile);
}

// Skip the one mount-only batch in AppPrefetchImpl. Keep the same hook
// position, staged capability/data checks and each component's own lazy
// import. No idle timer should bring the entire batch back during a turn.
const demandAssets = new Map([
  ["747703.5d437cb70f.js", {
    digest: "a3869a3227a07e70786c46ac22486ea2b1c60f1a233f2abda3b9e7a1ccbf5fbb",
    before: "(0,c.useEffect)(eu,z)",
    after: "(0,c.useEffect)(()=>{},z)",
  }],
]);

export function patchOnDemand(file, source) {
  const rule = demandAssets.get(file);
  if (!rule) throw Error("Unknown on-demand renderer " + file);
  const {digest, before, after} = rule;
  const original = source.replace(after, () => before);
  if (original.split(before).length !== 2 ||
      createHash("sha256").update(original).digest("hex") !== digest)
    throw Error("Unexpected on-demand renderer " + file);
  return original.replace(before, () => after);
}

const patches = new Map([
  ...Array.from(demandAssets.keys(), file => [file, []]),
  [chatAsset, []],
  ["946952.b43b24a148.js", [
    // A plain heading in the original title slot. The existing New Chat action
    // directly below remains the sole entry, without an inert dropdown button.
    ['(0,r.jsx)(lM,{codexAvailable:P,disabled:R,mode:A,showWorkBranding:j,onDismissCoachmark:a,onNewChat:s,onModeSelect:o})',
     '(0,r.jsx)("span",{"data-solnext-title":"",role:"heading","aria-level":1,children:"codex go"})'],
    // Offer both families of destinations. Leave each feature's account,
    // capability, local host, plug-in and availability checks in place.
    ['R="chatgpt"===t,k=ic.Z(!!R&&!!_.isCapable&&ah.N)',
     'R=!0,k=ic.Z(!!R&&!!_.isCapable&&ah.N)'],
    ['L="codex"===t,M=ic.Z(!!_.isCapable&&re.g())',
     'L=!0,M=ic.Z(!!_.isCapable&&re.g())'],
  ]],
  ["451501.83ee92752d.js", [
    [intlYBefore, intlYAfter],
    [intlTBefore, intlTAfter],
  ]],
  ["463526.433b183cf9.js", [homePrompt]],
  ["624235.ccefc0e164.js", [homePrompt]],
  ["628488.d0167acc00.js", [
    homePrompt,
    [desktopHero, phoneHero],
    [desktopChatSpacer, phoneChatSpacer],
    [desktopChatVisible, phoneChatVisible],
    ['id:"home.hero.whatShouldWeBuildInSelectedProject",defaultMessage:"What should we build in <projectSelect>{projectName}?</projectSelect>"',
     'id:/*mobile-project*/"home.hero.whatShouldWeWorkOnInProject",defaultMessage:"What should we work on in <projectSelect>{projectName}?</projectSelect>"'],
  ]],
  // Restore official Dot/Pet notification settings so official AI Companion works end-to-end
  // even when rebuilding from an earlier APK whose web.pack had them stripped.
  ["84995.f01c63576b.js", [
    ['/*mobile-dot-title*/""', "ed.formatMessage(q.c.dot.title)"],
    ["/*mobile-dot-row*/null", "(0,i.jsx)(A.G,{entry:q.c.dot,control:(0,i.jsx)(h.l,{checked:eP,disabled:eh,onChange:en,ariaLabel:ei})})"],
    ["children:[W,$,J,et,ea]", "children:[W,$,J,et,es,ea]"],
    ['/*mobile-notification-dot*/', ',dot:{section:"notifications",id:"notifications-dot-notifications",title:c.dot,description:c.dotDescription}'],
  ]],
  ["210604.3d30f3a878.js", [
    ['/*mobile-notification-index*/', ',dot:{section:"notifications",id:"notifications-dot-notifications",title:l.dot,description:l.dotDescription}'],
  ]],
  ["133961.20573d6ada.js", [
    ['id:"settings-search",className:"min-w-0 flex-1",inputRef:y,autoFocus:b',
      'id:"settings-search",className:"min-w-0 flex-1",inputRef:y,autoFocus:!1'],
  ]],
  // Localize the UI template *before* interpolating names, messages, file paths,
  // MCP data or other user values. Never rewrite IDs or rendered user text.
  ["270627.66703f211d.js", [
    ["let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(typeof g==`string`",
      "let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(globalThis.__mobileLabel){g=globalThis.__mobileLabel(g,h);m=globalThis.__mobileLabel(m,h)}if(typeof g==`string`"],
  ]],
  ["414671.3bd2637419.js", [
    ["let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(typeof g==`string`",
      "let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(globalThis.__mobileLabel){g=globalThis.__mobileLabel(g,h);m=globalThis.__mobileLabel(m,h)}if(typeof g==`string`"],
  ]],
]);

export function patchRenderer(runtime) {
  const pack=path.join(runtime,"web.pack"),index=path.join(runtime,"web.index.json");
  const ix=JSON.parse(fs.readFileSync(index,"utf8"));
  const data=fs.readFileSync(pack);
  const entries=checkWebIndex(ix,data.length);
  const changed=new Map();
  for(const [file,rules] of patches) {
    const [start,length,codec]=ix["/assets/async/"+file]||[];
    if(!Number.isInteger(start))throw Error("Missing phone renderer input "+file);
    const block=data.subarray(start,start+length);
    let source=(codec===2?zlib.brotliDecompressSync(block):codec===1?zlib.gunzipSync(block):block).toString();
    const original = source;
    if (demandAssets.has(file)) source = patchOnDemand(file, source);
    if (file === chatAsset) source = patchReplyAnimation(source);
    if (file === "451501.83ee92752d.js") {
      source = upgradeIntlStore(source);
    }
    if (file === "628488.d0167acc00.js") {
      source = upgradeHomeHero(source);
      source = upgradeChatHomeHeadline(source);
    }
    if (file === "946952.b43b24a148.js") source = source.replace(
      '"data-solnext-title":"",role:"heading","aria-level":1,children:"solnext"',
      '"data-solnext-title":"",role:"heading","aria-level":1,children:"codex go"');
    for(const [from,to] of rules){
      if(source.includes(to))continue;
      if(source.split(from).length!==2)throw Error("Incompatible renderer "+file);
      source=source.replace(from,()=>to);
    }
    if (source !== original) changed.set(start,{
      bytes: zlib.brotliCompressSync(Buffer.from(source),{
        params:{[zlib.constants.BROTLI_PARAM_QUALITY]:6},
      }),
      codec: 2,
    });
  }
  // Patch the standalone simplified Chinese locale catalog (.json.codex-gzip).
  const zhRange = ix[zhLocaleAsset];
  if (!zhRange || !Number.isInteger(zhRange[0])) throw Error("Missing phone locale input " + zhLocaleAsset);
  const [zhStart, zhLen, zhCodec] = zhRange;
  const zhBlock = data.subarray(zhStart, zhStart + zhLen);
  const zhGz = zhCodec === 2 ? zlib.brotliDecompressSync(zhBlock) : zhBlock;
  const zhArr = JSON.parse(zlib.gunzipSync(zhGz).toString("utf8"));
  if (!Array.isArray(zhArr) || (zhArr[zhHomeIndex] !== "我们要做什么？" && zhArr[zhHomeIndex] !== homeCopy)) {
    throw Error("Incompatible simplified Chinese locale catalog");
  }
  if (zhArr[zhHomeIndex] !== homeCopy) {
    zhArr[zhHomeIndex] = homeCopy;
    changed.set(zhStart, {
      bytes: zlib.gzipSync(Buffer.from(JSON.stringify(zhArr)), {level: 9}),
      codec: 0,
    });
  }
  if(!changed.size)return;
  const ranges=new Map(entries.map(([,r])=>[r[0],r]));
  const next=new Map();
  const fd=fs.openSync(pack+".mobile","w");
  let offset=0;
  try{
    for(const [start,size,codec] of [...ranges.values()].sort((a,b)=>a[0]-b[0])){
      const updated=changed.get(start);
      const bytes=updated ? updated.bytes : data.subarray(start,start+size);
      fs.writeFileSync(fd,bytes);
      next.set(start,[offset,bytes.length,updated ? updated.codec : codec]);
      offset+=bytes.length;
    }
    for (const [name,[start]] of entries)ix[name]=next.get(start);
    checkWebIndex(ix,fs.fstatSync(fd).size);
    fs.writeFileSync(index+".mobile",JSON.stringify(ix));
    fs.renameSync(pack+".mobile",pack);
    fs.renameSync(index+".mobile",index);
  }finally{fs.closeSync(fd);fs.rmSync(pack+".mobile",{force:true});fs.rmSync(index+".mobile",{force:true})}
  console.log("Patched",changed.size,"renderer resources with all",entries.length,"paths retained");
}
