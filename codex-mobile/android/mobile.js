/*
 * Android adaptation of 26.1103's mobile-interactions-v3.
 * All navigation, documents, IME input, and task actions stay in the renderer.
 * This script only presents the existing left and right panes as touch sheets.
 */
(() => {
  "use strict";
  if (window.__codexMobile) return;

  const root = document.documentElement;
  const phone = matchMedia("(max-width:768px)");
  const compact = matchMedia("(max-width:1023px)");
  const leftSelector = "aside.app-shell-left-panel";
  const rightSelector = 'aside[data-app-shell-focus-area="right-panel"]';
  const sideButton = 'button[aria-controls="app-shell-sidebar"],button[data-app-shell-sidebar-trigger]';
  const nativeOverlay =
    'dialog[open],[role="dialog"],[role="alertdialog"],[role="menu"],[role="listbox"],[data-radix-menu-content]';
  const watched = [
    leftSelector,
    rightSelector,
    sideButton,
    "#app-shell-sidebar",
    "#settings-search",
    "nav.sidebar-navigation",
    "[data-app-shell-tabs]",
    "[data-app-shell-workspace-layout-toggle]",
  ].join(",");
  const usable = (node) =>
    node && !node.disabled && !node.closest('[aria-hidden="true"],[inert],[hidden]');
  const toggle = (selector) => [...document.querySelectorAll(selector)].find(usable);
  const tr = (label) => {
    const fn = window.__codexMobileI18n?.t;
    if (typeof fn === "function") return fn(label, root.lang);
    return /^zh(?:[-_]|$)/i.test(root.lang || "zh") ? label : ({
      "收起预览，返回对话": "Close preview and return to chat",
      "关闭侧边栏": "Close sidebar",
      "返回对话": "Back to chat",
      "向右滑动收起": "Swipe right to close",
    }[label] || label);
  };
  const findButtonByAria = (matcher) => {
    const scoped = [...document.querySelectorAll("button[data-app-shell-workspace-layout-toggle][aria-label]")];
    const rest = [...document.querySelectorAll("button[aria-label]")];
    const seen = new Set();
    for (const b of [...scoped, ...rest]) {
      if (seen.has(b)) continue;
      seen.add(b);
      if (usable(b) && !b.hasAttribute("data-codex-close") && matcher((b.getAttribute("aria-label") || "").trim())) {
        return b;
      }
    }
    return undefined;
  };
  const hideSidebar = () =>
    toggle('button[aria-controls="app-shell-sidebar"][aria-expanded="true"],button[data-app-shell-sidebar-trigger][aria-expanded="true"]') ||
    findButtonByAria((label) =>
      window.__codexMobileI18n?.isHideSidebarLabel?.(label) ||
      label === "隐藏侧边栏" || label === "Hide sidebar" || label === "关闭侧边栏",
    );
  const hidePreview = () =>
    findButtonByAria((label) =>
      window.__codexMobileI18n?.isHideTabsLabel?.(label) ||
      window.__codexMobileI18n?.isClosePanelLabel?.(label) ||
      label === "隐藏标签页" || label === "Hide tabs" ||
      label === "关闭面板" || label === "Close panel" || label === "パネルを閉じる",
    );
  const splitView = () =>
    findButtonByAria((label) =>
      window.__codexMobileI18n?.isSplitOrExitFullLabel?.(label) ||
      label === "退出完整视图" || label === "Exit full view" ||
      label === "进入拆分视图" || label === "进入分屏视图" || label === "Enter split view",
    );

  let drawer = null;
  let preview = null;
  let syncPending = false;
  let viewportPending = false;
  let lastHeight, lastWidth, lastTop, lastIme, lastShort;
  let reliableVh = false, lastHeightCss;
  const homeSelector = "[data-home-feed-composer] [data-codex-composer-root]";
  // Markdown animation is optional. The transcript also owns non-animated
  // turns and virtualized rows, while the composer lives outside it.
  const streamedText = '[data-thread-user-message-navigation-content],[data-markdown-text-style="assistant-message"],[data-markdown-animated],[data-markdown-copy-content],pre,code';
  let homeComposer = null;
  let inspectHome = true;
  let revealPending = false;

  function hasTopLayer() {
    return [...document.querySelectorAll(nativeOverlay)].some(
      (el) =>
        el !== drawer?.panel &&
        el !== preview?.panel &&
        usable(el) &&
        el.dataset.state !== "closed" &&
        el.getClientRects().length &&
        getComputedStyle(el).visibility !== "hidden",
    );
  }

  // Only a requested dismissal may operate a native visibility toggle.
  // No simulated keystrokes, closing tabs, submit buttons, or permission actions.
  function closeDrawer() {
    if (!drawer?.panel.isConnected) return false;
    if (drawer.swipe.closing) return true;
    const target = hideSidebar();
    if (!target) return false;
    target.click();
    scheduleSync();
    return true;
  }

  function closeSidebarOnNav() {
    if (closeDrawer()) return true;
    // Leaving Settings returns to the chat route while the desktop sidebar
    // remains expanded; close it cleanly so the drawer does not pop back open.
    if (!phone.matches || document.getElementById("settings-search")) return false;
    const target = hideSidebar();
    if (!target) return false;
    target.click();
    scheduleSync();
    return true;
  }

  function closePreview() {
    if (!preview?.panel.isConnected) return false;
    if (preview.swipe.closing) return true;
    const target = hidePreview();
    if (target) {
      target.click();
      scheduleSync();
      return true;
    }
    const split = splitView();
    if (!split) return false;
    // The full view uses the same toggle to return to split view before hiding.
    // Only follow up on that exact pane. Never close a document or retry a toggle.
    const current = preview;
    split.click();
    requestAnimationFrame(() => {
      if (preview === current && usable(current.panel) && current.panel.isConnected && !hasTopLayer()) {
        hidePreview()?.click();
      }
      scheduleSync();
    });
    return true;
  }

  function closeIfOpen() {
    if (hasTopLayer()) return false;
    return preview ? closePreview() : closeDrawer();
  }
  window.__codexMobile = Object.freeze({ closeIfOpen });

  // On short Android viewports the desktop welcome prompt occupies the space
  // above the editor. Scroll only that landing page, never the conversation.
  function revealComposer() {
    revealPending = false;
    if (!compact.matches || drawer || preview || !homeComposer?.isConnected) return;
    // Wait for the last keyboard resize before adjusting the home scroll. Do
    // not fight the WebView's own focus pan on every intermediate frame.
    if (viewportPending) return scheduleReveal();
    if (Math.abs((window.visualViewport?.scale || 1) - 1) > 0.02) return;
    const editor = homeComposer;
    const scroller = editor?.closest('[class~="group/home-composer-layout"]')?.parentElement;
    if (!scroller || scroller.clientHeight >= scroller.scrollHeight || !usable(editor)) return;
    const bottom = editor.getBoundingClientRect().bottom + 12;
    const edge = scroller.getBoundingClientRect().bottom;
    if (bottom > edge) scroller.scrollTop += Math.ceil(bottom - edge);
  }
  function scheduleReveal() {
    if (revealPending || !homeComposer?.isConnected) return;
    revealPending = true;
    requestAnimationFrame(revealComposer);
  }

  function updateViewport() {
    viewportPending = false;
    if (document.hidden) return;
    const view = window.visualViewport;
    // Do not resize the layout to a zoomed viewport.
    if (view && Math.abs(view.scale - 1) > 0.02) return;
    const height = Math.round(view?.height || innerHeight);
    const width = Math.round(view?.width || innerWidth);
    if (height <= 0) return;
    const ime = compact.matches && innerHeight - height > 80;
    // Clamp non-IME visualViewport.offsetTop to 0 so ColorOS / OEM recents card resume
    // zoom animations never shift #root upward into a vertical bounce loop.
    const top = ime ? Math.max(0, Math.round(view?.offsetTop || 0)) : 0;
    const resized = height !== lastHeight || width !== lastWidth || ime !== lastIme;
    // A WebView that resizes its layout already updates vh on each IME frame.
    // Keep the numeric height for revealComposer even when the CSS stays stable.
    const heightCss = reliableVh && view?.height > 0 && height === innerHeight && top === 0
      ? "100vh" : height + "px";
    if (heightCss !== lastHeightCss) {
      root.style.setProperty("--codex-visible-height", heightCss);
      lastHeightCss = heightCss;
    }
    if (top !== lastTop) root.style.setProperty("--codex-visible-top", top + "px");
    if (ime !== lastIme) root.toggleAttribute("data-codex-ime", ime);
    // With resizes-content the layout viewport shrinks too. Relying on the
    // IME height difference alone therefore misses the most common keyboard.
    const short = compact.matches && height <= 540;
    if (short !== lastShort) root.toggleAttribute("data-codex-short-screen", short);
    lastShort = short;
    lastHeight = height;
    lastWidth = width;
    lastTop = top;
    lastIme = ime;
    if (inspectHome) homeComposer = document.querySelector(homeSelector);
    if (inspectHome || resized) scheduleReveal();
    inspectHome = false;
  }
  function scheduleViewport() {
    if (viewportPending) return;
    viewportPending = true;
    requestAnimationFrame(updateViewport);
  }

  function configureViewport() {
    const meta = document.querySelector('meta[name="viewport"]');
    if (meta) {
      if (!meta.content.includes("viewport-fit")) meta.content += ",viewport-fit=cover";
      if (!meta.content.includes("interactive-widget"))
        meta.content += ",interactive-widget=resizes-content";
    }
    // A few WebView builds have a usable visualViewport but resolve vh
    // to zero. Test it once per document, never on scroll or during input.
    if (document.body && innerHeight > 0) {
      const probe = document.createElement("div");
      probe.style.cssText = "position:fixed;top:0;left:0;width:1px;height:100vh;visibility:hidden;pointer-events:none";
      document.body.append(probe);
      const measured = probe.offsetHeight;
      reliableVh = measured > 0 && measured === innerHeight;
      root.toggleAttribute("data-codex-zero-vh", measured === 0);
      probe.remove();
    }
    updateViewport();
    scheduleSync();
  }

  // Use a real button for TalkBack. Keep the icon local, with no HTML injection.
  function returnButton(kind, label, dismiss) {
    const button = document.createElement("button");
    button.type = "button";
    button.setAttribute("data-codex-" + kind, "");
    button.setAttribute("aria-label", label);
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("width", "20");
    svg.setAttribute("height", "20");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("aria-hidden", "true");
    const path = document.createElementNS(svg.namespaceURI, "path");
    path.setAttribute("d", "m14 6-6 6 6 6");
    path.setAttribute("fill", "none");
    path.setAttribute("stroke", "currentColor");
    path.setAttribute("stroke-linecap", "round");
    path.setAttribute("stroke-linejoin", "round");
    path.setAttribute("stroke-width", "1.8");
    svg.append(path);
    button.append(svg);
    button.addEventListener("click", dismiss);
    return button;
  }

  function swipe(panel, handle, shade, direction, dismiss) {
    const prop = direction < 0 ? "--codex-drag-x" : "--codex-right-drag";
    const flag = direction < 0 ? "data-codex-dragging" : "data-codex-right-dragging";
    let gesture = null;
    let paint = 0;
    let closing = 0;
    let ignoreClickUntil = 0;
    function settle(close = false) {
      const dragging = gesture?.locked;
      gesture = null;
      if (paint) cancelAnimationFrame(paint);
      paint = 0;
      if (dragging) {
        panel.removeAttribute(flag);
        shade.removeAttribute("data-codex-shade-dragging");
      }
      if (close) {
        // Keep moving out until the native toggle is reconciled. Never reset
        // to x=0 for a frame or toggle twice while React is removing the pane.
        panel.style.setProperty(prop, direction * 100 + "%");
        shade.style.opacity = "0";
        // Restore only the visual state if the renderer declined to close.
        closing = setTimeout(() => settle(), 450);
      } else if (dragging || closing) {
        if (closing) clearTimeout(closing);
        closing = 0;
        panel.style.removeProperty(prop);
        shade.style.removeProperty("opacity");
      }
    }
    function cancel(e) {
      if (!gesture || (e.pointerId != null && e.pointerId !== gesture.id)) return;
      // A child can lose implicit capture when the handle acquires it.
      if (e.type === "lostpointercapture" && e.target !== handle) return;
      settle();
    }
    function down(e) {
      if (closing) return;
      if (gesture) settle();
      if (e.isPrimary) ignoreClickUntil = 0;
      if (
        e.pointerType === "mouse" ||
        !e.isPrimary ||
        e.button !== 0 ||
        e.target.closest(
          'input,textarea,[contenteditable="true"],[role="slider"],video,audio,pre,[data-codex-right-close],[data-codex-close]',
        )
      )
        return;
      gesture = {
        id: e.pointerId,
        x: e.clientX,
        y: e.clientY,
        lastX: e.clientX,
        lastTime: e.timeStamp,
        speed: 0,
        offset: 0,
        locked: false,
        width: 0,
      };
    }
    function track(e, releasing) {
      const g = gesture;
      if (!g || g.id !== e.pointerId) return;
      const dx = direction * (e.clientX - g.x);
      const dy = Math.abs(e.clientY - g.y);
      if (!g.locked) {
        if (Math.max(Math.abs(dx), dy) < 10) {
          if (releasing) settle();
          return;
        }
        // Commit to the first clear direction. A scroll or a reverse swipe
        // cannot turn into a dismissal when the finger curves on release.
        if (dx < 10 || dx < dy * 1.35) return settle();
        // Taps and vertical scrolls need neither layout reads nor style writes.
        g.width = panel.getBoundingClientRect().width;
        if (!(g.width > 0)) return settle();
        g.locked = true;
        if (!releasing) {
          panel.setAttribute(flag, "");
          shade.setAttribute("data-codex-shade-dragging", "");
          try {
            handle.setPointerCapture(e.pointerId);
          } catch {}
        }
      }
      if (e.clientX !== g.lastX) {
        const dt = e.timeStamp - g.lastTime;
        g.speed = dt > 0 ? direction * (e.clientX - g.lastX) / dt : 0;
        g.lastX = e.clientX;
        g.lastTime = e.timeStamp;
      }
      g.offset = Math.min(g.width, Math.max(0, dx));
      if (releasing) {
        ignoreClickUntil = performance.now() + 320;
        const shouldDismiss = dx >= dy * 1.35 &&
          (g.offset > Math.min(88, g.width * 0.25) ||
            (g.offset > 28 && g.speed > 0.47 && e.timeStamp - g.lastTime < 100));
        const accepted = shouldDismiss && panel.isConnected && !hasTopLayer() && dismiss();
        if (gesture === g) settle(accepted);
        return;
      }
      if (!paint)
        paint = requestAnimationFrame(() => {
          paint = 0;
          if (g !== gesture) return;
          panel.style.setProperty(prop, direction * g.offset + "px");
          shade.style.opacity = String(1 - g.offset / g.width);
        });
    }
    const move = e => track(e, false);
    const up = e => track(e, true);
    function ignoreSwipeClick(e) {
      if (e.isTrusted && e.detail && performance.now() < ignoreClickUntil) {
        ignoreClickUntil = 0;
        e.preventDefault();
        e.stopImmediatePropagation();
      }
    }
    // A nested row can stop propagation for its own menu or reorder gesture.
    // Observe in capture without preventing native scrolling or ordinary taps.
    const watch = { capture: true, passive: true };
    handle.addEventListener("pointerdown", down, watch);
    handle.addEventListener("pointermove", move, watch);
    handle.addEventListener("pointerup", up, watch);
    handle.addEventListener("pointercancel", cancel, watch);
    handle.addEventListener("lostpointercapture", cancel, watch);
    handle.addEventListener("click", ignoreSwipeClick, true);
    window.addEventListener("blur", cancel);
    function release() {
      settle();
      handle.removeEventListener("pointerdown", down, watch);
      handle.removeEventListener("pointermove", move, watch);
      handle.removeEventListener("pointerup", up, watch);
      handle.removeEventListener("pointercancel", cancel, watch);
      handle.removeEventListener("lostpointercapture", cancel, watch);
      handle.removeEventListener("click", ignoreSwipeClick, true);
      window.removeEventListener("blur", cancel);
    }
    return { release, get closing() { return !!closing; } };
  }

  function attach(panel, right) {
    const dismiss = right ? closePreview : closeDrawer;
    const host = panel.parentElement;
    const flag = right ? "data-codex-right-panel" : "data-codex-mobile-drawer";
    const openFlag = right ? "data-codex-right-open" : "data-codex-drawer-open";
    const shade = document.createElement("div");
    shade.setAttribute(right ? "data-codex-right-shade" : "data-codex-drawer-shade", "");
    shade.setAttribute("aria-hidden", "true");
    shade.addEventListener("click", dismiss);
    host.append(shade);
    const button = right
      ? returnButton("right-close", tr("收起预览，返回对话"), dismiss)
      : returnButton("close", tr("关闭侧边栏"), dismiss);
    let bar = button;
    let frame = null;
    let clip = null;
    let backText = null;
    let hintNode = null;
    if (right) {
      host.setAttribute("data-codex-right-host", "");
      frame = [...panel.querySelectorAll("div[style]")].find(
        (el) => el.style.minWidth && el.style.width,
      );
      clip = frame?.parentElement;
      frame?.setAttribute("data-codex-right-frame", "");
      clip?.setAttribute("data-codex-right-clip", "");
      bar = document.createElement("div");
      bar.setAttribute("data-codex-right-bar", "");
      backText = document.createTextNode(tr("返回对话"));
      button.append(backText);
      const hint = document.createElement("span");
      hint.setAttribute("data-codex-right-hint", "");
      hint.textContent = tr("向右滑动收起");
      hintNode = hint;
      bar.append(button, hint);
    }
    panel.append(bar);
    panel.setAttribute(flag, "");
    root.setAttribute(openFlag, "");
    const gesture = swipe(panel, right ? bar : panel, shade, right ? 1 : -1, dismiss);
    return {
      panel,
      bar,
      shade,
      swipe: gesture,
      refreshLocale() {
        button.setAttribute("aria-label", right ? tr("收起预览，返回对话") : tr("关闭侧边栏"));
        if (backText) backText.data = tr("返回对话");
        if (hintNode) hintNode.textContent = tr("向右滑动收起");
      },
      release() {
        gesture.release();
        if (right) host.removeAttribute("data-codex-right-host");
        frame?.removeAttribute("data-codex-right-frame");
        clip?.removeAttribute("data-codex-right-clip");
        root.removeAttribute(openFlag);
        panel.removeAttribute(flag);
        bar.remove();
        shade.remove();
      },
    };
  }

  function reconcile(current, panel, right) {
    if (current?.panel === panel && current.bar.isConnected && current.shade.isConnected) return current;
    current?.release();
    return panel ? attach(panel, right) : null;
  }

  let inSettings = false;
  function sync() {
    syncPending = false;
    const side = phone.matches ? document.getElementById("app-shell-sidebar")?.closest(leftSelector) : null;
    const isSettingsRail = !!side?.querySelector("#settings-search");
    if (isSettingsRail) {
      inSettings = true;
    } else if (inSettings) {
      inSettings = false;
      const toggleBtn = phone.matches && usable(side) ? hideSidebar() : null;
      if (toggleBtn) {
        drawer = reconcile(drawer, null, false);
        toggleBtn.click();
        scheduleSync();
        return;
      }
    }
    const nextSide = !isSettingsRail && usable(side) && hideSidebar() ? side : null;
    const right =
      compact.matches &&
      [...document.querySelectorAll(rightSelector)].find(
        (p) => usable(p) && p.querySelector("[data-app-shell-tabs]"),
      );
    const nextRight = right && (hidePreview() || splitView()) ? right : null;
    drawer = reconcile(drawer, nextSide, false);
    preview = reconcile(preview, nextRight, true);
    // The upstream browser shim calls this on user navigation from the drawer.
    const shim = window.__ELECTRON_SHIM__;
    if (shim && shim.closeSidebar !== closeSidebarOnNav) shim.closeSidebar = closeSidebarOnNav;
  }
  function scheduleSync() {
    if (syncPending) return;
    syncPending = true;
    requestAnimationFrame(sync);
  }

  function textOnlyMutation(record) {
    if (record.type !== "childList") return false;
    const added = record.addedNodes, removed = record.removedNodes;
    return (added.length === 1 || removed.length === 1) &&
      (!added.length || (added.length === 1 && added[0].nodeType === 3)) &&
      (!removed.length || (removed.length === 1 && removed[0].nodeType === 3));
  }
  // Ignore token streaming and editor mutations. A shell transition only needs
  // one pass per frame even when React replaces several nested nodes together.
  new MutationObserver((records) => {
    if (homeComposer && !homeComposer.isConnected) homeComposer = null;
    if (!compact.matches && !drawer && !preview) return;
    let langChanged = false;
    for (const record of records) {
      if (record.type === "attributes" && record.attributeName === "lang") {
        if (record.target === root) langChanged = true;
        continue;
      }
      if (syncPending && inspectHome) continue;
      if (textOnlyMutation(record)) continue;
      if (record.type === "attributes") {
        if (!syncPending && record.target.matches(watched)) scheduleSync();
      } else {
        if (record.target.closest?.(streamedText)) continue;
        for (const list of [record.addedNodes, record.removedNodes]) for (const node of list) {
          if (node.nodeType !== 1 || node.matches(streamedText)) continue;
          if (
            !inspectHome &&
            node.isConnected &&
            (node.hasAttribute("data-home-feed-composer") ||
              node.matches(homeSelector) ||
              (node.childElementCount && node.querySelector(homeSelector)))
          ) {
            inspectHome = true;
            scheduleViewport();
          }
          if (!syncPending && (node.matches(watched) || (node.childElementCount && node.querySelector(watched)))) {
            scheduleSync();
          }
        }
      }
    }
    if (langChanged) {
      drawer?.refreshLocale?.();
      preview?.refreshLocale?.();
    }
  }).observe(root, {
    childList: true,
    subtree: true,
    attributes: true,
    attributeFilter: ["aria-hidden", "aria-expanded", "aria-label", "inert", "lang"],
  });
  document.addEventListener(
    "keydown",
    (e) => {
      if (e.key !== "Escape" || e.isComposing || e.defaultPrevented || !(drawer || preview)) return;
      if (closeIfOpen()) {
        e.preventDefault();
        e.stopImmediatePropagation();
      }
    },
    true,
  );
  phone.addEventListener("change", scheduleSync);
  compact.addEventListener("change", () => {
    inspectHome = true;
    scheduleViewport();
    scheduleSync();
  });
  document.addEventListener("focusin", (event) => {
    const editor = event.target.closest?.("[data-codex-composer-root]");
    if (!editor) return;
    if (editor.matches(homeSelector)) inspectHome = true;
    scheduleViewport();
  });
  window.addEventListener("resize", scheduleViewport, { passive: true });
  window.visualViewport?.addEventListener("resize", scheduleViewport, { passive: true });
  window.visualViewport?.addEventListener("scroll", scheduleViewport, { passive: true });
  if (document.readyState === "loading")
    document.addEventListener("DOMContentLoaded", configureViewport, { once: true });
  else configureViewport();
})();
