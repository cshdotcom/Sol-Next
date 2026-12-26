// Keep the 26.1103 tab strip, omnibox, blank tab and menus. The separate
// Android WebView supplies just the page surface. No page receives this port.
(() => {
  "use strict";
  if (window.solnextBrowser) return;
  const tr = (zh, en) => {
    const fn = window.__codexMobileI18n?.t;
    if (typeof fn === "function") return fn(zh, document.documentElement?.lang);
    return /^zh(?:[-_]|$)/i.test(document.documentElement?.lang || "zh") ? zh : (en || zh);
  };
  const tabs = new Map();
  // All entry points create real renderer tabs. Only Android's page surface
  // replaces Electron webContents. Never use the legacy browser controller.
  const openings = new Map();
  function finish(key, result) {
    const state = openings.get(key);
    if (!state) return;
    openings.delete(key);
    clearTimeout(state.timeout);
    post?.({ type: "codex-tab-result", requestId: state.requestId, ...result });
  }
  function open(value, requestId) {
    const url = value ? safeURL(value) : "";
    if (!post || (value && (!url || url.length > 8192)) ||
        (requestId && (!url || !url.startsWith("https:")))) {
      if (requestId) post?.({type:"codex-tab-result",requestId,ok:false,error:tr("需要有效的 HTTPS 网址","A valid HTTPS URL is required.")});
      return false;
    }
    if (requestId && (document.hidden || document.querySelector("#settings-search,dialog[open],#codex-phone-sheet"))) {
      post({type:"codex-tab-result",requestId,ok:false,error:tr("请先返回对话，再打开浏览器","Return to chat before opening the browser.")});
      return false;
    }
    const key = "manual:" + crypto.randomUUID();
    if (requestId) {
      const state = { requestId, key };
      state.timeout = setTimeout(() => finish(state.key, {ok:false,error:tr("未能确认页面加载，请查看标签页","Could not confirm page load. Check the tab.")}), 24000);
      openings.set(key, state);
    }
    // Codex Desktop 26.1218's windowMessageListener requires source === window
    // and matching origin. Without URL, mirror Codex's native side-panel button
    // (`toggle-browser-panel`) so the genuine built-in browser panel opens cleanly.
    const data = url
      ? { type:"open-browser-tab", browserTabId:key, initialUrl:url, initiator:"side_panel_menu", source:"manual" }
      : { type:"toggle-browser-panel", open:true, initiator:"side_panel_menu", source:"manual" };
    const origin = typeof location === "object" && location && typeof location.origin === "string"
      ? location.origin
      : "";
    window.dispatchEvent(new MessageEvent("message", { data, origin, source: window }));
    return true;
  }
  const commands = new Map([
    ["navigate", "navigate"],
    ["go-back", "back"],
    ["go-forward", "forward"],
    ["reload", "reload"],
    ["stop", "stop"],
  ]);
  const panelSelector = "[data-app-shell-tab-panel-controller][data-tab-id]";
  const surfaceSelector =
    "[data-browser-sidebar-primary-focus-target] [data-app-shell-pane-content-viewport]";
  const overlaySelector =
    'dialog[open],[role="alertdialog"],[role="menu"],[role="listbox"],[role="dialog"],[data-radix-popper-content-wrapper],#codex-phone-sheet';
  let post,
    scheduled = false,
    surface;
  function safeURL(value) {
    try {
      const url = new URL(value);
      if ((url.protocol === "https:" || url.protocol === "http:") && !url.username && !url.password)
        return url.href;
    } catch {}
    return "";
  }
  function send(tab, action, data) {
    post?.({ type: "browser", id: tab.id, action, ...data });
  }
  function snapshot(tab) {
    const s = tab.state;
    return {
      ...tab.base,
      tabType: "web",
      url: s.url,
      committedUrl: s.url,
      title: s.title || s.url,
      faviconUrl: null,
      securityState: null,
      isLoading: !!s.loading,
      isWaitingForResponse: !!s.loading,
      canGoBack: !!s.back,
      canGoForward: !!s.forward,
      isSuspended: false,
    };
  }
  function publish(tab) {
    if (tab.state && tab.base)
      tab.emit?.({ browserTabId: tab.key, conversationId: tab.conversationId, snapshot: snapshot(tab) });
  }
  function dispose(tab) {
    if (!tab || tabs.get(tab.key) !== tab) return;
    tabs.delete(tab.key);
    finish(tab.key,{ok:false,error:tr("标签页已关闭","Tab closed.")});
    if (tab.state) send(tab, "close");
    schedule();
  }
  // The renderer can transfer a provisional tab to a real conversation when
  // its first message is sent. Retain the Android WebView and navigation history.
  function transfer(from, to, conversationId) {
    const tab = tabs.get(from);
    if (!tab || !to || typeof to !== "string") return;
    const existing = tabs.get(to);
    if (existing && existing !== tab) {
      if (existing.state) return;
      tab.base = existing.base || tab.base;
      tab.emit = existing.emit || tab.emit;
    }
    tabs.delete(from);
    const pending = openings.get(from);
    if (pending) {
      openings.delete(from);
      pending.key = to;
      openings.set(to, pending);
    }
    tab.key = to;
    tab.conversationId = conversationId;
    tabs.set(to, tab);
    schedule();
  }
  function entry(message) {
    const key = message.browserTabId;
    if (!key || typeof key !== "string") return;
    if (!tabs.has(key)) tabs.set(key, { id: crypto.randomUUID().slice(0, 12), key });
    const tab = tabs.get(key);
    tab.conversationId = message.conversationId;
    return tab;
  }
  function handle(message, emit) {
    const sync = message.type === "browser-sidebar-sync";
    const p = sync ? message.payload : message;
    // Keep forwarding lifecycle events so the desktop host updates its own
    // persistence metadata, including closes by keyboard or the tab context menu.
    if (!sync && p.command?.type === "close-tab") {
      dispose(tabs.get(p.browserTabId));
      return false;
    }
    if (!sync && p.command?.type === "transfer-conversation") {
      transfer(p.browserTabId, p.command.targetBrowserTabId, p.command.targetConversationId);
      return false;
    }
    if (sync && p?.transferSourceBrowserTabId) {
      transfer(p.transferSourceBrowserTabId, p.browserTabId, p.conversationId);
    }
    const tab = p && entry(p);
    if (!tab) return false;
    tab.emit = emit;
    if (sync) {
      tab.visible = p.visible;
      schedule();
      return false; // retain the renderer's native tab lifecycle and metadata
    }
    const command = p.command;
    const action = commands.get(command?.type);
    if (!post || !action) return false;
    if (action === "navigate") {
      const url = safeURL(command.url);
      if (!url) return false;
      // MobileTabs accepts at most 8192 UTF-16 units. A longer URL would
      // never produce a browser-state response, leaving this tab spinning.
      if (url.length > 8192) {
        const notice = document.createElement("div");
        document.getElementById("codex-phone-notice")?.remove();
        notice.id = "codex-phone-notice";
        notice.setAttribute("role", "status");
        notice.textContent = tr("网址过长，请缩短后重试","URL is too long. Shorten it and try again.");
        document.body.append(notice);
        setTimeout(() => notice.remove(), 3200);
        publish(tab);
        return true;
      }
      const pending = openings.get(tab.key);
      if (pending && tab.state) finish(tab.key,{ok:false,error:tr("标签页已切换导航","Tab navigated elsewhere.")});
      tab.state = { ...tab.state, url, title: "", loading: true };
      send(tab, action, { url });
      publish(tab);
      schedule();
      return true;
    }
    if (!tab.state) return false;
    if (action === "stop") finish(tab.key,{ok:false,error:tr("已停止加载","Loading stopped.")});
    send(tab, action);
    return true;
  }
  function merge(message) {
    const tab = entry(message);
    if (!tab || !message.snapshot) return;
    tab.base = message.snapshot;
    if (tab.state) message.snapshot = snapshot(tab);
  }
  function receive(message) {
    if (message?.type !== "browser-state") return;
    for (const tab of tabs.values()) {
      if (message.id !== tab.id || !tab.state) continue;
      const state = {
        url: safeURL(message.url) || tab.state.url,
        title: String(message.title || "").slice(0, 512),
        loading: !!message.loading,
        back: !!message.back,
        forward: !!message.forward,
      };
      // A navigation request, an address-bar update, and a committed page
      // are separate events. Do not report success on queued/stopped loads.
      if (message.error) finish(tab.key,{ok:false,error:String(message.error).slice(0,180)});
      else if (!state.loading && message.committed === true && safeURL(message.url))
        finish(tab.key,{ok:true,url:state.url,title:state.title});
      if (Object.keys(state).some((key) => state[key] !== tab.state[key])) {
        tab.state = state;
        publish(tab);
      }
      return;
    }
  }
  const resize = new ResizeObserver(schedule);
  // A blank tab has no Android surface until its first navigation.
  function hasVisiblePage() {
    if (!tabs.size) return false;
    for (const tab of tabs.values()) if (tab.visible && tab.state) return true;
    return false;
  }
  function schedule() {
    // Keep one final frame to hide or detach a previously displayed surface.
    if (scheduled || !post || (!surface && !hasVisiblePage())) return;
    scheduled = true;
    requestAnimationFrame(layout);
  }
  function layout() {
    scheduled = false;
    const root = document.documentElement;
    let current, rect;
    if (
      hasVisiblePage() &&
      !document.hidden &&
      !root.hasAttribute("data-codex-drawer-open") &&
      ![...document.querySelectorAll(overlaySelector)].some(
        (el) =>
          el.dataset.state !== "closed" &&
          el.getClientRects().length &&
          !el.closest('[inert],[aria-hidden="true"]') &&
          getComputedStyle(el).visibility !== "hidden",
      )
    ) {
      for (const panel of document.querySelectorAll(panelSelector)) {
        const tab = tabs.get(panel.dataset.tabId);
        if (!tab?.state || !tab.visible || panel.closest('[inert],[aria-hidden="true"]')) continue;
        if (innerWidth < 1024 && panel.closest("aside") && !root.hasAttribute("data-codex-right-open"))
          continue;
        const node = panel.querySelector(surfaceSelector);
        const area = node?.getBoundingClientRect();
        if (
          !area ||
          area.width < 20 ||
          area.height < 20 ||
          area.bottom <= 0 ||
          area.right <= 0 ||
          area.left >= innerWidth ||
          area.top >= innerHeight ||
          getComputedStyle(node).visibility === "hidden"
        ) continue;
        if (surface !== node) {
          resize.disconnect();
          resize.observe(node);
          surface = node;
        }
        current = tab;
        rect = area;
        break;
      }
    }
    for (const tab of tabs.values()) {
      if (tab !== current && tab.layout) {
        tab.layout = "";
        send(tab, "layout", { visible: false });
      }
    }
    if (!current) {
      resize.disconnect();
      surface = null;
      return;
    }
    const unit = (x) => Math.min(1, Math.max(0, x));
    const box = {
      visible: true,
      x: unit(rect.left / innerWidth),
      y: unit(rect.top / innerHeight),
      right: unit(rect.right / innerWidth),
      bottom: unit(rect.bottom / innerHeight),
    };
    const signature = JSON.stringify(box);
    if (signature !== current.layout) {
      current.layout = signature;
      send(current, "layout", box);
    }
  }
  window.addEventListener(
    "click",
    (event) => {
      const close = event.target.closest?.("[data-app-shell-tab-close-button]");
      const row = close?.closest("[data-tab-id]");
      const tab = row && tabs.get(row.dataset.tabId);
      if (!tab) return;
      // Native tabs can remain connected until their exit animation ends.
      setTimeout(() => {
        if (
          tab.key !== row.dataset.tabId ||
          tabs.get(tab.key) !== tab ||
          [...document.querySelectorAll("[data-app-shell-tab-controller]")].some(
            (el) => el.dataset.tabId === tab.key,
          )
        )
          return;
        dispose(tab);
      }, 260);
    },
    true,
  );
  document.addEventListener("visibilitychange", schedule);
  window.addEventListener("resize", schedule);
  window.addEventListener("pagehide", (event) => {
    if (event.persisted) return;
    for (const tab of tabs.values()) if (tab.state) send(tab, "close");
    for (const key of openings.keys()) finish(key,{ok:false,error:tr("会话已关闭","Session closed.")});
    tabs.clear();
    resize.disconnect();
  });
  window.visualViewport?.addEventListener("resize", schedule);
  // A closing <dialog> has already lost its open attribute by the time the
  // observer runs. Match the element itself so the retained WebView reappears.
  const relevant = [panelSelector, overlaySelector, "dialog", "[data-app-shell-pane-content-viewport]"].join(",");
  new MutationObserver((changes) => {
    if (!post || scheduled || !hasVisiblePage()) return;
    for (const change of changes) {
      if (change.type === "attributes") {
        if (
          change.target === document.documentElement ||
          change.attributeName === "role" ||
          change.target.matches(relevant) ||
          (["hidden", "aria-hidden", "inert"].includes(change.attributeName) &&
            change.target.querySelector(relevant))
        ) return schedule();
        continue;
      }
      for (const node of [...change.removedNodes, ...change.addedNodes])
        if (
          node.nodeType === 1 &&
          (node.matches(relevant) || (node.childElementCount && node.querySelector(relevant)))
        )
          return schedule();
    }
  }).observe(document, {
    childList: true,
    subtree: true,
    attributes: true,
    attributeFilter: [
      "data-codex-drawer-open",
      "data-codex-right-open",
      "inert",
      "aria-hidden",
      "hidden",
      "open",
      "role",
      "data-state",
    ],
  });
  window.solnextBrowser = Object.freeze({
    open,
    follow(value) {
      const url = safeURL(value);
      if (!url || url.length > 8192) return false;
      window.dispatchEvent(new CustomEvent("codex-follow-link",{detail:url}));
      return true;
    },
    external(value) {
      const url = safeURL(value);
      if (url && url.length <= 8192) post?.({type:"external-link",url});
    },
    handle,
    merge,
    receive,
    connect(fn) {
      for (const key of openings.keys()) finish(key, {ok:false,error:tr("会话已断开","Session disconnected.")});
      post = typeof fn === "function" ? fn : null;
      for (const tab of tabs.values()) tab.layout = "";
      schedule();
    },
  });
})();
