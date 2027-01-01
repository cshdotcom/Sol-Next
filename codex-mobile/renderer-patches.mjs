// Apply only to the user's pinned desktop version. The same function handles
// the original archive and rebuilding a previously produced private APK.
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import {createHash} from "node:crypto";
import {currentDesktop, desktopForPackage} from "./desktop-builds.mjs";
import {checkWebIndex} from "./web-pack.mjs";

// Both previous choices use the same local composer. Do not dispatch a mode
// change on upgrade: it navigates, can replace drafts and writes the user's
// conversation detail preference. Keep normal project selection and formatting.
const homePrompt = [
  'id:/*mobile-home*/"home.hero.workModeWhatShouldWeWorkOn",defaultMessage:"What should we work on?"',
  'id:"home.hero.noProjectWhatShouldWeBuild",defaultMessage:"What should we build?"',
];
// The layout can change without a reload. Subscribe only the mounted home
// views, including the invisible title used to reserve vertical space.
export function homeLayoutHook(react) {
  const snapshot = () => globalThis.document?.documentElement?.hasAttribute("data-phone-wide") ?? false;
  const subscribe = notify => {
    const observer = new MutationObserver(notify);
    observer.observe(globalThis.document.documentElement, {attributes: true, attributeFilter: ["data-phone-wide"]});
    return () => observer.disconnect();
  };
  return () => react.useSyncExternalStore(subscribe, snapshot, snapshot);
}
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
      const wide = globalThis.__codexUseHomeWide?.() ?? false;
      if (!wide && isZhCn) {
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
      if (!wide && p.isZhString) {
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
      } else if (!wide && !intl) {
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
const phoneHero = `variants:tY,children:__wide?[d,p]:(${mobileHomeChildren.toString()})(l.jsx,d,p,u,k.locale)},P)`;
const desktopChatSpacer = 'n=(0,o.jsx)("h1",{"aria-hidden":!0,inert:!0,className:"heading-xl invisible font-normal whitespace-pre-wrap browser:min-h-10.5",children:m})';
const phoneChatSpacer = `n=(${mobileChatHomeHeadline.toString()})(o.jsx,m,!0)`;
const desktopChatVisible = 'children:(0,o.jsx)("div",{className:"heading-xl font-normal whitespace-pre-wrap text-default browser:min-h-10.5",children:(0,o.jsxs)("div",{className:a.A("relative inline-block max-w-full",null!=h&&"browser:inline-flex browser:min-h-10.5 browser:items-baseline"),children:[h,(0,o.jsx)("h1",{className:"inline",children:m})]})})';
const phoneChatVisible = `children:(${mobileChatHomeHeadline.toString()})(o.jsx,m,!1,h,a.A,o.jsxs)`;
export function upgradeHomeHero(source) {
  if (source.includes(desktopHero) || source.includes(phoneHero)) return source;
  const start = source.indexOf("variants:tY,children:(function mobileHomeChildren(");
  const tail = source.includes(")(l.jsx,d,p,u,k.locale)},P)") ? ")(l.jsx,d,p,u,k.locale)},P)" : ")(l.jsx,d,p,t,k.locale)},P)";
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

// Chromium on Android can omit keydown, and ProseMirror skips keyCode 13 on
// Android even with a hardware keyboard. Use the editor's own command chain
// once, including suggestions, custom shortcuts and multiline preferences.
// Serialized into the pinned renderer. No synthetic DOM dispatch or button click.
// Keep the serialized bytes stable across Node packaging and Bun self-builds.
export const androidComposerKeys = String.raw`function androidComposerKeys(beforeInput, trackKey) {
  function handle(view, event, key) {
    if (!event.isTrusted || event.defaultPrevented || !event.cancelable || event.isComposing ||
        view.composing || !view.editable || !view.dom.hasAttribute("data-codex-composer") ||
        !view.hasFocus()) return false;
    view.domObserver?.forceFlush();
    if (!view.someProp("handleKeyDown",fn=>fn(view,key))) return false;
    event.preventDefault();
    event.stopPropagation();
    return true;
  }
  return {
    keydown(view,event) {
      if (trackKey(event)) return true;
      return event.key==="Enter" && event.keyCode!==229 && handle(view,event,event);
    },
    beforeinput(view,event) {
      if ((event.inputType==="insertParagraph" || event.inputType==="insertLineBreak" ||
           (event.inputType==="insertText" && event.data==="\n")) &&
          handle(view,event,new KeyboardEvent("keydown",{key:"Enter",code:"Enter",keyCode:13,cancelable:true}))) return true;
      return beforeInput(view,event);
    },
  };
}`;

// Both the live activity row and restored banner use this system-error span.
// Leave the reconnecting stream-error component, links, conversation record,
// recovery actions and original guided-diagnostics message unchanged.
// Keep Chinese literals byte-identical when building with Node and repacking
// with Bun, whose tagged raw template can escape non-ASCII text.
export const mobileSystemError = `function mobileSystemError(jsx, className, parts, content, useState) {
  const i18n = globalThis.__codexMobileI18n;
  const raw = typeof content === "string" ? content.trim() : "";
  const body = raw.replace(/^stream disconnected before completion\\s*:\\s*/i, "")
    .replace(/(?:, (?:cf-ray|request id): [a-z0-9_.-]{1,128}){1,2}$/i, "")
    .replace(/,\\s*url:\\s*https?:\\/\\/\\S+$/i, "");
  const http = /^(?:(?:unexpected status|HTTP(?:\\/[\\d.]+)?(?: status)?|status(?: code)?|error|模型服务返回 HTTP)\\s*[:=]?\\s*)?([45]\\d{2})(?!\\d)(?=[\\s:：,。]|$)/i.exec(body);
  const reason = http ? body.slice(http[0].length).trim()
    .replace(/^(?:[a-z -]{1,56})?[:：]\\s*/i, "") : body;
  // The gateway can carry a more specific failure inside a generic HTTP envelope.
  // Only exact messages can attest to delivery. Never use a provider substring as UI text.
  const embedded = /（(?:上游 )?HTTP ([45]\\d{2})）/.exec(reason)?.[1];
  const fixed = [
    ["当前地区不可用（HTTP #）。请查看模型服务的开放地区或切换模型。", "region"],
    ["模型服务的访问或内容策略拒绝了本次请求（HTTP #）。请检查服务规则。", "policy"],
    ["当前模型暂无可用通道（HTTP #）。请稍后再试或切换模型。", "channel"],
    ["上游拒绝了请求（HTTP 403），未说明具体访问限制。请在模型设置里对当前模型点「测试并同步」。", "unexplained"],
    ["模型服务拒绝了本次请求（HTTP 403）。请检查模型或中转服务的访问限制。", "forbidden"],
    ["模型服务可用额度不足（HTTP #），请检查服务余额或切换模型。", "quota"],
    ["模型服务已限流（HTTP #），请稍后再试。", "limit"],
    ["身份验证失败（HTTP #），请检查模型设置中的账号和密钥。", "auth"],
    // Build 1125 also used this legacy authentication text for every upstream 403.
    ["模型服务拒绝授权（HTTP 403），请检查模型设置中的账号和密钥。", "forbidden"],
    ["模型服务拒绝授权（HTTP #），请检查模型设置中的账号和密钥。", "auth"],
    ["模型服务未开放当前模型（HTTP #），请检查所选模型。", "model", "unavailableModel"],
    ["本次输入过长（HTTP #），请缩小附件或分段发送。", "size"],
    ["当前模型不符合所选服务的要求，请在模型设置中重新选择。", "model", "chooseModel"],
    ["模型服务暂不可用（上游 HTTP #）。请检查服务状态并核对任务回执后再继续，本次请求未自动重发。", "service", "upstream"],
    ["模型服务返回的数据无法解析。请核对接口协议，本次请求未自动重发。", "format"],
    ["未能读取有效的模型回复，请核对任务进度后继续。", "format"],
    ["无法解析模型服务地址，请检查网络或模型设置。", "network", "dns"],
    ["无法与模型服务建立安全连接，请检查网络与证书。", "network", "tls"],
    ["当前模型地址使用了未加密的 http://，请改为 https:// 后重试（本机仅允许 127.0.0.1 / localhost）。", "network", "https"],
    ["模型服务要求跳转，请在模型设置中填写最终接口地址。", "model", "redirect"],
    ["与模型的连接中断。请核对已完成的操作，再从上次进度继续。", "network"],
    ["登录已失效，请重新登录后继续。", "auth", "login"],
    ["模型授权或服务条件已变化，请在模型服务中重新确认。", "access", "consent"],
    ["本次输入仍超过服务端限制，请缩小当前附件。会话记录已保留。", "size", "attachment"],
    ["模型未接受本次输入，请核对当前附件和工具格式。", "request", "payload"],
    ["手机上的模型请求正在排队，本条尚未发出。请等待其他任务结束。", "limit", "queue"],
    ["本机并发请求已满，本次请求尚未发送。", "limit", "queue"],
    ["未能建立模型连接，本条尚未发出。请检查网络后继续。", "service", "unsent"],
    ["模型授权暂时未能完成，本条尚未发送。请检查网络和模型服务状态。", "service", "ticket"],
    ["内置模型服务暂时不可用，无需个人充值。请核对任务进度，稍后继续或切换模型。", "service", "capacity"],
  ].find(([message]) => message.includes("#") ? embedded && message.replace("#",embedded) === reason : message === reason);
  const status = Number(http?.[1] || (fixed && embedded)) || 0;
  // Keep the original message entirely out of the collapsed DOM. Render it
  // on demand as plain text, without following links or sending a report.
  function Original() {
    const [open, setOpen] = useState(false);
    return jsx("span", {className:"codex-phone-original", children:[
      jsx("button", {type:"button", "aria-expanded":open,
        onClick:event=>{event.stopPropagation();setOpen(!open)},
        children:i18n?.errorLabel?.(open?"hide":"show") || (open?"Hide original error":"Show original error")}, "toggle"),
      open ? jsx("span", {dir:"auto", children:content}, "text") : null
    ]});
  }
  function present(kind, resume=false, label=i18n?.errorLabel?.(kind)) {
    if (!label && (status === 403 || status >= 500 || (kind !== "tool" && kind !== "stopped")))
      label = "Check progress and expand the original error for details.";
    if (label && (status === 403 || status >= 500) && !label.includes("HTTP "+status))
      label = "HTTP "+status+" · "+label;
    return jsx("span", {className,
      "data-codex-phone-problem":kind,
      "data-codex-phone-status":status || undefined,
      "data-codex-phone-interrupted":resume && status !== 403 ? "" : undefined,
      children:label ? [label, jsx(Original, {}, "original")] : parts
    });
  }
  const native = () => jsx("span", {className, children:parts});
  // Preserve explicit cancellation, tool receipts and purpose-built actions.
  // An HTTP wrapper must never turn them into a generic retry suggestion.
  if (!raw || /^(?:reconnecting\\b|quoted:)/i.test(raw)) return native();
  const timeout = () => present("timeout", true, i18n?.t?.("等待回复超时。请核对进度，再继续未完成的部分。") || "The reply timed out. Check progress before resuming unfinished work.");
  if (fixed) {
    const [,kind,key=kind] = fixed;
    if (key === "upstream" && (status === 524 || status === 504)) return timeout();
    const resume = (key === "upstream" && [500,502,503].includes(status)) || key === "network";
    return present(kind, resume, i18n?.errorLabel?.(key));
  }
  if (/\\b(?:cancelled|canceled|aborted|turn_ended|stopped by user)\\b|已停止|已取消|用户中止/i.test(reason))
    return present("stopped", false, undefined);
  // Only exact local diagnostics have a known delivery state.
  const detail = [
    [["工具调用在结束标记前中断，本批工具未交给 CLI 执行。请核对之前的任务进度后继续。", "模型返回的工具名称、顺序或参数不完整，本批工具未交给 CLI 执行。请核对之前的进度后继续。"], "本次操作指令没有收全，这批操作未执行。请先核对之前的进度。", "These instructions were incomplete. No actions in this batch ran. Check earlier progress first."],
    [["等待模型超时。请先核对进度，再从上次完成处继续。", "等待模型回复超时。请核对任务进度，未自动重发。", "等待模型继续返回内容超时。已保留收到的文字，请核对任务进度。未自动重发。", "等待模型服务超时。请先核对任务进度，本次请求未自动重发。"], "等待回复超时。请核对进度，再继续未完成的部分。", "The reply timed out. Check progress before resuming unfinished work."],
    [["已达到本次输出上限。请核对已写入的内容，再分段继续。", "模型达到输出上限，回复尚未完成。请核对当前进度后分段继续。"], "本次回复达到长度上限。请核对已完成的部分，再分段继续。", "The reply reached its length limit. Check progress, then continue in shorter parts."],
    [["内置模型未返回完整用量信息，无法确认本轮结束。请核对任务进度，未自动重发。"], "未收到完整用量信息，无法确认回复已结束。请先核对进度。", "Usage details were incomplete. Check progress before continuing."],
  ].find(([reasons]) => reasons.includes(reason));
  if (detail) {
    const label = globalThis.__codexMobileI18n?.t?.(detail[1]) || detail[2];
    return present(detail[1].startsWith("等待回复") ? "timeout" : "interrupted", true, label);
  }
  if (/^stream closed before response\\.completed\\.?$/i.test(reason) || [
    "本次回复已中断，请核对当前进度后继续。",
    "回复传输中断。请核对文件或屏幕进度，再继续任务。",
    "模型未返回有效的结束标记。请核对任务进度，未自动重发。",
    "模型连接在结束标记前中断。请核对任务进度，未自动重发。",
    "模型回复在结束标记前中断。请核对已收到的内容后继续，未自动重发。",
    "模型服务连接中断。请先核对任务进度，本次请求未自动重发。",
    "模型响应未完成，请先核对任务状态。",
    "内置模型服务未能完成本次回复。请核对已完成的操作，稍后从上次进度继续，未自动重发。",
  ].includes(reason)) {
    const interrupted = globalThis.__codexMobileI18n?.t?.("回复中断，部分操作可能已执行。请先核对进度，再决定是否继续。")
      || "The reply was interrupted. Some actions may have run. Check your progress before continuing.";
    return present("interrupted", true, interrupted);
  }
  if (status !== 403 && /\\b(?:tools?|mcp|shell|command|function_call)\\b|工具|命令|未交给 CLI/i.test(reason))
    return present("tool", false, status ? i18n?.errorLabel?.("request") : undefined);
  const text = reason.slice(0,2048);
  if (status === 401 || /\\b(?:unauthorized|unauthenticated|authentication[_ ](?:failed|error)|login_required|invalid[_ ]api[_ ]key|incorrect api key|token expired)\\b|登录已失效|身份验证失败|密钥无效/i.test(text)) return present("auth");
  if (status === 402 || /\\b(?:insufficient[_ ](?:balance|credits?|quota|funds)|payment required|quota[_ ]exceeded|billing_hard_limit_reached)\\b|(?:余额|额度|配额)(?:不足|已用尽|耗尽)/i.test(text)) return present("quota");
  if (status === 429 || /\\b(?:too many requests|rate[_ -]?limit(?:ed| exceeded|_exceeded|_error)?)\\b|请求频率或并发限制|触发限流/i.test(text)) return present("limit");
  if (status === 413 || /\\b(?:context_length_exceeded|maximum context length|payload too large)\\b/i.test(text)) return present("size");
  if (status === 404 || /\\bmodel[_ ]not[_ ]found\\b/i.test(text)) return present("model");
  if (/\\b(?:access denied|model_authorization|permission_denied_error)\\b|无权使用/i.test(text)) return present("access");
  if (status === 403) return present("forbidden");
  if (status === 408 || status === 504 || status === 524 || /\\b(?:timeout|timed out|etimedout|deadline exceeded|sockettimeoutexception)\\b|请求超时|响应超时/i.test(text))
    return timeout();
  if (status >= 500) return present("service", [500,502,503].includes(status));
  if (status) return present("request");
  if (/\\b(?:ENOSPC|no space left on device|disk full)\\b|存储空间不足/i.test(text)) return present("storage");
  if (/\\b(?:EACCES|EPERM|permission denied|operation not permitted)\\b|本地权限不足/i.test(text)) return present("permission");
  if (/\\b(?:ENOENT|ENOMEM|EPIPE|out of memory|app[- ]server|local runtime|failed to spawn)\\b|本地服务|本机服务|运行时启动失败/i.test(text)) return present("local");
  if (/\\b(?:ECONNRESET|ECONNREFUSED|ENOTFOUND|EAI_AGAIN|unknownhostexception|network(?:error| is unreachable| error| request failed)|failed to fetch|failed to connect|connection (?:closed|reset|refused)|dns error|error sending request)\\b|网络异常|连接失败/i.test(text)) return present("network", true);
  if (/^stream disconnected before completion\\s*:/i.test(raw) || /^(?:error\\b|failed\\b|unexpected\\b|unknown\\b|internal\\b|invalid\\b|[a-z0-9_.]+(?:error|exception)\\b|[a-z]+_\\w+|[{\\[]|错误[:：]|请求失败[:：])/i.test(raw)
      || /https?:\\/\\/(?:localhost|127\\.0\\.0\\.1)|\\n\\s+at \\w+/i.test(raw)) return present("unknown");
  return native();
}`;

// Patch only the danger alert for one verified, unsent virtual-screen
// operation. The renderer still owns its raw-output action and error state.
export const mobileStaleTool = `function mobileStaleTool(jsx, item) {
  const result = item.result, text = result?.error;
  if (item.type !== "mcp-tool-call" || item.invocation?.server !== "sol_bridge" ||
      item.invocation.tool !== "sol_vscreen_skydive" || result?.type !== "error" ||
      result.kind !== "tool" || typeof text !== "string") return text;
  // A later step might already have had side effects. Do not infer delivery
  // state from a tree node, a substring, a protocol error or a longer batch.
  const matches = /^(?:do_steps stopped at step 1\\/1:\\r?\\n1\\. \\[(?:tap|double_tap|long_press)\\] FAIL: )?STALE_SCREEN: no input sent\\. Recheck the current send control and draft\\.(?:\\s*$|\\r?\\n\\s*(?:VIRTUAL_SCREEN frame=\\d+|--- UI Tree(?: \\+ OCR Fusion)? \\())/.test(text);
  if (!matches) return text;
  const label = globalThis.__codexMobileI18n?.errorLabel?.("staleSend")
    || "This step was blocked. No input was sent. Check the send button and draft.";
  return jsx("details", {className:"codex-phone-tool-details", children:[
    jsx("summary", {children:label}, "summary"),
    jsx("div", {dir:"auto", children:text}, "original")
  ]});
}`;

// Use the desktop's Codex-only presentation on Android. Never dispatch a
// navigation command, change the user's global detail setting, or rewrite
// conversation records. Keep the native unsupported-account fallback and
// capability checks on every tool. A saved sidebar hint from an old /c/ page
// must not override the current presentation or change the thread's route.
const codexPresentation = [
  // With animation off the native reader returns the incoming text directly.
  // Listening to its own buffer would schedule a second synchronous render for
  // each chunk. Keep both hooks, layout updates and cleanup for live toggles.
  // External buffers and active readers keep their original subscriptions.
  ['s=n("DYLt");function u(){return!0}n.d(t,{},{r:function(e)',
   's=n("DYLt");const idleSubscribe=()=>()=>{};function u(){return!0}n.d(t,{},{r:function(e)'],
  ['I=(0,i.useSyncExternalStore)(l.$,l.Z,u),E=g&&!b&&I',
   'idle=null==f&&(!g||b),I=(0,i.useSyncExternalStore)(idle?idleSubscribe:l.$,idle?u:l.Z,u),E=g&&!b&&I'],
  ['T=f??C,w=(0,i.useSyncExternalStore)(T.subscribe,T.getSnapshot,T.getSnapshot)',
   'T=f??C,w=(0,i.useSyncExternalStore)(idle?idleSubscribe:T.subscribe,idle?u:T.getSnapshot,T.getSnapshot)'],
  ['l[24]!==f.result.error?(t=(0,r.jsx)("div",{className:"max-h-48 overflow-auto text-size-chat whitespace-pre-wrap",children:f.result.error}),l[24]=f.result.error,l[25]=t',
   'l[24]!==f?(t=(0,r.jsx)("div",{className:"max-h-48 overflow-auto text-size-chat whitespace-pre-wrap",children:('+mobileStaleTool+')(r.jsx,f)}),l[24]=f,l[25]=t'],
  ['t=(0,r.jsx)("span",{className:n,children:e}),M[80]=n,M[81]=e,M[82]=t',
   't=('+mobileSystemError+')(r.jsx,n,e,H.content,h.useState),M[80]=n,M[81]=e,M[82]=t'],
  // Coarse pointers normally force a newline even when the setting says Enter
  // sends. Only lift that override in the chat composer and its startup input.
  ['r=!1===tn||eQ();return r||"enter"!==tk',
   'r=!1===tn||eQ()&&!tj.dom.hasAttribute("data-codex-composer");return r||"enter"!==tk'],
  ['return(navigator.platform.startsWith("Win")||!window.matchMedia("(pointer: coarse)").matches)&&("enter"===r||',
   'return/*mobile-pending-enter*/("enter"===r||'],
  ['beforeinput:eL.f,keydown:(e,t)=>tS.handleKeyEvent(t),mousedown:',
   '...('+androidComposerKeys+')(eL.f,t=>tS.handleKeyEvent(t)),mousedown:'],
  ['return f.E(i.status,"allowed","loading","error")?"preference":"everyday"',
   'return f.E(i.status,"allowed","loading","error")?/*mobile-codex-only*/"coding":"everyday"'],
  ['return null==e?null:t(a.F(e.conversationId)?d:p,e.key)?"work":null',
   'return /*mobile-no-sidebar-mode*/null'],
  ['return{switchToMode1:!t&&n,switchToMode2:!t&&"coding"!==e(s.P)&&"allowed"===e(a.l).status,switchToChatGpt:t&&n,switchToMode3:"error"!==e(a.V).status}',
   'return{switchToMode1:!1,switchToMode2:!1,switchToChatGpt:!1,switchToMode3:!1}'],
];

// Preserve the registry IDs for old keymaps. Disable just the four mode
// commands in both registry copies (search, key editor and accelerators).
function modeShortcuts(quote) {
  const names = ["Chat", "Work", "Codex"].map(name =>
    "descriptionIntlId:" + quote + "codex.commandDescription.switchTo" + name + quote);
  names.push(quote + "switchToChatGpt" + quote + ")");
  return names.map(name => [
    name + ",availableIn:[" + quote + "electron" + quote + "]",
    name + ",availableIn:[],shortcutConfigurable:!1",
  ]);
}

export function patchReplyAnimation(source, desktop = currentDesktop) {
  const {chat: chatAsset, chatDigest} = desktop;
  // Applying the patch twice must be safe. A new build or a second match
  // must never be interpreted as the pinned conversation renderer.
  if (source.includes(fadeMobile) && !source.includes(chatMobile))
    throw Error("Unexpected chat renderer " + chatAsset);
  // A trusted 1125 package already contains the previous error component.
  // Migrate only that exact function. The complete unpatched renderer must
  // still match the pinned desktop digest below.
  if (desktop === currentDesktop && !source.includes(mobileSystemError)) {
    const begin = source.indexOf("function mobileSystemError(");
    const end = source.indexOf(")(r.jsx,n,e,H.content,h.useState),M[80]", begin);
    if (begin >= 0 && end > begin && createHash("sha256").update(source.slice(begin,end)).digest("hex") ===
        "2373bbc444e29102a44081ee45173f61daccf34020b28522874ecd98e5f67661") {
      source = source.slice(0,begin) + mobileSystemError + source.slice(end);
    }
  }
  const presentation = desktop === currentDesktop ? codexPresentation : [];
  const original = presentation.reduce((s, [before, after]) => s.replace(after, () => before), source)
    .replace(chatMobile, chatOriginal)
    .replace(fadeMobile, fadeOriginal)
    .replace(pasteHtmlMobile, pasteHtmlOriginal);
  if (original.split(chatOriginal).length !== 2 || original.split(fadeOriginal).length !== 2 ||
      original.split(pasteHtmlOriginal).length !== 2 ||
      createHash("sha256").update(original).digest("hex") !== chatDigest)
    throw Error("Unexpected chat renderer " + chatAsset);
  return presentation.reduce((s, [before, after]) => {
    if (s.split(before).length !== 2) throw Error("Incompatible Codex presentation " + chatAsset);
    return s.replace(before, () => after);
  }, original)
    .replace(chatOriginal, chatMobile)
    .replace(fadeOriginal, fadeMobile)
    .replace(pasteHtmlOriginal, pasteHtmlMobile);
}

// Skip the one mount-only batch in AppPrefetchImpl. Keep the same hook
// position, staged capability/data checks and each component's own lazy
// import. No idle timer should bring the entire batch back during a turn.
export function patchOnDemand(file, source, desktop = currentDesktop) {
  if (file !== desktop.prefetch) throw Error("Unknown on-demand renderer " + file);
  const before = "(0,c.useEffect)(eu,z)";
  const after = "(0,c.useEffect)(()=>{},z)";
  const digest = desktop.prefetchDigest;
  const original = source.replace(after, () => before);
  if (original.split(before).length !== 2 ||
      createHash("sha256").update(original).digest("hex") !== digest)
    throw Error("Unexpected on-demand renderer " + file);
  return original.replace(before, () => after);
}

// Keep the native wordmark and the adjacent search action. On restricted
// accounts the disabled wordmark must not offer a mode that cannot be used.
// Rebuilding the original 1114 still uses its unified rail.
const legacySidebar = [
    ['(0,r.jsx)(lM,{codexAvailable:P,disabled:R,mode:A,showWorkBranding:j,onDismissCoachmark:a,onNewChat:s,onModeSelect:o})',
     '(0,r.jsx)("span",{"data-solnext-title":"",role:"heading","aria-level":1,children:"codex go"})'],
    ['R="chatgpt"===t,k=ic.Z(!!R&&!!_.isCapable&&ah.N)',
     'R=!0,k=ic.Z(!!R&&!!_.isCapable&&ah.N)'],
    ['L="codex"===t,M=ic.Z(!!_.isCapable&&re.g())',
     'L=!0,M=ic.Z(!!_.isCapable&&re.g())'],
];
// WebView 124 accepts the desktop's @supports test, then crashes when a
// second relative color resolves the first on a skill / file mention.
// Remove ONLY the optional luminance enhancement, before CSS reaches the
// renderer. Keep desktop's preceding theme-aware text and icon styles.
const mentionStyles = "900f986371e1.css";
const mentionOriginal = "b13e4ea82f384d55f74f5b58853d0467c4ab543df156cb27eb14baed99ce46d9";
const mentionMobile = "7c9fa380105beaac7491c909ec44bb811a1694afd605146f33c0f10ea960b00a";

export function patchMentionStyles(css) {
  const digest = value => createHash("sha256").update(value).digest("hex");
  const hash = digest(css);
  if (hash === mentionMobile) return css;
  if (hash !== mentionOriginal) throw Error("Unexpected mention stylesheet");
  const start = css.indexOf("@supports (color:color(from red srgb-linear calc(r * 0.5) g b)){[data-user-message-bubble]");
  const end = css.indexOf("@container style(--user-message-background-luminance:0)", start);
  const result = css.slice(0, start) + css.slice(end);
  if (start < 0 || end <= start || digest(result) !== mentionMobile)
    throw Error("Invalid mobile mention stylesheet");
  return result;
}

// Use the mounted local composer's own picker. No DOM clicks, model aliases,
// transport credentials or synthetic submissions are involved.
export function useMobileModelPicker(React, scope, host, thread, queued, settings, selection, picker) {
  const ref = React.useRef(null);
  const seen = React.useRef(null);
  const session = () => globalThis.__solredTransport?.socket ?? globalThis.document;
  const home = scope?.kind === "new" && thread == null &&
    (scope.entrypoint == null || scope.entrypoint === "home") && !scope.remoteExecutionHostId;
  const path = thread == null ? "/" : "/thread/" + thread;
  const draft = scope?.homeDraftKey ?? scope?.draftThreadLocationId;
  React.useLayoutEffect(() => {
    if (!home) seen.current = null;
    if (host !== "local" || scope?.placement === "side" ||
        (!home && (scope?.kind !== "local" || thread == null))) return;
    const registry = globalThis.__codexMobilePickers ??= new Set();
    const owner = session();
    ref.current = {path, draft, owner, seen, queued, settings, selection, picker};
    registry.add(ref);
    // The desktop can restore its old draft default on every new chat. Keep
    // the confirmed choice in this renderer only, never in account storage.
    const choice = registry.home;
    if (home && choice && choice.owner === owner && choice.profile === settings.profile &&
        (seen.current?.choice !== choice || seen.current.draft !== draft)) {
      const current = () => registry.home === choice && session() === owner &&
        globalThis.location?.pathname === "/" && registry.has(ref) &&
        ref.current?.path === "/" && ref.current.draft === draft && !ref.current.queued &&
        ref.current.settings.profile === choice.profile && !ref.current.settings.isLoading &&
        !ref.current.picker.isLoading && !ref.current.picker.isModelLocked && !ref.current.picker.isAeon &&
        [...registry].filter(r => r.current?.path === "/").length === 1;
      if (current()) {
        // Mark before invoking the picker, which can render again synchronously.
        seen.current = {choice, draft};
        if (settings.model !== choice.slug || settings.reasoningEffort !== choice.effort) {
          const declined = () => { if (current()) console.warn("Mobile home model selection was declined"); };
          void selection.selectComposerModelAndReasoningEffort(
            choice.slug, choice.effort, () => {}, {current, persistAsDefault:false}
          ).then(ok => { if (!ok) declined(); }, declined);
        }
      }
    }
    globalThis.__codexApplyMobileModel ??= async (slug, effort, path, isCurrent) => {
      const matching = () => [...registry].filter(r => r.current?.path === path);
      const entries = matching();
      if (entries.length !== 1 || typeof slug !== "string" || !slug.trim() ||
          !["none","minimal","low","medium","high","xhigh","max"].includes(effort)) return false;
      const item = entries[0];
      const {owner, draft, settings: {profile}} = item.current;
      const request = {slug, effort, owner, profile};
      const valid = () => registry.request === request && isCurrent() && session() === owner &&
        globalThis.location?.pathname === path && item.current?.path === path && item.current.owner === owner &&
        item.current.draft === draft && item.current.settings.profile === profile &&
        !item.current.queued && !item.current.picker.isModelLocked &&
        !item.current.picker.isAeon && registry.has(item) && matching().length === 1;
      const applied = () => valid() && !item.current.settings.isLoading &&
        item.current.settings.model === slug && item.current.picker.selectedModelId === slug &&
        item.current.settings.reasoningEffort === effort;
      try {
        registry.request = request;
        if (!valid() || item.current.settings.isLoading || item.current.picker.isLoading) return false;
        registry.home = null;
        // Thread settings and new-chat defaults are separate desktop writes.
        // The normal picker can opt out of persisting the default for an
        // existing thread. Apply the explicit settings choice to both.
        if (!applied()) {
          const result = await item.current.selection.selectComposerModelAndReasoningEffort(
            slug, effort, () => {}, {current:valid, persistAsDefault:false});
          if (!result || !valid()) return false;
        }
        if (!await item.current.selection.setDefaultModelAndReasoningEffort(slug, effort, {current:valid}))
          return false;
        // A write acknowledgement may precede the render of the selected model.
        for (let frame=0; frame<32 && valid(); frame++) {
          if (applied()) {
            registry.home = request;
            if (path === "/") item.current.seen.current = {choice:request, draft};
            return true;
          }
          await new Promise(resolve => requestAnimationFrame(resolve));
        }
        return false;
      } catch { return false; }
    };
    return () => { registry.delete(ref); ref.current = null; };
  });
  // Invoked only by the desktop's own manual picker, before its async write.
  return () => {
    const registry = globalThis.__codexMobilePickers;
    if (registry?.has(ref) && ref.current?.owner === session() &&
        ref.current.path === path && ref.current.draft === draft && globalThis.location?.pathname === path)
      registry.home = registry.request = null;
  };
}
const pickerCall = 'nd=(0,e$.O)({conversationId:t,executionHostId:tV,modelSelection:ni}),';

const pickerFile = "122011.3c9ec7e5cd.js";
export function patchMobileModelPicker(source) {
  const start = pickerCall + "__mobilePicker=(function useMobileModelPicker(";
  const end = ")(y,tL,tV,t,no,nr,ni,nd),";
  const manual = ":na(os(e),n,i,o)";
  const guarded = ":(__mobilePicker(),na(os(e),n,i,o))";
  // APK inputs may already contain the previous, single-use picker hook.
  if (source.includes(start)) {
    const pos = source.indexOf(start), finish = source.indexOf(end, pos);
    if (finish < 0 || source.lastIndexOf(start) !== pos) throw Error("Incompatible mobile picker");
    source = source.slice(0, pos) + pickerCall + source.slice(finish + end.length);
  }
  if (source.split(pickerCall).length !== 2 || source.includes("__mobilePicker=") ||
      !(source.includes(guarded) || source.split(manual).length === 2))
    throw Error("Incompatible desktop picker");
  return source.replace(pickerCall, () => pickerCall + `__mobilePicker=(${useMobileModelPicker.toString()}${end}`)
    .replace(manual, guarded);
}

// Keep the native risk copy, link and both dismissal actions together. Only
// short phone viewports start collapsed. An explicit expansion survives further
// IME frames. Never write a permission, suppression or acknowledgement state.
export function mobileAccessNotice(jsx, icon, title, notice, locale) {
  const risk = /^zh(?:-|$)/i.test(locale) ? "可直接改文件、联网执行命令，有数据丢失风险"
    : /^en(?:-|$)/i.test(locale) ? "Files and commands need no approval. Data may be lost." : null;
  let observer;
  function mount(node) {
    observer?.disconnect();
    if (!node) return;
    const root = node.ownerDocument.documentElement;
    let compact;
    const sync = () => {
      const next = root.hasAttribute("data-codex-short-screen") && !root.hasAttribute("data-phone-wide");
      if (compact === next) return;
      compact = next;
      node.toggleAttribute("data-compact", compact);
      node.open = !compact || node.contains(node.ownerDocument.activeElement);
    };
    observer = new MutationObserver(sync);
    observer.observe(root, {attributes:true, attributeFilter:["data-codex-short-screen","data-phone-wide"]});
    sync();
  }
  return jsx("details", {
    "data-codex-access-notice":"", open:true, ref:mount,
    children:[
      jsx("summary", {key:"summary",children:[
        icon, jsx("span", {key:"text", children:[title.props.children,
          risk && jsx("span", {key:"risk", "data-codex-risk":"", children:risk})]}),
      ]}),
      notice,
    ],
  });
}

const noticeFile = "647747.79f6dafb28.js";
const nativeNotice = '(0,o.jsx)(d.w,{variant:"beacon",ariaLive:"polite",role:"status",leadingVisual:t,title:n,description:h,primaryAction:v,dismissAction:b})';
export function patchMobileAccessNotice(source) {
  const start = "/*phone-access*/(";
  const end = "/*end-phone-access*/";
  const wrapped = start + mobileAccessNotice.toString() + ")(o.jsx,t,n," + nativeNotice + ",S.locale)" + end;
  if (!source.includes('id:"composer.fullAccessWarning.title"') || source.split(nativeNotice).length !== 2)
    throw Error("Unexpected full access notice");
  if (source.includes(start)) {
    const i = source.indexOf(start), j = source.indexOf(end, i);
    if (j < 0 || source.lastIndexOf(start) !== i || !source.slice(i,j).includes(nativeNotice))
      throw Error("Incompatible phone access notice");
    return source.slice(0,i) + wrapped + source.slice(j+end.length);
  }
  return source.replace(nativeNotice, () => wrapped);
}

// Build 49173 distinguishes startup from later refreshes via the first
// diagnostic marker. Keep the initial POST and delta repair, but skip the
// 500/2000 ms retry waits while the renderer is waiting for Statsig.
// This path covers both desktop archives and previously built APKs.
export function patchStatsigStartup(source) {
  const request = 'this._post({sdkKey:e,urlConfig:this._initializeUrlConfig,data:n,retries:2,isStatsigEncodable:!0,priority:r,_diagnosticsMarkers:s},a)';
  const startup = request.replace('retries:2', 'retries:"initialize"===s?.[0]?.syncType?0:2');
  // The desktop storage adapter subclasses StatsigEvaluationsDataAdapter.
  // Unlike the default adapter it normally gets no markers. Propagate the
  // existing startup markers only, without modifying the wire payload.
  const options = '_getDataOptions(e,t){return this._usesDefaultDataAdapter?Object.assign(Object.assign({},e),{_diagnosticsMarkers:t}):e}';
  const marked = options.replace('this._usesDefaultDataAdapter?', 'this._usesDefaultDataAdapter||"initialize"===t?.[0]?.syncType?');
  if (!source.includes('this._updateUserAsyncImpl(this._user,e,"initialize")') ||
      !source.includes('_markInitOverallStart:(e,t)=>{e.push(o({syncType:t},r,"overall"))}'))
    throw Error("Unexpected Statsig initialization");
  for (const [before, after] of [[options, marked], [request, startup]]) {
    const count = source.split(before).length - 1 + (source.split(after).length - 1);
    if (count !== 1) throw Error("Unexpected Statsig initialization");
    source = source.replace(before, after);
  }
  return source;
}

// Radix opens on pointerdown, before the drawer can distinguish a tap from
// a swipe. Use the dropdown's own deferred click path for touch in the phone
// drawer. A scroll produces no click, and mobile.js consumes swipe clicks.
export function patchDrawerTouchMenus(source) {
  const touch = '(("touch"===e.pointerType||"touch"===e.nativeEvent?.pointerType||e.nativeEvent?.sourceCapabilities?.firesTouchEvents)&&e.currentTarget?.closest?.("[data-codex-mobile-drawer]"))';
  const down = 'B=e=>{!eW||e.defaultPrevented||0!==e.button||e.ctrlKey||(tr(),e.preventDefault())}';
  const click = 'V=e=>{if(eW&&!J&&!e.defaultPrevented&&0===e.button&&!e.ctrlKey&&0!==e.detail){let e=!tn||e5.current;ta(e),e&&e1.current?.focus({preventScroll:!0})}}';
  for (const [before, after] of [
    [down, down.replace('!eW||', '!(eW||' + touch + ')||')],
    [click, click.replace('if(eW&&', 'if((eW||' + touch + ')&&')],
  ]) {
    const count = source.split(before).length - 1 + (source.split(after).length - 1);
    if (count !== 1) throw Error("Unexpected drawer menu trigger");
    source = source.replace(before, after);
  }
  return source;
}

// Sidebar menus with a custom renderDropdown (project/chat options) mount
// Radix directly. They bypass the hover dropdown above and only provide
// onPointerDownCapture. Delay just the unhandled touch trigger until click.
export function patchDirectDrawerMenus(source) {
  const before = 'onPointerDown:r.m(e.onPointerDown,e=>{!i&&0===e.button&&!1===e.ctrlKey&&(s.onOpenToggle(),s.open||e.preventDefault())}),onKeyDown:r.m(e.onKeyDown,';
  const touch = 'e=>("touch"===e.pointerType||"touch"===e.nativeEvent?.pointerType||e.nativeEvent?.sourceCapabilities?.firesTouchEvents)&&e.currentTarget?.closest?.("[data-codex-mobile-drawer]")';
  const after = 'onPointerDown:r.m(e.onPointerDown,t=>{!i&&0===t.button&&!t.ctrlKey&&(e.onPointerDown||!(' + touch + ')(t))&&(s.onOpenToggle(),s.open||t.preventDefault())}),' +
    'onClick:e.onPointerDown?e.onClick:r.m(e.onClick,t=>{!i&&0===t.button&&!t.ctrlKey&&t.detail>0&&(' + touch + ')(t)&&s.onOpenToggle()}),onKeyDown:r.m(e.onKeyDown,';
  if (source.split(before).length + source.split(after).length !== 3)
    throw Error("Unexpected direct drawer menu trigger");
  return source.replace(before, after);
}

const rendererPatches = desktop => new Map([
  ...(desktop === currentDesktop ? [[pickerFile, []], [noticeFile, []]] : []),
  [mentionStyles, []],
  [desktop.prefetch, []],
  [desktop.chat, []],
  [desktop.sidebar, desktop === currentDesktop ? [
    [legacySidebar[0][0], legacySidebar[0][0].replace('disabled:R,mode:A', 'disabled:!0,mode:"codex"')],
    ...legacySidebar.slice(1).map(([native, legacy]) => [legacy, native]),
  ] : legacySidebar],
  [desktop.events, desktop === currentDesktop ? modeShortcuts('"') : []],
  // A restored shared composer can carry its own Work hint and shortcuts.
  // Retain the pending input, handoff ID, model picker and conversation.
  ...(desktop === currentDesktop ? [["277344.a671c31f00.js", [
    ['ts=!0===e$.preferWorkMode&&!ti&&tr,td=eZ.r()===eZ.O||e2?.mode==="work"||ts',
     'ts=/*mobile-no-work-hint*/!1,td=eZ.r()===eZ.O'],
    ["(tt,{composerController:t,canSwitchMode:e2?.showSwitcher!==!1&&tN,showPendingModeToggle:e2?.showSwitcher!==!1&&tG",
     "(tt,{composerController:t,canSwitchMode:!1,showPendingModeToggle:!1"],
  ]]] : []),
  ["451501.83ee92752d.js", [
    [intlYBefore, intlYAfter],
    [intlYAfter, intlYAfter + `globalThis.__codexUseHomeWide=(${homeLayoutHook.toString()})(o);`],
    [intlTBefore, intlTAfter],
  ]],
  ["463526.433b183cf9.js", [homePrompt]],
  ["624235.ccefc0e164.js", [homePrompt]],
  [desktop.home, [
    homePrompt,
    // S is a boolean on desktop and a distinct null sentinel on phones.
    // Include layout in the compiler's two memo keys without changing the
    // React key P, so toggling layout preserves the live project selector.
    ["let S=n,C=i.L(r.L(t_.R));", "let __wide=globalThis.__codexUseHomeWide(),S=__wide?!!n:null,C=i.L(r.L(t_.R));"],
    ["c=null==t?k.formatMessage(tG.g.codex):S?", "c=null==t?k.formatMessage(__wide?tG.g.codex:tG.g.work):S?"],
    ["f[24]!==P||f[25]!==d||f[26]!==p", "f[24]!==P+__wide||f[25]!==d||f[26]!==p"],
    ["f[24]=P,f[25]=d,f[26]=p,f[27]=h", "f[24]=P+__wide,f[25]=d,f[26]=p,f[27]=h"],
    [desktopHero, phoneHero],
    [desktopChatSpacer, phoneChatSpacer],
    [desktopChatVisible, phoneChatVisible],
    ['id:/*mobile-project*/"home.hero.whatShouldWeWorkOnInProject",defaultMessage:"What should we work on in <projectSelect>{projectName}?</projectSelect>"',
     'id:"home.hero.whatShouldWeBuildInSelectedProject",defaultMessage:"What should we build in <projectSelect>{projectName}?</projectSelect>"'],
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
    ...(desktop === currentDesktop ? modeShortcuts("`") : []),
    ["let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(typeof g==`string`",
      "let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(globalThis.__mobileLabel){g=globalThis.__mobileLabel(g,h);m=globalThis.__mobileLabel(m,h)}if(typeof g==`string`"],
  ]],
  ["414671.3bd2637419.js", [
    ["let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(typeof g==`string`",
      "let h=String(p),g=n&&Object.prototype.hasOwnProperty.call(n,h)&&n[h];if(globalThis.__mobileLabel){g=globalThis.__mobileLabel(g,h);m=globalThis.__mobileLabel(m,h)}if(typeof g==`string`"],
  ]],
]);

export function patchRenderer(runtime) {
  const desktop = desktopForPackage(JSON.parse(fs.readFileSync(path.join(runtime, "scratch/asar/package.json"), "utf8")));
  const patches = rendererPatches(desktop);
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
    if (file === pickerFile) source = patchMobileModelPicker(source);
    if (file === noticeFile) source = patchMobileAccessNotice(source);
    if (file === mentionStyles) source = patchMentionStyles(source);
    if (file === desktop.prefetch) source = patchOnDemand(file, source, desktop);
    if (desktop === currentDesktop && file === desktop.events)
      source = patchDirectDrawerMenus(patchDrawerTouchMenus(patchStatsigStartup(source)));
    if (file === desktop.chat) source = patchReplyAnimation(source, desktop);
    if (file === "451501.83ee92752d.js") {
      source = upgradeIntlStore(source);
    }
    if (file === desktop.home) {
      source = upgradeHomeHero(source);
      source = upgradeChatHomeHeadline(source);
    }
    if (file === desktop.sidebar) source = source.replace(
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
  // Undo the old global replacement. Only the narrow hero supplies the guide.
  const zhRange = ix[zhLocaleAsset];
  if (!zhRange || !Number.isInteger(zhRange[0])) throw Error("Missing phone locale input " + zhLocaleAsset);
  const [zhStart, zhLen, zhCodec] = zhRange;
  const zhBlock = data.subarray(zhStart, zhStart + zhLen);
  const zhGz = zhCodec === 2 ? zlib.brotliDecompressSync(zhBlock) : zhBlock;
  const zhArr = JSON.parse(zlib.gunzipSync(zhGz).toString("utf8"));
  if (!Array.isArray(zhArr) || (zhArr[zhHomeIndex] !== "我们要做什么？" && zhArr[zhHomeIndex] !== homeCopy)) {
    throw Error("Incompatible simplified Chinese locale catalog");
  }
  // The 49173 settings bundle also reads the indexed locale directly, without
  // calling the normal FormatJS hook. Pin this single shared status message.
  const browserIndex = 36863;
  const unavailable = "已被你的组织停用，或在你所在地区不可用";
  const localBrowser = "桌面浏览器自动化未启用。可使用上方的内置浏览器。";
  const updateBrowser = desktop === currentDesktop && zhArr[browserIndex] === unavailable;
  if (desktop === currentDesktop && !updateBrowser && zhArr[browserIndex] !== localBrowser) {
    throw Error("Incompatible browser automation locale entry");
  }
  if (zhArr[zhHomeIndex] === homeCopy || updateBrowser) {
    if (updateBrowser) zhArr[browserIndex] = localBrowser;
    zhArr[zhHomeIndex] = "我们要做什么？";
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
