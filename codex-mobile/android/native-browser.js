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
  // The embedded site is an isolated Android WebView. A toolbar action asks
  // for a single visible frame. Review, crop and draft insertion all happen
  // here, never in the site's document or the Electron proxy.
  let reviewing;
  function notice(text) {
    document.getElementById("codex-phone-notice")?.remove();
    const node = document.createElement("div");
    node.id = "codex-phone-notice";
    node.setAttribute("role", "status");
    node.textContent = text;
    document.body.append(node);
    setTimeout(() => node.remove(), 3400);
  }
  function cancelCapture(tab) {
    if (!tab?.capture) return;
    const capture = tab.capture;
    tab.capture = null;
    clearTimeout(capture.timeout);
    if (reviewing === capture) reviewing = null;
    capture.dialog?.remove();
    if (capture.comment) publish(tab);
    schedule();
  }
  function validCapture(tab, capture) {
    return tab.capture === capture && tabs.get(tab.key) === tab &&
      tab.conversationId === capture.conversation && tab.state.url === capture.url &&
      !document.hidden && location.pathname === capture.route;
  }
  function requestCapture(tab, comment) {
    if (reviewing || tab.capture || !tab.visible || document.hidden || !tab.state) return;
    if (window.navigator?.userActivation?.isActive === false) {
      publish(tab);
      return;
    }
    if (!tab.committed || tab.state.loading || (comment && tab.base?.commentModeDisabledReason)) {
      notice(tr("请先等待网页加载完成或检查网站限制", "Wait for the page to load or check site restrictions."));
      publish(tab);
      return;
    }
    const capture = tab.capture = {
      id: crypto.randomUUID(), conversation: tab.conversationId,
      url: tab.state.url, route: location.pathname, comment,
    };
    capture.timeout = setTimeout(() => {
      if (tab.capture !== capture) return;
      cancelCapture(tab);
      notice(tr("页面截图超时，请重试", "Page capture timed out. Try again."));
    }, 5500);
    // A menu item may be clicked while the WebView is hidden behind the
    // menu. Wait for layout to reattach the real page before capturing.
    schedule();
  }
  function receiveCapture(tab, message) {
    const capture = tab.capture;
    if (!capture?.sent || capture.id !== message.captureRequestId || capture.received) return;
    if (!validCapture(tab, capture) || !tab.visible || reviewing) return cancelCapture(tab);
    capture.received = true;
    const jpeg = message.captureJpeg;
    const failed = () => {
      if (tab.capture !== capture) return;
      cancelCapture(tab);
      notice(tr("无法截取当前页面，请重新加载", "Could not capture this page. Reload and try again."));
    };
    if (typeof jpeg !== "string" || jpeg.length > 655360 || !jpeg.startsWith("/9j/") ||
        !/^[A-Za-z0-9+/]+={0,2}$/.test(jpeg)) return failed();
    const image = new Image();
    image.onerror = failed;
    image.onload = () => {
      if (!validCapture(tab, capture) || !tab.visible || reviewing) {
        if (tab.capture === capture) cancelCapture(tab);
        return;
      }
      clearTimeout(capture.timeout);
      if (Math.max(image.width, image.height) > 1536 || Math.min(image.width, image.height) < 1)
        return failed();
      reviewing = capture;
      try { reviewCapture(tab, capture, image); } catch { failed(); }
    };
    image.src = "data:image/jpeg;base64," + jpeg;
  }

  function reviewCapture(tab, capture, image) {
    const dialog = capture.dialog = document.createElement("dialog");
    dialog.style.cssText = "margin:auto;width:min(94vw,540px);max-height:94dvh;overflow:auto;border:1px solid #8885;border-radius:18px;padding:14px;color:CanvasText;background:Canvas;box-shadow:0 10px 54px #0004";
    const add = (tag, label, css, parent = dialog) => {
      const node = document.createElement(tag);
      node.textContent = label;
      node.style.cssText = css;
      parent.append(node);
      return node;
    };
    const title = tr("网页批注", "Annotate page") + " · " + new URL(capture.url).hostname;
    dialog.setAttribute("aria-label", title);
    // Avoid focusing the optional note on open. Android's IME would obscure
    // the capture and the action row, particularly in split screen.
    const heading = add("strong", title, "display:block;overflow-wrap:anywhere;font-size:15px;outline:none");
    heading.tabIndex = -1;
    heading.autofocus = true;
    const hint = tr("轻点标记位置，拖动框选内容。确认后仅添加至草稿。", "Tap to mark or drag to select. Adds to draft only.");
    add("p", hint, "font-size:13px;opacity:.78;margin:5px 0 10px");
    const canvas = add("canvas", "", "display:block;margin:auto;max-width:100%;max-height:clamp(96px,94dvh - 266px,48dvh);width:auto;height:auto;touch-action:none;cursor:crosshair;outline:1px solid #8885;border-radius:5px");
    canvas.setAttribute("aria-label", hint);
    const w = canvas.width = image.width, h = canvas.height = image.height;
    const ctx = canvas.getContext("2d");
    let marker, dragging;
    const options = add("div", "", "display:flex;gap:8px;align-items:center;margin:8px 0");
    const button = "padding:8px 12px;font-size:14px;min-height:40px;color:inherit;background:#8882;border-radius:12px";
    const reset = add("button", tr("重置", "Reset"), button, options);
    const cropLabel = add("label", "", "display:flex;align-items:center;gap:5px;font-size:13px", options);
    const crop = add("input", "", "appearance:auto;width:18px;height:18px", cropLabel);
    crop.type = "checkbox";
    add("span", tr("仅添加选区", "Attach selection only"), "", cropLabel);
    const note = add("textarea", "", "display:block;box-sizing:border-box;resize:vertical;min-height:58px;width:100%;font-size:16px;color:inherit;border:1px solid #8886;border-radius:12px;padding:8px");
    note.maxLength = 4096;
    note.placeholder = tr("写下批注或粘贴选中的文字（可选）", "Add a note or paste selected text (optional)");
    note.setAttribute("aria-label", note.placeholder);
    const footer = add("div", "", "margin-top:10px;display:flex;justify-content:flex-end;gap:8px");
    const cancel = add("button", tr("取消", "Cancel"), button, footer);
    const apply = add("button", tr("添加至草稿", "Add to draft"), button + ";background:CanvasText;color:Canvas", footer);
    const draw = () => {
      ctx.drawImage(image, 0, 0);
      const rect = marker?.kind === "rect";
      crop.disabled = !rect;
      if (!rect) crop.checked = false;
      reset.disabled = !marker;
      if (!marker) return;
      const {x, y, width, height} = marker;
      const unit = Math.max(1, w / 330);
      if (rect && crop.checked) {
        ctx.fillStyle = "#0008";
        ctx.fillRect(0, 0, w, h);
        ctx.drawImage(image, x, y, width, height, x, y, width, height);
      }
      ctx.beginPath();
      if (rect) ctx.rect(x, y, width, height);
      else ctx.arc(x, y, 10 * unit, 0, Math.PI * 2);
      ctx.lineWidth = 5 * unit;
      ctx.strokeStyle = "#fff";
      ctx.stroke();
      ctx.lineWidth = 3 * unit;
      ctx.strokeStyle = "#eb412f";
      ctx.stroke();
    };
    const point = event => {
      const box = canvas.getBoundingClientRect();
      return {
        x: Math.round(Math.max(0, Math.min(1, (event.clientX - box.left) / box.width)) * w),
        y: Math.round(Math.max(0, Math.min(1, (event.clientY - box.top) / box.height)) * h),
      };
    };
    canvas.onpointerdown = e => {
      if (dragging || !e.isPrimary) return;
      canvas.setPointerCapture(e.pointerId);
      dragging = { ...point(e), id: e.pointerId, previous: marker };
    };
    canvas.onpointermove = canvas.onpointerup = e => {
      if (dragging?.id !== e.pointerId) return;
      const {x, y} = point(e);
      const width = Math.abs(x - dragging.x), height = Math.abs(y - dragging.y);
      marker = Math.min(width, height) >= Math.max(3, w / 80)
        ? { kind: "rect", x: Math.min(x, dragging.x), y: Math.min(y, dragging.y), width, height }
        : { kind: "point", x, y };
      if (e.type === "pointerup") dragging = null;
      draw();
    };
    canvas.onpointercancel = e => {
      if (dragging?.id !== e.pointerId) return;
      marker = dragging.previous;
      dragging = null;
      draw();
    };
    reset.onclick = () => { marker = null; draw(); };
    crop.onchange = draw;
    cancel.onclick = dialog.oncancel = () => cancelCapture(tab);
    apply.onclick = () => {
      if (!validCapture(tab, capture) || !tab.visible) return cancelCapture(tab);
      apply.disabled = true;
      let output = canvas;
      if (crop.checked && marker?.kind === "rect") {
        const {x, y, width, height} = marker;
        output = document.createElement("canvas");
        output.width = width;
        output.height = height;
        output.getContext("2d").drawImage(image, x, y, width, height, 0, 0, width, height);
      }
      const text = note.value.trim();
      output.toBlob(blob => {
        if (!validCapture(tab, capture) || !tab.visible) return cancelCapture(tab);
        if (!blob) { apply.disabled = false; return; }
        capture.applying = true;
        dialog.close();
        document.querySelector("[data-codex-right-close]")?.click();
        appendToDraft(tab, capture, blob, text);
      }, "image/jpeg", 0.93);
    };
    draw();
    document.body.append(dialog);
    dialog.showModal();
    schedule();
  }

  function appendToDraft(tab, capture, blob, text) {
    const deadline = performance.now() + 1600;
    const insert = () => {
      if (!validCapture(tab, capture)) {
        if (tab.capture === capture) cancelCapture(tab);
        return;
      }
      const editors = [...document.querySelectorAll('[data-codex-composer-root] [data-codex-composer][role="textbox"][contenteditable="true"]')]
        .filter(el => el.getClientRects().length && !el.closest('[inert],[aria-hidden="true"],dialog,aside'));
      if (editors.length !== 1) {
        if (performance.now() < deadline) return requestAnimationFrame(insert);
        cancelCapture(tab);
        notice(tr("未找到当前对话的输入框，请返回对话后重试", "No active composer. Return to chat and try again."));
        return;
      }
      const editor = editors[0];
      cancelCapture(tab);
      editor.focus({ preventScroll: true });
      // Append after existing content. Use the same paste pipeline as a
      // user-selected image, including upload validation and attachment limits.
      const selection = window.getSelection();
      selection?.collapse(editor, editor.childNodes.length);
      const paste = data => editor.dispatchEvent(new ClipboardEvent("paste", {
        bubbles: true, cancelable: true, clipboardData: data,
      }));
      if (text) {
        const plain = new DataTransfer();
        plain.setData("text/plain", (editor.textContent.trim() ? "\n" : "") + text);
        paste(plain);
      }
      const image = new DataTransfer();
      image.items.add(new File([blob], "page-" + Date.now() + ".jpg", {type: "image/jpeg"}));
      paste(image);
    };
    requestAnimationFrame(insert);
  }
  function snapshot(tab) {
    const s = tab.state;
    return {
      // The Android page can commit before the first Electron snapshot.
      // Advertise only the features provided by this actual WebView.
      comments: [], commentModeDisabledReason: null,
      siteToolsAvailability: { webMcp: "unavailable", annotations: "unavailable" },
      webMcpToolsRevision: 0, lastWebMcpToolCall: null, annotationModeEntrySource: null,
      zoomPercent: 100, isAudible: false, isAudioMuted: false, isCapturingUserMedia: false,
      ...tab.base,
      interactionMode: tab.capture?.comment ? "comment" : "browse",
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
    if (tab.state)
      tab.emit?.({ browserTabId: tab.key, conversationId: tab.conversationId, snapshot: snapshot(tab) });
  }
  function dispose(tab) {
    if (!tab || tabs.get(tab.key) !== tab) return;
    cancelCapture(tab);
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
    cancelCapture(tab);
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
      if (!tab.visible && tab.capture && !tab.capture.applying) cancelCapture(tab);
      schedule();
      return false; // retain the renderer's native tab lifecycle and metadata
    }
    const command = p.command;
    if (post && tab.state) {
      if (command?.type === "capture-screenshot" ||
          (command?.type === "set-interaction-mode" && command.interactionMode === "comment")) {
        requestCapture(tab, command.type === "set-interaction-mode");
        return true;
      }
      if (command?.type === "set-interaction-mode" && command.interactionMode === "browse" && tab.capture?.comment) {
        if (!tab.capture.applying) cancelCapture(tab);
        return true;
      }
    }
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
      cancelCapture(tab);
      tab.committed = false;
      tab.state = { ...tab.state, url, title: "", loading: true };
      send(tab, action, { url });
      publish(tab);
      schedule();
      return true;
    }
    if (!tab.state) return false;
    cancelCapture(tab);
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
      // Capture replies are one-shot, private payloads, never navigation
      // snapshots. Stale responses must not change the visible URL or title.
      if (message.captureRequestId != null) return receiveCapture(tab, message);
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
        finish(tab.key,{ok:true,url:state.url,title:state.title,mobileTabId:tab.id});
      tab.committed = !state.loading && !message.error && message.committed === true && !!safeURL(message.url);
      if (tab.capture && (!tab.committed || tab.capture.url !== state.url)) cancelCapture(tab);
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
      !reviewing &&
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
        // Depending on the desktop shell, the viewport either lives inside
        // the browser or encloses its focus target. Never paint over the chrome.
        const focus = panel.querySelector("[data-browser-sidebar-primary-focus-target]");
        const node = panel.querySelector(surfaceSelector) ||
          focus?.closest?.("[data-app-shell-pane-content-viewport]");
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
    // A desktop layout can be pinched or panned without a document resize.
    const visual = window.visualViewport;
    const left = visual?.offsetLeft || 0, top = visual?.offsetTop || 0;
    const width = visual?.width || innerWidth, height = visual?.height || innerHeight;
    const box = {
      visible: true,
      x: unit((rect.left - left) / width),
      y: unit((rect.top - top) / height),
      right: unit((rect.right - left) / width),
      bottom: unit((rect.bottom - top) / height),
    };
    if (box.right <= box.x || box.bottom <= box.y) box.visible = false;
    const signature = JSON.stringify(box);
    if (signature !== current.layout) {
      current.layout = signature;
      send(current, "layout", box);
    }
    const capture = current.capture;
    if (box.visible && capture && !capture.sent && validCapture(current, capture)) {
      capture.sent = true;
      send(current, "capture", { requestId: capture.id });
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
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) for (const tab of tabs.values()) cancelCapture(tab);
    schedule();
  });
  window.addEventListener("resize", schedule);
  window.addEventListener("pagehide", (event) => {
    if (event.persisted) return;
    for (const tab of tabs.values()) {
      cancelCapture(tab);
      if (tab.state) send(tab, "close");
    }
    for (const key of openings.keys()) finish(key,{ok:false,error:tr("会话已关闭","Session closed.")});
    tabs.clear();
    resize.disconnect();
  });
  window.visualViewport?.addEventListener("resize", schedule);
  window.visualViewport?.addEventListener("scroll", schedule);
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
      for (const tab of tabs.values()) {
        cancelCapture(tab);
        tab.layout = "";
      }
      schedule();
    },
  });
})();
