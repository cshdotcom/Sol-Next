// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
export function createDownload({ url, size, name, sha256, onState }) {
  let worker, config, id = 0, action, last;
  const emit = state => {
    last = state;
    onState(state);
  };
  const unavailable = () => {
    worker?.terminate();
    worker = null;
    action = null;
    emit({ phase: "unsupported", loaded: 0, speed: 0, file: null, resumable: false,
      message: "此浏览器无法使用分片下载，请使用直接下载。" });
  };
  function request(next) {
    if (next === "start" && action === "start") return;
    if (next === "pause" && action !== "start") return;
    if (!worker) {
      if (!config) return;
      try {
        const instance = new Worker(new URL("./worker.js", import.meta.url), { type: "module" });
        worker = instance;
        instance.onmessage = ({ data }) => {
          if (worker !== instance || data.id !== id) return;
          const state = data.state;
          if (state.phase !== "running" && state.phase !== "verifying") {
            action = null;
            instance.terminate();
            worker = null;
          }
          emit(state);
        };
        instance.onerror = instance.onmessageerror = () => {
          if (worker === instance) unavailable();
        };
      } catch {
        unavailable();
        return;
      }
    }
    action = next;
    worker.postMessage({ id: ++id, action: next, config });
  }
  try {
    const target = new URL(url, location.href);
    if (!self.isSecureContext || target.origin !== location.origin || !/^https?:$/.test(target.protocol) ||
        target.username || target.password || target.hash || !Number.isSafeInteger(size) || size <= 0 ||
        size > 0xffffffff || typeof sha256 !== "string" || !/^[0-9a-f]{64}$/i.test(sha256) ||
        typeof name !== "string" || !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,180}\.apk$/i.test(name)) throw Error();
    config = { url: target.href, size, name, sha256: sha256.toLowerCase() };
  } catch {
    config = null;
  }
  // Always report the first state asynchronously, even on unsupported browsers.
  queueMicrotask(() => {
    if (!config) unavailable();
    else if (!id && !last) request("inspect");
  });
  return {
    start: () => request("start"),
    pause: () => request("pause"),
    clear: () => request("clear"),
  };
}
