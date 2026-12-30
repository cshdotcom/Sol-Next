(() => {
  const key = "codex.mobile";
  const params = new URLSearchParams(location.hash.slice(1));
  const token = params.get("session");
  if (token && /^[a-f0-9]{64}$/.test(token)) {
    sessionStorage.setItem(key, token);
    const theme = params.get("appearance");
    if (theme === "dark" || theme === "light") {
      sessionStorage.setItem("solnext.systemTheme", theme);
    }
    history.replaceState(null, "", location.pathname + location.search);
  }
  const nativeFetch = window.fetch.bind(window);
  window.fetch = (input, init) => {
    const url = new URL(input instanceof Request ? input.url : input, location.href);
    if (url.origin === location.origin && /^\/(__backend\/|@fs\/)/.test(url.pathname)) {
      const headers = new Headers(init?.headers ?? input.headers);
      headers.set("X-Sol-Session", sessionStorage.getItem(key) ?? "");
      return nativeFetch(input, { ...init, headers, redirect:"error" });
    }
    return nativeFetch(input,init);
  };
  // Chromium in Android 15 images lacks some newer standard library helpers.
  // Older system WebViews (including Chrome 124) throw while constructing
  // the browser's blank tab. Match the platform API: malformed URLs yield
  // null, including a relative URL with no base. Preserve newer implementations.
  URL.parse ??= function parse(input, base = undefined) {
    if (!arguments.length) throw new TypeError("URL.parse requires a URL");
    try { return new URL(input, base); } catch { return null; }
  };
  URL.canParse ??= function canParse(input, base = undefined) {
    if (!arguments.length) throw new TypeError("URL.canParse requires a URL");
    return URL.parse(input, base) !== null;
  };
  Promise.withResolvers ??= function() {
    let resolve, reject;
    const promise = new Promise((res, rej) => { resolve = res; reject = rej; });
    return {promise, resolve, reject};
  };
  // The desktop renderer registers turn subscriptions with `using`. WebView 124
  // needs the disposal symbol before any renderer module defines its resources.
  if (typeof globalThis.DisposableStack === "undefined") {
    if (Symbol.dispose === undefined) {
      Object.defineProperty(Symbol, "dispose", {value: Symbol.for("Symbol.dispose")});
    }
    const Suppressed = globalThis.SuppressedError ?? class SuppressedError extends Error {
      constructor(error, suppressed) {
        super();
        this.name = "SuppressedError";
        this.error = error;
        this.suppressed = suppressed;
      }
    };
    class DisposableStack {
      #entries = [];
      get disposed() { return this.#entries === null; }
      #open() {
        if (this.#entries === null) throw new ReferenceError("DisposableStack already disposed");
        return this.#entries;
      }
      use(value) {
        const entries = this.#open();
        if (value == null) return value;
        const dispose = value[Symbol.dispose];
        if ((typeof value !== "object" && typeof value !== "function") || typeof dispose !== "function") {
          throw new TypeError("Expected a disposable resource");
        }
        entries.push(() => Reflect.apply(dispose, value, []));
        return value;
      }
      adopt(value, dispose) {
        const entries = this.#open();
        if (typeof dispose !== "function") throw new TypeError("Expected a disposal callback");
        entries.push(() => dispose(value));
        return value;
      }
      defer(dispose) {
        const entries = this.#open();
        if (typeof dispose !== "function") throw new TypeError("Expected a disposal callback");
        entries.push(dispose);
      }
      move() {
        const next = new DisposableStack();
        next.#entries = this.#open();
        this.#entries = null;
        return next;
      }
      dispose() {
        const entries = this.#entries;
        if (entries === null) return;
        this.#entries = null;
        let failed = false, failure;
        while (entries.length) {
          const dispose = entries.pop();
          try { dispose(); } catch (error) {
            failure = failed ? new Suppressed(error, failure) : error;
            failed = true;
          }
        }
        if (failed) throw failure;
      }
    }
    Object.defineProperty(DisposableStack.prototype, Symbol.dispose,
      {value: DisposableStack.prototype.dispose, writable: true, configurable: true});
    Object.defineProperty(globalThis, "DisposableStack",
      {value: DisposableStack, writable: true, configurable: true});
  }
  if (!Set.prototype.union) {
    Set.prototype.union=function(other){return new Set([...this,...other])};
    Set.prototype.difference=function(other){return new Set([...this].filter(i=>!other.has(i)))};
    Set.prototype.intersection=function(other){return new Set([...this].filter(i=>other.has(i)))};
    Set.prototype.isSubsetOf=function(other){return [...this].every(i=>other.has(i))};
  }
})();

// UI translation templates only, before FormatJS inserts user content. The
// default and translated strings can be plain text or precompiled literal ASTs.
(() => {
  const names = /(?<![\w./@_-])(?:ChatGPT(?: Work)?|Codex)(?![\w/@_-]|\.[a-z])/gi;
  const label = (text,id) => {
    if(typeof text !== "string" || !/codex|chatgpt/i.test(text)) return text;
    if(/license|copyright|attribution|thirdPartyNotices/i.test(id)) return text;
    return text.replace(names, name => /^codex$/i.test(name) ? name : "Codex");
  };
  const cache = new WeakMap();
  globalThis.__mobileLabel = (value,id) => {
    // 49173 uses the same description for an unavailable config read, an
    // unmet policy and a disabled desktop rollout. It is not a geolocation
    // result. Do not change any eligibility checks or provider errors.
    if(id==="settings.browserPlugin.restrictedAvailabilityDescription"){
      const original=typeof value==="string"?value:
        (Array.isArray(value)&&value.length===1&&value[0]?.type===0?value[0].value:null);
      if(typeof original!=="string")return value;
      const lang=globalThis.document?.documentElement?.lang || "";
      const message=/^zh[-_](?:Hant|HK|TW|MO)/i.test(lang)
        ?"桌面瀏覽器自動化未啟用。可使用上方的內建瀏覽器。"
        :/^zh\b/i.test(lang)?"桌面浏览器自动化未启用。可使用上方的内置浏览器。"
        :/^en\b/i.test(lang) || original==="Disabled by your organization or unavailable in your region"
          ?"Desktop browser automation is unavailable. Use the built-in browser above to browse manually."
          :original;
      return message===original?value:typeof value==="string"?message:[{...value[0],value:message}];
    }
    if(!Array.isArray(value))return label(value,id);
    if(cache.has(value))return cache.get(value);
    let result=value;
    for(let i=0;i<value.length;i++) {
      const node=value[i];
      if(node?.type !== 0)continue;
      const text=label(node.value,id);
      if(text===node.value)continue;
      if(result===value)result=value.slice();
      result[i]={...node,value:text};
    }
    cache.set(value,result);
    return result;
  };
})();
