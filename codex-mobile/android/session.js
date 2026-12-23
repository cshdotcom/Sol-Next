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
