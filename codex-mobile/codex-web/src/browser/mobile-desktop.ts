// Desktop services whose implementation belongs in the foreground WebView.
// Do not read the system clipboard during startup, on focus, or from Bun.
export function adaptMobileClipboard<T extends object>(services: T): T {
  if (!sessionStorage.getItem("codex.mobile")) return services;
  const original = Reflect.get(services, "clipboard");
  if (!original) return services;
  function foreground() {
    if (document.hidden || !document.hasFocus() || !navigator.userActivation?.isActive)
      throw new DOMException("A foreground gesture is required.", "NotAllowedError");
  }
  async function readText(): Promise<string> {
    foreground();
    if (!navigator.clipboard?.readText)
      throw new DOMException("Paste through the keyboard.", "NotSupportedError");
    return navigator.clipboard.readText();
  }
  async function writeText(value: string): Promise<void> {
    if (typeof value !== "string") throw new TypeError("Expected clipboard text.");
    foreground();
    if (navigator.clipboard?.writeText) return navigator.clipboard.writeText(value);
    // Older WebViews support selection copy only. Never retry a denied request
    // through this path. Keep the editor selection and current draft intact.
    const previous = document.activeElement;
    const selection = window.getSelection();
    const ranges = selection ? Array.from({ length: selection.rangeCount },
      (_, i) => selection.getRangeAt(i).cloneRange()) : [];
    const temp = document.createElement("textarea");
    temp.style.cssText = "position:fixed;top:0;left:-9999px;opacity:0;pointer-events:none";
    temp.readOnly = true;
    temp.value = value;
    document.body.append(temp);
    try {
      temp.focus({ preventScroll: true });
      temp.select();
      if (!document.execCommand("copy"))
        throw new DOMException("Copy was not permitted.", "NotAllowedError");
    } finally {
      temp.remove();
      if (previous instanceof HTMLElement && previous.isConnected) previous.focus({ preventScroll: true });
      if (selection && ranges.length) {
        selection.removeAllRanges();
        for (const range of ranges) selection.addRange(range);
      }
    }
  }
  const clipboard = new Proxy(original, {
    get(target, key) {
      if (key === "readText") return readText;
      if (key === "writeText") return writeText;
      return Reflect.get(target, key);
    },
  });
  return new Proxy(services, {
    get: (target, key) => key === "clipboard" ? clipboard : Reflect.get(target, key),
  });
}

// Notify phone.js whenever the desktop settings service writes or receives a
// localeOverride change (including Auto <-> explicit transitions where <html lang> stays identical).
export function adaptMobileSettings<T extends object>(services: T): T {
  if (!sessionStorage.getItem("codex.mobile")) return services;
  const original = Reflect.get(services, "settings");
  // RpcStub is a callable proxy. Accessing method.apply / method.call on
  // it sends an RPC for a different path, so invoke the stub via Reflect.
  if (!original || (typeof original !== "object" && typeof original !== "function")) return services;
  const notify = () => {
    try {
      window.dispatchEvent(new CustomEvent("solnext-language-preference-changed"));
    } catch {}
  };
  const wrappers = new Map<PropertyKey, Function>();
  const settings = new Proxy(original, {
    get(target, key) {
      if (key !== "readAll" && key !== "write" && key !== "subscribe") return Reflect.get(target, key);
      if (wrappers.has(key)) return wrappers.get(key);
      const method = Reflect.get(target, key);
      if (typeof method !== "function") return method;
      const invoke = (...args: unknown[]) => {
        if (key === "subscribe" && args[0] === "localeOverride" && typeof args[1] === "function") {
          const callback = args[1];
          args[1] = (...values: unknown[]) => {
            notify();
            return Reflect.apply(callback, undefined, values);
          };
        }
        const result = Reflect.apply(method, target, args);
        if (key !== "readAll" && !(key === "write" && args[0] === "localeOverride")) return result;
        // Pull the RPC result only once. Desktop also disposes that handle
        // on abort or completion, even when the underlying write failed.
        const pending = Promise.resolve(result);
        pending.then(notify, () => {});
        if (pending !== result && typeof result?.[Symbol.dispose] === "function")
          return Object.assign(pending, { [Symbol.dispose]() { result[Symbol.dispose](); } });
        return pending;
      };
      wrappers.set(key, invoke);
      return invoke;
    },
  });
  return new Proxy(services, {
    get: (target, key) => key === "settings" ? settings : Reflect.get(target, key),
  });
}

type MenuRow = {
  label?: string;
  enabled?: boolean;
  index?: number;
  checked?: boolean;
  shortcut?: string;
  separator?: boolean;
  submenu?: MenuRow[];
};
type MenuLevel = { rows: MenuRow[]; label: string; focus?: number };
let active: { id: string; cancel: () => void } | undefined;

export function closeMobileMenu(id?: string): void {
  if (active && (id === undefined || active.id === id)) active.cancel();
}

export function showMobileMenu(id: string, payload: unknown): Promise<number | null> {
  const options = payload as { rows?: MenuRow[]; x?: number; y?: number };
  if (!Array.isArray(options?.rows) || !options.rows.length || document.hidden ||
      document.querySelector("dialog[open]:not(#solnext-menu)")) return Promise.resolve(null);
  closeMobileMenu();
  const tr = (cn: string, en: string) => {
    const fn = (window as unknown as { __codexMobileI18n?: { t?: (k: string, l?: string) => string } }).__codexMobileI18n?.t;
    if (typeof fn === "function") return fn(cn, document.documentElement.lang);
    return /^zh(?:[-_]|$)/i.test(document.documentElement.lang || "zh") ? cn : en;
  };
  const levels: MenuLevel[] = [{ rows: options.rows, label: tr("操作", "Actions") }];
  return new Promise(resolve => {
    const dialog = document.createElement("dialog");
    const controller = new AbortController();
    const { signal } = controller;
    function finish(index: number | null = null) {
      if (signal.aborted) return;
      controller.abort();
      if (active?.id === id) active = undefined;
      if (dialog.open) dialog.close();
      dialog.remove();
      resolve(index);
    }
    const cancel = () => finish();
    const back = () => {
      if (levels.length === 1) return cancel();
      levels.pop();
      render();
    };
    const position = () => {
      const viewport = window.visualViewport;
      const left = viewport?.offsetLeft ?? 0, top = viewport?.offsetTop ?? 0;
      const width = viewport?.width ?? window.innerWidth;
      const height = viewport?.height ?? window.innerHeight;
      dialog.style.maxHeight = Math.max(0, height - 24) + "px";
      dialog.style.maxWidth = Math.max(0, width - 24) + "px";
      const box = dialog.getBoundingClientRect();
      const x = options.x ?? (width - box.width) / 2;
      const y = options.y ?? (height - box.height) / 2;
      dialog.style.left = left + Math.max(12, Math.min(x, width - box.width - 12)) + "px";
      dialog.style.top = top + Math.max(12, Math.min(y, height - box.height - 12)) + "px";
    };
    const buttons = () => Array.from(dialog.querySelectorAll<HTMLButtonElement>("button:enabled"));
    function render() {
      const level = levels.at(-1)!;
      dialog.replaceChildren();
      dialog.setAttribute("aria-label", level.label);
      const rowButton = (label: string) => {
        const button = document.createElement("button");
        button.type = "button";
        button.setAttribute("role", "menuitem");
        button.style.cssText = "display:flex;gap:10px;align-items:center;width:100%;min-height:44px;padding:8px 12px;text-align:start;border-radius:10px;font-size:14px;line-height:1.4";
        const title = document.createElement("span");
        title.style.cssText = "flex:1;overflow-wrap:anywhere";
        title.textContent = label;
        button.append(title);
        dialog.append(button);
        return button;
      };
      if (levels.length > 1) {
        const previous = rowButton("‹  " + level.label);
        previous.setAttribute("aria-label", tr("返回上一级", "Back"));
        previous.onclick = event => { if (event.isTrusted) back(); };
      }
      for (const row of level.rows) {
        if (row.separator) {
          const line = document.createElement("hr");
          line.style.cssText = "margin:4px 8px;opacity:.18;border-top:1px solid currentColor";
          dialog.append(line);
          continue;
        }
        if (typeof row.label !== "string" || !row.label) continue;
        const nested = Array.isArray(row.submenu) && row.submenu.length > 0;
        const button = rowButton(row.label);
        if (row.checked != null) {
          button.setAttribute("role", "menuitemcheckbox");
          button.setAttribute("aria-checked", String(row.checked));
          if (row.checked) button.prepend("✓");
        }
        if (nested || row.shortcut) {
          const hint = document.createElement("small");
          hint.textContent = nested ? "›" : row.shortcut!;
          hint.style.cssText = "opacity:.65;font-size:" + (nested ? "20px" : "12px");
          button.append(hint);
        }
        if (nested) button.setAttribute("aria-haspopup", "menu");
        if (!row.enabled || (!nested && !Number.isSafeInteger(row.index))) {
          button.disabled = true;
          button.style.opacity = ".45";
          continue;
        }
        const choose = (event: Event) => {
          if (!event.isTrusted || button.disabled || !dialog.open || !dialog.contains(button) ||
              active?.id !== id || document.hidden) return;
          if (!nested) return finish(row.index);
          level.focus = buttons().indexOf(button);
          levels.push({ label: row.label!, rows: row.submenu! });
          render();
        };
        button.onclick = choose;
        button.onkeydown = event => {
          if (event.key === "ArrowRight" && nested) {
            event.preventDefault();
            choose(event);
          }
        };
      }
      dialog.scrollTop = 0;
      position();
      (buttons()[level.focus ?? (levels.length > 1 ? 1 : 0)] ?? dialog).focus({ preventScroll: true });
      if (level.focus != null) buttons()[level.focus]?.scrollIntoView({ block: "nearest" });
    }
    try {
      dialog.id = "solnext-menu";
      dialog.setAttribute("role", "menu");
      dialog.tabIndex = -1;
      dialog.style.cssText = "pointer-events:auto;position:fixed;inset:auto;margin:0;width:300px;box-sizing:border-box;overflow:auto;overscroll-behavior:contain;padding:6px;border:0;border-radius:16px;color:var(--color-token-foreground,CanvasText);background:var(--color-token-dropdown-background,Canvas);box-shadow:0 8px 50px #0004";
      dialog.onclose = cancel;
      dialog.oncancel = event => { event.preventDefault(); back(); };
      dialog.onclick = event => { if (event.target === dialog) cancel(); };
      dialog.onkeydown = event => {
        event.stopPropagation();
        if (event.defaultPrevented) return;
        const items = buttons();
        const current = items.indexOf(document.activeElement as HTMLButtonElement);
        switch (event.key) {
          case "ArrowLeft": event.preventDefault(); back(); return;
          case "ArrowDown": event.preventDefault(); items[(current + 1) % items.length]?.focus(); return;
          case "ArrowUp": event.preventDefault(); items[(current + items.length - 1) % items.length]?.focus(); return;
          case "Home": event.preventDefault(); items[0]?.focus(); return;
          case "End": event.preventDefault(); items.at(-1)?.focus(); return;
        }
      };
      active = { id, cancel };
      window.addEventListener("pagehide", cancel, { signal });
      window.addEventListener("blur", cancel, { signal });
      window.addEventListener("resize", position, { signal });
      window.visualViewport?.addEventListener("resize", position, { signal });
      document.addEventListener("visibilitychange", () => { if (document.hidden) cancel(); }, { signal });
      document.body.append(dialog);
      dialog.showModal();
      render();
    } catch { cancel(); }
  });
}

// Desktop moved browser operations from renderer IPC to an app service.
// Leave persistence, annotations, tab ownership and unrecognized commands with
// the desktop host. Only the mobile WebView should perform a page navigation.
export function adaptMobileBrowser<T extends object>(
  services: T,
  handle: (event: Record<string, unknown>) => boolean,
): T {
  if (!sessionStorage.getItem("codex.mobile")) return services;
  const original = Reflect.get(services, "browserHost");
  // Desktop RPC stubs on Android are callable proxies.
  if (!original || (typeof original !== "object" && typeof original !== "function")) return services;
  const wrappers = new Map<PropertyKey, Function>();
  const browser = new Proxy(original, {
    get(target, key) {
      const method = Reflect.get(target, key);
      if ((key !== "syncPage" && key !== "runSidebarCommand") || typeof method !== "function")
        return method;
      if (!wrappers.has(key)) wrappers.set(key, (...args: unknown[]) => {
        const payload = args[0];
        if (payload && typeof payload === "object") {
          if (key === "syncPage") {
            handle({ type: "browser-sidebar-sync", payload });
          } else if (handle({ ...payload, type: "browser-sidebar-command" })) {
            // The renderer awaits navigate but uses a synchronous 'using'
            // binding for reload, back, forward and stop.
            return Object.assign(Promise.resolve(), { [Symbol.dispose]() {} });
          }
        }
        return Reflect.apply(method, target, args);
      });
      return wrappers.get(key);
    },
  });
  return new Proxy(services, {
    get: (target, key) => key === "browserHost" ? browser : Reflect.get(target, key),
  });
}
