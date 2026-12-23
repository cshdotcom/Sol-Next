// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { SHA256 } from "./sha256.js";

const CHUNK = 2 * 1024 * 1024;
const FALLBACK = "此浏览器不支持本地分片存储，请使用直接下载。";
const BAD_RANGE = "服务器未返回准确的分片，请使用直接下载。";
const BUSY = "其他页面正在下载此文件，请先在该页面暂停。";
class Failure extends Error {}
const check = signal => {
  if (signal.aborted) throw new DOMException("Cancelled", "AbortError");
};
function sleep(ms, signal) {
  check(signal);
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", abort);
      resolve();
    }, ms);
    function abort() {
      clearTimeout(timer);
      reject(new DOMException("Cancelled", "AbortError"));
    }
    signal.addEventListener("abort", abort, { once: true });
  });
}

function transfer(handle, operation, view, at) {
  let pos = 0;
  while (pos < view.length) {
    const n = handle[operation](view.subarray(pos), { at: at + pos });
    if (!n) throw new Failure("浏览器无法读写缓存，请释放空间或使用直接下载。");
    pos += n;
  }
}

function retryAfter(value) {
  if (!value) return 0;
  const ms = /^\d+$/.test(value) ? Number(value) * 1000 : Date.parse(value) - Date.now();
  if (ms > 20000) throw new Failure("服务器繁忙，请稍后继续下载。");
  return ms > 0 ? ms : 0;
}

async function getPart(ctx, start, buffer) {
  const { config, controller: { signal } } = ctx;
  check(signal);
  const end = start + buffer.length - 1;
  const request = new AbortController();
  const abort = () => request.abort();
  signal.addEventListener("abort", abort, { once: true });
  let timer, count = 0;
  const reset = () => {
    clearTimeout(timer);
    timer = setTimeout(abort, 20000);
  };
  try {
    reset();
    const response = await fetch(config.url, {
      signal: request.signal, mode: "same-origin", credentials: "omit", redirect: "error",
      cache: "no-store", headers: { Range: "bytes=" + start + "-" + end },
    });
    const status = response.status;
    if (status === 408 || status === 429 || status >= 500) {
      const wait = retryAfter(response.headers.get("Retry-After"));
      if (wait || status === 429 || status === 503) {
        ctx.nextRequest = Math.max(ctx.nextRequest, performance.now() + Math.max(wait, 1200));
      }
      throw Error("Retry");
    }
    const length = response.headers.get("Content-Length");
    const encoding = response.headers.get("Content-Encoding");
    if (status !== 206 || !response.body ||
        response.headers.get("Content-Range") !== "bytes " + start + "-" + end + "/" + config.size ||
        (length !== null && length !== String(buffer.length)) ||
        (encoding && encoding.toLowerCase() !== "identity")) {
      throw new Failure(status === 404 ? "暂时找不到安装包，请使用直接下载。" : BAD_RANGE);
    }
    const reader = response.body.getReader();
    for (;;) {
      reset();
      const { value, done } = await reader.read();
      check(signal);
      if (done) break;
      if (count + value.byteLength > buffer.length) throw new Failure(BAD_RANGE);
      buffer.set(value, count);
      count += value.byteLength;
      ctx.received += value.byteLength;
      ctx.partial += value.byteLength;
    }
    if (count !== buffer.length) throw Error("Truncated range");
  } finally {
    clearTimeout(timer);
    signal.removeEventListener("abort", abort);
    abort();
    ctx.partial -= count;
  }
}

async function download(ctx, data, ledger, queue) {
  const { config, controller, report } = ctx;
  const { signal } = controller;
  let next = 0, failure;
  let last = performance.now(), previous = 0, rate = 0, lastData = last;
  const meter = setInterval(() => {
    const now = performance.now();
    const delta = ctx.received - previous;
    if (delta) lastData = now;
    const sample = delta * 1000 / Math.max(1, now - last);
    rate = now - lastData > 1600 ? 0 : rate ? rate * 0.65 + sample * 0.35 : sample;
    previous = ctx.received;
    last = now;
    report("running", ctx.loaded + ctx.partial, Math.round(rate),
      ctx.nextRequest > now ? "服务器繁忙，稍后自动继续。" : "");
  }, 250);
  async function lane(once) {
    const scratch = new Uint8Array(CHUNK);
    while (next < queue.length) {
      check(signal);
      const index = queue[next++];
      const start = index * CHUNK;
      const part = scratch.subarray(0, Math.min(CHUNK, config.size - start));
      for (let attempt = 0; ; attempt++) {
        while (ctx.nextRequest > performance.now()) await sleep(ctx.nextRequest - performance.now(), signal);
        try {
          await getPart(ctx, start, part);
          break;
        } catch (error) {
          check(signal);
          if (error instanceof Failure) throw error;
          if (attempt >= 3) throw new Failure("连接中断，已保留完整分片。可继续下载或使用直接下载。");
          await sleep(450 * 2 ** attempt + Math.random() * 300, signal);
        }
      }
      check(signal);
      // A completion byte must never become durable before its payload.
      transfer(data, "write", part, start);
      data.flush();
      transfer(ledger, "write", Uint8Array.of(1), index);
      ledger.flush();
      ctx.loaded += part.length;
      if (once) return;
    }
  }
  try {
    // Probe the actual first missing range before opening parallel requests.
    await lane(true);
    const low = navigator.connection?.saveData || navigator.deviceMemory <= 4;
    const count = low ? 4 : Math.min(8, Math.max(4, navigator.hardwareConcurrency || 6));
    await Promise.all(Array.from({ length: Math.min(count, queue.length - next) }, async () => {
      try { await lane(false); }
      catch (err) {
        if (!failure) failure = err;
        controller.abort();
      }
    }));
    if (failure) throw failure;
  } finally {
    clearInterval(meter);
  }
}

async function verify(ctx, data) {
  const { config, controller: { signal }, report } = ctx;
  if (data.getSize() !== config.size) return false;
  const hash = new SHA256(), buffer = new Uint8Array(1024 * 1024);
  report("verifying", config.size, 0, "正在校验安装包。");
  let tick = performance.now();
  for (let at = 0; at < config.size; at += buffer.length) {
    check(signal);
    const part = buffer.subarray(0, Math.min(config.size - at, buffer.length));
    transfer(data, "read", part, at);
    hash.update(part);
    if (performance.now() - tick >= 120) {
      const percent = Math.floor((at + part.length) * 100 / config.size);
      report("verifying", config.size, 0, "正在校验安装包 " + percent + "%");
      await sleep(0, signal);
      tick = performance.now();
    }
  }
  return hash.hex() === config.sha256;
}

async function run(ctx, key) {
  const { action, config, controller: { signal } } = ctx;
  const root = await navigator.storage.getDirectory();
  check(signal);
  if (action === "clear") {
    try { await root.removeEntry(key, { recursive: true }); }
    catch (e) { if (e.name !== "NotFoundError") throw e; }
    return { phase: "idle", message: "本地下载缓存已清除。" };
  }
  const create = action === "start";
  const initial = { phase: action === "pause" ? "paused" : "idle" };
  let handle, data, ledger;
  try {
    const dir = await root.getDirectoryHandle(key, { create });
    handle = await dir.getFileHandle(config.name, { create });
    const marks = await dir.getFileHandle(config.name + ".parts", { create });
    check(signal);
    data = await handle.createSyncAccessHandle();
    ledger = await marks.createSyncAccessHandle();
    const n = Math.ceil(config.size / CHUNK);
    const flags = new Uint8Array(n), queue = [];
    const length = data.getSize(), count = ledger.getSize();
    if (count && count <= n && length <= config.size) transfer(ledger, "read", flags.subarray(0, count), 0);
    for (let i = 0; i < n; i++) {
      const end = Math.min(config.size, (i + 1) * CHUNK);
      if (flags[i] === 1 && end <= length) ctx.loaded += end - i * CHUNK;
      else { flags[i] = 0; queue.push(i); }
    }
    if (!create) return initial;
    check(signal);
    if (queue.length) {
      if (length > config.size) data.truncate(0);
      ledger.truncate(n);
      transfer(ledger, "write", flags, 0);
      ledger.flush();
      ctx.report("running", ctx.loaded);
      await download(ctx, data, ledger, queue);
    }
    check(signal);
    if (!await verify(ctx, data)) {
      ctx.loaded = 0;
      ledger.truncate(0);
      ledger.flush();
      data.truncate(0);
      throw new Failure("安装包校验失败，损坏的缓存已清除。请重新下载。");
    }
  } catch (error) {
    if (!create && error.name === "NotFoundError") return initial;
    throw error;
  } finally {
    try { data?.close(); } finally { ledger?.close(); }
  }
  check(signal);
  const file = await handle.getFile();
  if (file.size !== config.size) throw new Failure("缓存已更改，请重新下载。");
  return { phase: "ready", file };
}

let latest = 0, active, chain = Promise.resolve();
self.onmessage = ({ data: { id, action, config } }) => {
  latest = id;
  if (active?.action !== "clear") active?.controller.abort();
  // Finish releasing the previous OPFS handles before processing a restart.
  // A clear already requested is always ordered before a subsequent start.
  chain = chain.then(async () => {
    if (id !== latest && action !== "clear") return;
    const ctx = active = {
      action, config, controller: new AbortController(),
      loaded: 0, received: 0, partial: 0, nextRequest: 0,
      report(phase, loaded = 0, speed = 0, message = "", file = null) {
        if (id === latest) self.postMessage({ id, state: { phase, loaded, speed, file, message,
          resumable: ctx.loaded > 0 && phase !== "ready" } });
      },
    };
    try {
      if (!navigator.locks?.request || !navigator.storage?.getDirectory ||
          typeof self.FileSystemFileHandle?.prototype?.createSyncAccessHandle !== "function") {
        return ctx.report("unsupported", 0, 0, FALLBACK);
      }
      const key = "solnext-apk-v1-" + config.sha256 + "-" + config.size;
      const result = await navigator.locks.request(key, { ifAvailable: true }, lock => {
        if (!lock) throw new Failure(BUSY);
        return run(ctx, key);
      });
      ctx.report(result.phase, ctx.loaded, 0, result.message, result.file);
    } catch (error) {
      if (id !== latest) return;
      if (error instanceof Failure) ctx.report("error", ctx.loaded, 0, error.message);
      else if (error.name === "QuotaExceededError") ctx.report("error", ctx.loaded, 0, "本地空间不足，请释放空间或使用直接下载。");
      else if (error.name === "NoModificationAllowedError") ctx.report("error", ctx.loaded, 0, BUSY);
      else ctx.report("unsupported", ctx.loaded, 0, FALLBACK);
    } finally {
      if (active === ctx) active = null;
    }
  });
};
