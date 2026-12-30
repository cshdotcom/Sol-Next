import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { randomUUID } from "node:crypto";
import { EventEmitter } from "node:events";
import { createRequire } from "node:module";
import { inspect } from "node:util";
import { NetRequest } from "./net-request";
import { mobileDirectory } from "../mobile-directories";
import { reservePickerUpload } from "../mobile-transport";
import { mobileConfig } from "../mobile-config";
import { createMobileProject } from "../mobile-worktrees";

type StubFunction = (...args: unknown[]) => unknown;
type StubListener = (...args: unknown[]) => void;
type StubMessagePort = {
  addListener?: (event: string, listener: StubListener) => unknown;
  close: () => void;
  off?: (event: string, listener: StubListener) => unknown;
  on: (event: string, listener: StubListener) => unknown;
  once?: (event: string, listener: StubListener) => unknown;
  postMessage: (message: unknown, transfer?: StubMessagePort[]) => void;
  removeListener?: (event: string, listener: StubListener) => unknown;
  start: () => void;
};
type StubWebContents = {
  id: number;
  mainFrame: {
    url: string;
  };
  getURL: () => string;
  isDestroyed: () => boolean;
  off: (event: string, listener: StubListener) => unknown;
  on: (event: string, listener: StubListener) => unknown;
  once: (event: string, listener: StubListener) => unknown;
  postMessage: (
    channel: string,
    message: unknown,
    transfer?: StubMessagePort[],
  ) => void;
  removeListener: (event: string, listener: StubListener) => unknown;
  send: (channel: string, ...args: unknown[]) => void;
};
type IpcMainEvent = {
  returnValue: unknown;
  processId: number;
  frameId: number;
  sender: StubWebContents;
  senderFrame: {
    url: string;
  };
  ports: StubMessagePort[];
  reply: (channel: string, ...args: unknown[]) => void;
};

type IpcMainBridgeState = {
  sendToRenderer?: (
    webContentsId: number,
    message:
      | {
          type: "ipc-main-event";
          channel: string;
          args: unknown[];
        }
      | {
          type: "ipc-main-post-message";
          channel: string;
          message: unknown;
          portIds: string[];
        },
  ) => void;
  postMessageToRenderer?: (
    webContentsId: number,
    channel: string,
    message: unknown,
    ports: StubMessagePort[],
  ) => void;
  handleRendererInvoke?: (
    channel: string,
    args: unknown[],
    windowId: number,
  ) => Promise<unknown>;
  handleRendererPostMessage?: (
    channel: string,
    message: unknown,
    ports: StubMessagePort[],
    windowId: number,
  ) => void;
  handleRendererSend?: (
    channel: string,
    args: unknown[],
    windowId: number,
  ) => void;
  getAvatarOverlayWindow?: () => {
    id: number;
    webContents: { id: number };
    destroy: () => void;
  } | null;
  markAvatarOverlayReady?: (windowId: number) => void;
};

function getIpcMainBridgeState(): IpcMainBridgeState {
  const globals = globalThis as typeof globalThis & {
    __codexElectronIpcBridge?: IpcMainBridgeState;
  };
  if (!globals.__codexElectronIpcBridge) {
    globals.__codexElectronIpcBridge = {};
  }
  return globals.__codexElectronIpcBridge;
}

const debugShim = process.env.CODEX_WEB_DEBUG_SHIM === "1";

function log(method: string, args: unknown[]): void {
  if (!debugShim) return;
  const details = inspect(args, {
    depth: 2,
    maxArrayLength: 10,
    maxStringLength: 200,
    breakLength: Infinity,
    compact: true,
  }).replaceAll("\n", " ");
  console.log(`[electron-main-stub] ${method} ${details}`.slice(0, 2000));
}

function createDeepStub(pathLabel: string): StubFunction {
  const fn: StubFunction = (...args: unknown[]) => {
    log(`${pathLabel}()`, args);
    return undefined;
  };

  return new Proxy(fn, {
    apply(_target, _thisArg, argArray) {
      log(`${pathLabel}()`, argArray);
      return undefined;
    },
    construct(_target, argArray) {
      log(`new ${pathLabel}()`, argArray);
      return {};
    },
    get(_target, prop) {
      if (prop === "then") {
        return undefined;
      }

      if (prop === "bind") {
        return () => createDeepStub(pathLabel);
      }

      if (prop === Symbol.toPrimitive) {
        return () => pathLabel;
      }

      return createDeepStub(`${pathLabel}.${String(prop)}`);
    },
  });
}

function createEmitterStub(label: string): {
  addListener: (event: string, listener: StubListener) => unknown;
  emit: (event: string, ...args: unknown[]) => boolean;
  off: (event: string, listener: StubListener) => unknown;
  on: (event: string, listener: StubListener) => unknown;
  once: (event: string, listener: StubListener) => unknown;
  removeListener: (event: string, listener: StubListener) => unknown;
} {
  const listeners = new Map<string, Set<StubListener>>();

  const api = {
    on(event: string, listener: StubListener): unknown {
      log(`${label}.on`, [event, listener]);
      const eventListeners = listeners.get(event) ?? new Set<StubListener>();
      eventListeners.add(listener);
      listeners.set(event, eventListeners);
      return api;
    },
    once(event: string, listener: StubListener): unknown {
      log(`${label}.once`, [event, listener]);
      const wrapped: StubListener = (...args: unknown[]) => {
        api.removeListener(event, wrapped);
        listener(...args);
      };
      return api.on(event, wrapped);
    },
    addListener(event: string, listener: StubListener): unknown {
      log(`${label}.addListener`, [event, listener]);
      return api.on(event, listener);
    },
    removeListener(event: string, listener: StubListener): unknown {
      log(`${label}.removeListener`, [event, listener]);
      listeners.get(event)?.delete(listener);
      return api;
    },
    off(event: string, listener: StubListener): unknown {
      log(`${label}.off`, [event, listener]);
      return api.removeListener(event, listener);
    },
    emit(event: string, ...args: unknown[]): boolean {
      log(`${label}.emit`, [event, ...args]);
      for (const listener of listeners.get(event) ?? []) {
        listener(...args);
      }
      return true;
    },
  };

  return api;
}

type PortQueueItem =
  | { kind: "message"; event: { data: unknown; ports: StubMessagePort[] } }
  | { kind: "close" };

class InProcessMessagePort implements StubMessagePort {
  peer: InProcessMessagePort | null = null;
  private readonly listeners = new Map<string, Set<StubListener>>();
  private readonly queue: PortQueueItem[] = [];
  private closed = false;
  private flushScheduled = false;

  on(event: string, listener: StubListener): this {
    const set = this.listeners.get(event) ?? new Set<StubListener>();
    set.add(listener);
    this.listeners.set(event, set);
    if (event === "message" && this.queue.length > 0) {
      this.scheduleFlush();
    }
    return this;
  }

  addListener(event: string, listener: StubListener): this {
    return this.on(event, listener);
  }

  once(event: string, listener: StubListener): this {
    const wrapped: StubListener = (...args: unknown[]) => {
      this.off(event, wrapped);
      listener(...args);
    };
    return this.on(event, wrapped);
  }

  off(event: string, listener: StubListener): this {
    this.listeners.get(event)?.delete(listener);
    return this;
  }

  removeListener(event: string, listener: StubListener): this {
    return this.off(event, listener);
  }

  postMessage(data: unknown, transfer?: StubMessagePort[]): void {
    if (this.closed || !this.peer || this.peer.closed) {
      return;
    }
    const ports = Array.isArray(transfer) ? [...transfer] : [];
    this.peer.enqueue({ kind: "message", event: { data, ports } });
  }

  start(): void {
    if (this.queue.length > 0) {
      this.scheduleFlush();
    }
  }

  close(): void {
    if (this.closed) {
      return;
    }
    this.closed = true;
    this.queue.length = 0;
    const peer = this.peer;
    this.peer = null;
    this.emitEvent("close");
    if (peer) {
      peer.peer = null;
      peer.enqueue({ kind: "close" });
    }
  }

  private enqueue(item: PortQueueItem): void {
    if (this.closed) {
      return;
    }
    this.queue.push(item);
    this.scheduleFlush();
  }

  private scheduleFlush(): void {
    if (this.flushScheduled) {
      return;
    }
    this.flushScheduled = true;
    queueMicrotask(() => {
      this.flushScheduled = false;
      this.drain();
    });
  }

  private drain(): void {
    while (this.queue.length > 0) {
      const head = this.queue[0]!;
      if (head.kind === "close") {
        this.queue.shift();
        if (!this.closed) {
          this.closed = true;
          this.peer = null;
          this.emitEvent("close");
        }
        return;
      }
      if (this.closed) {
        this.queue.length = 0;
        return;
      }
      const messageListeners = this.listeners.get("message");
      if (!messageListeners || messageListeners.size === 0) {
        return;
      }
      this.queue.shift();
      for (const listener of [...messageListeners]) {
        listener(head.event);
      }
    }
  }

  private emitEvent(event: string, ...args: unknown[]): void {
    const set = this.listeners.get(event);
    if (!set || set.size === 0) {
      return;
    }
    for (const listener of [...set]) {
      listener(...args);
    }
  }
}

// Android creates primary Electron windows with show:false. A live inbound
// IPC event, not an Electron window decoration, establishes a connected view.
const mobileViews = new WeakSet<BrowserWindow>();
function createIpcMainEvent(
  windowId: number,
  ports: StubMessagePort[] = [],
): IpcMainEvent {
  const window = BrowserWindow.fromId(windowId);
  if (!window || window.isDestroyed()) {
    throw new Error(
      `[electron-main-stub] Renderer window ${windowId} is closed`,
    );
  }
  const sender = window.webContents as unknown as StubWebContents;
  if (process.env.SOL_MOBILE === "1" && !window.isAvatarOverlay) {
    const firstAttach = !mobileViews.has(window);
    mobileViews.add(window);
    if (firstAttach) {
      BrowserWindow.reattachAvatarOverlayIfUnowned(window);
    }
  }
  return {
    returnValue: undefined,
    processId: windowId,
    frameId: 1,
    sender,
    senderFrame: sender.mainFrame,
    ports,
    reply: (channel: string, ...args: unknown[]): void => {
      sender.send(channel, ...args);
    },
  };
}

function createIpcMainStub(): {
  handle: (
    channel: string,
    handler: (event: unknown, ...args: unknown[]) => unknown,
  ) => void;
  off: (event: string, listener: StubListener) => unknown;
  on: (event: string, listener: StubListener) => unknown;
  removeHandler: (channel: string) => void;
} {
  const emitter = createEmitterStub("ipcMain");
  const handlers = new Map<
    string,
    (event: unknown, ...args: unknown[]) => unknown
  >();
  const bridgeState = getIpcMainBridgeState();

  const pendingPostMessages = new Map<
    string,
    Array<{ message: unknown; ports: StubMessagePort[]; windowId: number }>
  >();
  const registeredPostMessageChannels = new Set<string>();

  bridgeState.handleRendererPostMessage = (
    channel: string,
    message: unknown,
    ports: StubMessagePort[],
    windowId: number,
  ): void => {
    if (registeredPostMessageChannels.has(channel)) {
      emitter.emit(channel, createIpcMainEvent(windowId, ports), message);
      return;
    }
    const pending = pendingPostMessages.get(channel) ?? [];
    pending.push({ message, ports, windowId });
    pendingPostMessages.set(channel, pending);
  };

  bridgeState.handleRendererInvoke = async (
    channel: string,
    args: unknown[],
    windowId: number,
  ): Promise<unknown> => {
    const handler = handlers.get(channel);
    if (!handler) {
      throw new Error(`[electron-main-stub] No ipcMain.handle for ${channel}`);
    }
    const event = createIpcMainEvent(windowId);
    return await Promise.resolve(handler(event, ...args));
  };

  bridgeState.handleRendererSend = (
    channel: string,
    args: unknown[],
    windowId: number,
  ): void => {
    const event = createIpcMainEvent(windowId);
    emitter.emit(channel, event, ...args);
  };

  return {
    on(channel: string, listener: StubListener): unknown {
      const result = emitter.on(channel, listener);
      registeredPostMessageChannels.add(channel);
      const pending = pendingPostMessages.get(channel);
      if (pending) {
        pendingPostMessages.delete(channel);
        for (const { message, ports, windowId } of pending) {
          if (!BrowserWindow.fromId(windowId)) continue;
          emitter.emit(channel, createIpcMainEvent(windowId, ports), message);
        }
      }
      return result;
    },
    off: emitter.off,
    handle(
      channel: string,
      handler: (event: unknown, ...args: unknown[]) => unknown,
    ): void {
      log("ipcMain.handle", [channel, handler]);
      handlers.set(channel, handler);
    },
    removeHandler(channel: string): void {
      log("ipcMain.removeHandler", [channel]);
      handlers.delete(channel);
    },
  };
}

let appReady = false;
const commandLineSwitches = new Map<string, string>();
const commandLineArguments: string[] = [];

const BCP47_LOCALE_PATTERN = /^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8}){0,3}$/;
const LATAM_ES_REGIONS = new Set([
  "419", "ar", "bo", "cl", "co", "cr", "cu", "do", "ec", "sv",
  "gt", "hn", "mx", "ni", "pa", "py", "pe", "pr", "uy", "ve",
]);
const EURO_PT_REGIONS = new Set([
  "pt", "ao", "ch", "cv", "fr", "gq", "gw", "lu", "mo", "mz", "st", "tl",
]);
const SUPPORTED_BASE_LOCALES: Record<string, string> = {
  am: "am", ar: "ar", bg: "bg-BG", bn: "bn-BD", bs: "bs-BA", ca: "ca-ES",
  cs: "cs-CZ", da: "da-DK", de: "de-DE", el: "el-GR", en: "en-US", et: "et-EE",
  fa: "fa", fi: "fi-FI", gu: "gu-IN", he: "he", hr: "hr-HR", hu: "hu-HU",
  hy: "hy-AM", id: "id-ID", is: "is-IS", it: "it-IT", ja: "ja-JP", ka: "ka-GE",
  kk: "kk", kn: "kn-IN", ko: "ko-KR", lt: "lt", lv: "lv-LV", mk: "mk-MK",
  ml: "ml", mn: "mn", mr: "mr-IN", ms: "ms-MY", my: "my-MM", nb: "nb-NO",
  nl: "nl-NL", pa: "pa", pl: "pl-PL", ro: "ro-RO", ru: "ru-RU", sk: "sk-SK",
  sl: "sl-SI", so: "so-SO", sq: "sq-AL", sr: "sr-RS", sv: "sv-SE", sw: "sw-TZ",
  ta: "ta-IN", te: "te-IN", th: "th-TH", tl: "tl", tr: "tr-TR", uk: "uk-UA",
  ur: "ur", vi: "vi-VN",
};

let liveSystemLocale: string | null = null;
let livePreferredLanguages: string[] | null = null;
let systemLocaleRevision = 1;

function sanitizeLocaleTag(raw: unknown): string | null {
  if (typeof raw !== "string") return null;
  const clean = raw.trim().replaceAll("_", "-");
  return clean && BCP47_LOCALE_PATTERN.test(clean) ? clean : null;
}

function resolveSupportedLocaleTag(raw: string | null | undefined): string | null {
  const clean = sanitizeLocaleTag(raw);
  if (!clean) return null;
  const parts = clean.toLowerCase().split("-").filter(Boolean);
  if (!parts.length) return null;

  let lang = parts[0]!;
  if (lang === "in") lang = "id";
  else if (lang === "iw") lang = "he";
  else if (lang === "no" || lang === "nn") lang = "nb";
  else if (lang === "fil") lang = "tl";

  let idx = 1;
  let script = "";
  if (idx < parts.length && /^[a-z]{4}$/.test(parts[idx]!)) {
    script = parts[idx]!;
    idx++;
  }
  let region = "";
  if (idx < parts.length && /^([a-z]{2}|\d{3})$/.test(parts[idx]!)) {
    region = parts[idx]!;
  }

  if (lang === "zh") {
    if (script === "hans") return "zh-CN";
    if (script === "hant") return region === "hk" || region === "mo" ? "zh-HK" : "zh-TW";
    if (region === "hk" || region === "mo") return "zh-HK";
    if (region === "tw") return "zh-TW";
    return "zh-CN";
  }
  if (lang === "hi") {
    return script === "latn" ? "hi-Latn" : "hi-IN";
  }
  if (lang === "es") {
    return LATAM_ES_REGIONS.has(region) ? "es-419" : "es-ES";
  }
  if (lang === "fr") {
    return region === "ca" ? "fr-CA" : "fr-FR";
  }
  if (lang === "pt") {
    return EURO_PT_REGIONS.has(region) ? "pt-PT" : "pt-BR";
  }
  return SUPPORTED_BASE_LOCALES[lang] ?? null;
}

function parsePreferredLocales(raw: string | undefined): string[] {
  if (!raw) return [];
  const out: string[] = [];
  for (const part of raw.split(",")) {
    const tag = sanitizeLocaleTag(part);
    if (tag && !out.includes(tag)) out.push(tag);
  }
  return out;
}

function preferredSystemLocaleList(): string[] {
  if (livePreferredLanguages && livePreferredLanguages.length > 0) {
    return [...livePreferredLanguages];
  }
  const fromEnv = parsePreferredLocales(process.env.CODEX_WEB_PREFERRED_LANGUAGES);
  const envPrimary = sanitizeLocaleTag(process.env.CODEX_WEB_LOCALE);
  if (fromEnv.length > 0) {
    if (envPrimary && !fromEnv.includes(envPrimary)) {
      return [envPrimary, ...fromEnv];
    }
    return fromEnv;
  }
  return [liveSystemLocale || envPrimary || "en-US"];
}

function resolvedSystemLocale(): string {
  const candidates: string[] = [];
  if (liveSystemLocale) candidates.push(liveSystemLocale);
  for (const tag of preferredSystemLocaleList()) {
    if (!candidates.includes(tag)) candidates.push(tag);
  }
  const envPrimary = sanitizeLocaleTag(process.env.CODEX_WEB_LOCALE);
  if (envPrimary && !candidates.includes(envPrimary)) candidates.push(envPrimary);
  for (const candidate of candidates) {
    const supported = resolveSupportedLocaleTag(candidate);
    if (supported) return supported;
  }
  return "en-US";
}

(globalThis as Record<string, unknown>).__codexMobileSetSystemLocale = (
  locale: unknown,
  preferred?: unknown,
): boolean => {
  const clean = sanitizeLocaleTag(locale);
  const list = Array.isArray(preferred)
    ? preferred
        .map((item) => sanitizeLocaleTag(item))
        .filter((item): item is string => item !== null)
    : [];
  const primary = clean ?? list[0] ?? null;
  if (!primary) return false;
  const nextPreferred = list.length > 0 ? list : [primary];
  const changed =
    liveSystemLocale !== primary ||
    !livePreferredLanguages ||
    livePreferredLanguages.length !== nextPreferred.length ||
    livePreferredLanguages.some((v, i) => v !== nextPreferred[i]);
  liveSystemLocale = primary;
  livePreferredLanguages = nextPreferred;
  if (changed) systemLocaleRevision++;
  return true;
};

(globalThis as Record<string, unknown>).__codexMobileGetSystemLocale = (): {
  effective: string;
  preferred: string[];
  revision: number;
} => ({
  effective: resolvedSystemLocale(),
  preferred: preferredSystemLocaleList(),
  revision: systemLocaleRevision,
});

const appBase = {
  ...createEmitterStub("app"),
  name: "Codex",
  isPackaged: false,
  dock: undefined,
  getName(): string {
    log("app.getName", []);
    return "Codex";
  },
  getVersion(): string {
    return globalThis.__CODEX_SHIM_VALUES__.version;
  },
  getLocale(): string {
    log("app.getLocale", []);
    return resolvedSystemLocale();
  },
  getSystemLocale(): string {
    log("app.getSystemLocale", []);
    return resolvedSystemLocale();
  },
  getPreferredSystemLanguages(): string[] {
    log("app.getPreferredSystemLanguages", []);
    return preferredSystemLocaleList();
  },
  getPath(name: string): string {
    log("app.getPath", [name]);
    if (process.env.SOL_MOBILE === "1" && process.env.CODEX_WEB_USER_DATA) {
      if (name === "appData") return process.env.XDG_CONFIG_HOME || process.env.CODEX_WEB_USER_DATA;
      if (name === "crashDumps") return path.join(process.env.CODEX_WEB_USER_DATA, "Crashpad");
    }
    if (process.env.CODEX_WEB_USER_DATA && ["userData", "sessionData", "logs"].includes(name)) return process.env.CODEX_WEB_USER_DATA;
    if (name === "home") return process.env.HOME || process.cwd();
    if (["documents", "downloads"].includes(name)) return process.env.CODEX_WEB_WORKSPACE || process.cwd();
    return process.cwd();
  },
  getAppMetrics(): unknown[] {
    log("app.getAppMetrics", []);
    if (process.env.SOL_MOBILE !== "1") return [];
    // Only the app-host process belongs to Bun. The WebView process lives
    // outside this host and its memory and GPU data are unavailable here.
    const cpu = process.cpuUsage();
    return [{
      pid: process.pid, type: "Browser",
      cpu: { cumulativeCPUUsage: (cpu.user + cpu.system) / 1_000_000 },
      memory: {
        workingSetSize: Math.ceil(process.memoryUsage().rss / 1024),
        peakWorkingSetSize: process.resourceUsage().maxRSS,
      },
    }];
  },
  getGPUFeatureStatus(): Record<string, string> {
    return {};
  },
  isRuntimeFeatureEnabled(_feature: string): boolean {
    return false;
  },
  getAppPath(): string {
    log("app.getAppPath", []);
    return path.resolve(__dirname, "../../../scratch/asar");
  },
  async getGPUInfo(infoLevel: string): Promise<{ gpuDevice: unknown[] }> {
    log("app.getGPUInfo", [infoLevel]);
    return { gpuDevice: [] };
  },
  setName(name: string): void {
    log("app.setName", [name]);
  },
  setPath(name: string, value: string): void {
    log("app.setPath", [name, value]);
  },
  setAppUserModelId(value: string): void {
    log("app.setAppUserModelId", [value]);
  },
  requestSingleInstanceLock(): boolean {
    log("app.requestSingleInstanceLock", []);
    return true;
  },
  isReady(): boolean {
    log("app.isReady", []);
    return appReady;
  },
  whenReady(): Promise<void> {
    log("app.whenReady", []);
    appReady = true;
    return Promise.resolve();
  },
  commandLine: {
    appendSwitch(name: string, value?: string): void {
      log("app.commandLine.appendSwitch", [name, value]);
      commandLineSwitches.set(name, value ?? "");
    },
    appendArgument(value: string): void {
      log("app.commandLine.appendArgument", [value]);
      commandLineArguments.push(value);
    },
    getSwitchValue(name: string): string {
      log("app.commandLine.getSwitchValue", [name]);
      return commandLineSwitches.get(name) ?? "";
    },
    hasSwitch(name: string): boolean {
      log("app.commandLine.hasSwitch", [name]);
      return commandLineSwitches.has(name);
    },
    removeSwitch(name: string): void {
      log("app.commandLine.removeSwitch", [name]);
      commandLineSwitches.delete(name);
    },
  },
  on(event: string, listener: (...args: unknown[]) => void): unknown {
    log("app.on", [event, listener]);
    return app;
  },
  once(event: string, listener: (...args: unknown[]) => void): unknown {
    log("app.once", [event, listener]);
    return app;
  },
  quit(): void {
    log("app.quit", []);
  },
  exit(code?: number): void {
    log("app.exit", [code]);
  },
};

const app = new Proxy(appBase as Record<string, unknown>, {
  get(target, prop) {
    if (prop in target) {
      return target[prop as keyof typeof target];
    }

    return createDeepStub(`app.${String(prop)}`);
  },
}) as typeof appBase;

class BrowserWindow {
  static isInputShapeSupported(): boolean {
    return false;
  }

  static isSystemBackdropSupported(): boolean {
    return false;
  }

  static fromId(id: number): BrowserWindow | null {
    return (
      BrowserWindow.getAllWindows().find((window) => window.id === id) ?? null
    );
  }

  static nextId = 1;
  static allWindows: BrowserWindow[] = [];
  static focusedWindow: BrowserWindow | null = null;
  static avatarOverlayWindow: BrowserWindow | null = null;
  static avatarOverlayOwnerView: BrowserWindow | null = null;
  id: number;
  isAvatarOverlay = false;
  private readonly previousFocusId = BrowserWindow.focusedWindow?.id;
  private destroyed = false;
  private visible = true;
  private ignoreMouseEvents = false;
  private forwardMouseEvents = false;
  private title = "Codex";
  private bounds = { x: 0, y: 0, width: 1280, height: 820 };
  webContents: Record<string, unknown>;
  private readonly emitter: ReturnType<typeof createEmitterStub>;

  private static isAvatarOverlayUrl(url: string): boolean {
    const lower = url.toLowerCase();
    return lower.includes("/avatar-overlay") || lower.includes("%2favatar-overlay");
  }

  static reattachAvatarOverlayIfUnowned(view: BrowserWindow): void {
    if (process.env.SOL_MOBILE !== "1" || view.destroyed || view.isAvatarOverlay) return;
    const overlay = BrowserWindow.avatarOverlayWindow;
    if (!overlay || overlay.destroyed) return;
    const current = BrowserWindow.avatarOverlayOwnerView;
    if (current && !current.destroyed && mobileViews.has(current)) return;
    BrowserWindow.avatarOverlayOwnerView = view;
    try {
      (view.webContents as unknown as StubWebContents).send("solnext:avatar-overlay", {
        action: overlay.visible ? "show" : "mount",
        windowId: overlay.id,
        bounds: overlay.getBounds(),
        ignore: overlay.ignoreMouseEvents,
        forward: overlay.forwardMouseEvents,
      });
    } catch {}
  }

  private static resolveAvatarOverlayOwner(): BrowserWindow | null {
    const current = BrowserWindow.avatarOverlayOwnerView;
    if (current && !current.destroyed && !current.isAvatarOverlay && mobileViews.has(current)) {
      return current;
    }
    const focused = BrowserWindow.focusedWindow;
    const next = (focused && !focused.destroyed && !focused.isAvatarOverlay && mobileViews.has(focused))
      ? focused
      : [...BrowserWindow.getAllWindows()].reverse().find((w) => !w.destroyed && !w.isAvatarOverlay && mobileViews.has(w)) ?? null;
    if (current && current !== next && !current.destroyed) {
      try {
        (current.webContents as unknown as StubWebContents).send("solnext:avatar-overlay", { action: "close" });
      } catch {}
    }
    BrowserWindow.avatarOverlayOwnerView = next;
    return next;
  }

  private static notifyAvatarOverlay(payload: Record<string, unknown>): void {
    if (process.env.SOL_MOBILE !== "1") return;
    if (payload.action === "close") {
      const owner = BrowserWindow.avatarOverlayOwnerView;
      BrowserWindow.avatarOverlayOwnerView = null;
      if (owner && !owner.destroyed) {
        try {
          (owner.webContents as unknown as StubWebContents).send("solnext:avatar-overlay", payload);
        } catch {}
      }
      return;
    }
    const owner = BrowserWindow.resolveAvatarOverlayOwner();
    if (!owner) return;
    try {
      (owner.webContents as unknown as StubWebContents).send("solnext:avatar-overlay", payload);
    } catch {}
  }

  private markIfAvatarOverlay(url: string): void {
    if (!BrowserWindow.isAvatarOverlayUrl(url)) return;
    // webContents.loadURL captures the raw instance. IPC, focus and window
    // lifetime all use the registered BrowserWindow proxy.
    const overlay = BrowserWindow.fromId(this.id);
    if (!overlay) return;
    overlay.isAvatarOverlay = true;
    mobileViews.delete(overlay);
    BrowserWindow.avatarOverlayWindow = overlay;
    const focused = BrowserWindow.focusedWindow;
    if (process.env.SOL_MOBILE === "1") {
      // A hidden bootstrap window can precede the connected phone renderer.
      // Preserve the live view that opened Mini, even with multiple views.
      if (!focused || !mobileViews.has(focused)) {
        const previous = this.previousFocusId == null ? null : BrowserWindow.fromId(this.previousFocusId);
        // At cold start the original main window may still be awaiting its
        // first IPC. Restore its focus without registering it as connected.
        const prior = previous && !previous.isAvatarOverlay ? previous : null;
        BrowserWindow.focusedWindow = prior && mobileViews.has(prior)
          ? prior : BrowserWindow.resolveAvatarOverlayOwner() ?? prior;
      }
    } else if (focused === overlay) {
      BrowserWindow.focusedWindow = BrowserWindow.getAllWindows().find((w) => !w.isAvatarOverlay) ?? null;
    }
    BrowserWindow.notifyAvatarOverlay({
      action: "mount",
      windowId: this.id,
      bounds: this.getBounds(),
    });
  }

  emitReadyToShow(): void {
    if (this.destroyed) return;
    this.emitter.emit("ready-to-show");
    (this.webContents.emit as StubFunction)("did-finish-load");
  }

  constructor(...args: unknown[]) {
    log("new BrowserWindow", args);
    const opts = args[0] as
      | { show?: boolean; focusable?: boolean; x?: number; y?: number; width?: number; height?: number }
      | undefined;
    this.visible = opts?.show !== false;
    if (opts) {
      this.bounds = {
        x: typeof opts.x === "number" ? opts.x : this.bounds.x,
        y: typeof opts.y === "number" ? opts.y : this.bounds.y,
        width: typeof opts.width === "number" && opts.width > 0 ? opts.width : this.bounds.width,
        height: typeof opts.height === "number" && opts.height > 0 ? opts.height : this.bounds.height,
      };
    }
    this.id = BrowserWindow.nextId++;
    this.emitter = createEmitterStub(`BrowserWindow#${this.id}`);

    const webContentsEmitter = createEmitterStub(
      `BrowserWindow#${this.id}.webContents`,
    );
    this.webContents = new Proxy(
      {
        ...webContentsEmitter,
        id: this.id * 1000 + 1,
        // Allow the upstream diagnostics fallback instead of returning a
        // callable stub whose undefined result cannot be awaited with .then.
        getProcessMemoryInfo: undefined,
        getOSProcessId: () => -1,
        // Context menu coordinates are already in WebView CSS pixels.
        getZoomFactor: () => 1,
        mainFrame: {
          url: "",
          ipc: createEmitterStub(`BrowserWindow#${this.id}.webContents.mainFrame.ipc`),
        },
        getURL: (): string => {
          log(`BrowserWindow#${this.id}.webContents.getURL`, []);
          return String(
            (this.webContents.mainFrame as { url?: string } | undefined)?.url ??
              "",
          );
        },
        isDestroyed: (): boolean => this.destroyed,
        loadURL: async (url: string): Promise<void> => {
          log(`BrowserWindow#${this.id}.webContents.loadURL`, [url]);
          (this.webContents.mainFrame as { url: string }).url = url;
          this.markIfAvatarOverlay(url);
        },
        loadFile: async (...loadFileArgs: unknown[]): Promise<void> => {
          log(`BrowserWindow#${this.id}.webContents.loadFile`, loadFileArgs);
        },
        openDevTools: (...openDevToolsArgs: unknown[]): void => {
          log(
            `BrowserWindow#${this.id}.webContents.openDevTools`,
            openDevToolsArgs,
          );
        },
        send: (...sendArgs: unknown[]): void => {
          log(`BrowserWindow#${this.id}.webContents.send`, sendArgs);
          if (sendArgs.length === 0 || typeof sendArgs[0] !== "string") {
            return;
          }
          const [channel, ...args] = sendArgs as [string, ...unknown[]];
          getIpcMainBridgeState().sendToRenderer?.(
            this.webContents.id as number,
            {
              type: "ipc-main-event",
              channel,
              args,
            },
          );
        },
        postMessage: (
          channel: string,
          message: unknown,
          transfer?: StubMessagePort[],
        ): void => {
          log(`BrowserWindow#${this.id}.webContents.postMessage`, [
            channel,
            message,
            transfer?.length ?? 0,
          ]);
          if (typeof channel !== "string") {
            return;
          }
          getIpcMainBridgeState().postMessageToRenderer?.(
            this.webContents.id as number,
            channel,
            message,
            Array.isArray(transfer) ? transfer : [],
          );
        },
      } as Record<string, unknown>,
      {
        get: (target, prop) => {
          // Async Electron APIs can return this proxy; it must not be thenable.
          if (prop === "then") {
            return undefined;
          }
          if (prop in target) {
            return target[prop as keyof typeof target];
          }
          return createDeepStub(
            `BrowserWindow#${this.id}.webContents.${String(prop)}`,
          );
        },
      },
    );

    const window = new Proxy(this, {
      get: (target, prop) => {
        if (prop === "then") {
          return undefined;
        }
        if (prop in target) {
          return target[prop as keyof typeof target];
        }
        return createDeepStub(`BrowserWindow#${target.id}.${String(prop)}`);
      },
    });
    BrowserWindow.allWindows.push(window);
    if (opts?.focusable !== false || !BrowserWindow.focusedWindow || BrowserWindow.focusedWindow.isDestroyed()) {
      BrowserWindow.focusedWindow = window;
    }
    return window;
  }

  static getAllWindows(): BrowserWindow[] {
    log("BrowserWindow.getAllWindows", []);
    return BrowserWindow.allWindows.filter((window) => !window.destroyed);
  }

  static getFocusedWindow(): BrowserWindow | null {
    log("BrowserWindow.getFocusedWindow", []);
    if (BrowserWindow.focusedWindow && !BrowserWindow.focusedWindow.destroyed) {
      return BrowserWindow.focusedWindow;
    }
    return BrowserWindow.getAllWindows()[0] ?? null;
  }

  static fromWebContents(
    webContents: { id?: unknown } | null | undefined,
  ): BrowserWindow | null {
    log("BrowserWindow.fromWebContents", [webContents]);
    if (!webContents) {
      return null;
    }

    return (
      BrowserWindow.getAllWindows().find(
        (window) =>
          window.webContents === webContents ||
          window.webContents.id === webContents.id,
      ) ?? null
    );
  }

  on(event: string, listener: StubListener): unknown {
    return this.emitter.on(event, listener);
  }

  once(event: string, listener: StubListener): unknown {
    return this.emitter.once(event, listener);
  }

  off(event: string, listener: StubListener): unknown {
    return this.emitter.off(event, listener);
  }

  removeListener(event: string, listener: StubListener): unknown {
    return this.emitter.removeListener(event, listener);
  }

  async loadURL(url: string): Promise<void> {
    log(`BrowserWindow#${this.id}.loadURL`, [url]);
    (this.webContents.mainFrame as { url: string }).url = url;
    this.markIfAvatarOverlay(url);
  }

  close(): void {
    log(`BrowserWindow#${this.id}.close`, []);
    let prevented = false;
    this.emitter.emit("close", {
      preventDefault: () => { prevented = true; },
    });
    if (!prevented) this.destroy();
  }

  destroy(): void {
    log(`BrowserWindow#${this.id}.destroy`, []);
    if (this.destroyed) return;
    this.destroyed = true;
    (this.webContents.emit as StubFunction)("destroyed");
    BrowserWindow.allWindows = BrowserWindow.allWindows.filter(
      (window) => window !== this,
    );
    if (BrowserWindow.focusedWindow === this) {
      BrowserWindow.focusedWindow = null;
    }
    if (this.isAvatarOverlay) {
      if (BrowserWindow.avatarOverlayWindow === this) {
        BrowserWindow.avatarOverlayWindow = null;
      }
      BrowserWindow.notifyAvatarOverlay({ action: "close", windowId: this.id });
    } else if (BrowserWindow.avatarOverlayOwnerView === this) {
      BrowserWindow.avatarOverlayOwnerView = null;
      const overlay = BrowserWindow.avatarOverlayWindow;
      if (overlay && !overlay.destroyed) {
        BrowserWindow.notifyAvatarOverlay({
          action: overlay.visible ? "show" : "mount",
          windowId: overlay.id,
          bounds: overlay.getBounds(),
          ignore: overlay.ignoreMouseEvents,
          forward: overlay.forwardMouseEvents,
        });
      }
    }
    this.emitter.emit("closed");
  }

  isDestroyed(): boolean {
    log(`BrowserWindow#${this.id}.isDestroyed`, []);
    return this.destroyed;
  }

  isFocused(): boolean {
    log(`BrowserWindow#${this.id}.isFocused`, []);
    return BrowserWindow.focusedWindow === this && !this.destroyed;
  }

  isVisible(): boolean {
    return this.visible && !this.destroyed;
  }

  removeMenu(): void {
    log(`BrowserWindow#${this.id}.removeMenu`, []);
  }

  getTitle(): string {
    log(`BrowserWindow#${this.id}.getTitle`, []);
    return this.title;
  }

  setTitle(nextTitle: string): void {
    log(`BrowserWindow#${this.id}.setTitle`, [nextTitle]);
    this.title = nextTitle;
  }

  getBounds(): { height: number; width: number; x: number; y: number } {
    log(`BrowserWindow#${this.id}.getBounds`, []);
    return { ...this.bounds };
  }

  getNormalBounds(): { height: number; width: number; x: number; y: number } {
    return this.getBounds();
  }

  getContentBounds(): { height: number; width: number; x: number; y: number } {
    return this.getBounds();
  }

  setBounds(nextBounds: {
    height?: number;
    width?: number;
    x?: number;
    y?: number;
  }): void {
    log(`BrowserWindow#${this.id}.setBounds`, [nextBounds]);
    this.bounds = {
      x: nextBounds.x ?? this.bounds.x,
      y: nextBounds.y ?? this.bounds.y,
      width: nextBounds.width ?? this.bounds.width,
      height: nextBounds.height ?? this.bounds.height,
    };
    if (this.isAvatarOverlay) {
      BrowserWindow.notifyAvatarOverlay({
        action: "bounds",
        windowId: this.id,
        bounds: this.getBounds(),
      });
    }
  }

  setContentBounds(nextBounds: {
    height?: number;
    width?: number;
    x?: number;
    y?: number;
  }): void {
    this.setBounds(nextBounds);
  }

  setIgnoreMouseEvents(ignore: boolean, options?: { forward?: boolean }): void {
    log(`BrowserWindow#${this.id}.setIgnoreMouseEvents`, [ignore, options]);
    this.ignoreMouseEvents = !!ignore;
    this.forwardMouseEvents = !!options?.forward;
    if (this.isAvatarOverlay) {
      BrowserWindow.notifyAvatarOverlay({
        action: "pointer",
        windowId: this.id,
        ignore: this.ignoreMouseEvents,
        forward: this.forwardMouseEvents,
      });
    }
  }

  show(): void {
    log(`BrowserWindow#${this.id}.show`, []);
    this.visible = true;
    this.emitter.emit("show");
    if (this.isAvatarOverlay) {
      BrowserWindow.notifyAvatarOverlay({
        action: "show",
        windowId: this.id,
        bounds: this.getBounds(),
        ignore: this.ignoreMouseEvents,
        forward: this.forwardMouseEvents,
      });
    }
  }

  showInactive(): void {
    log(`BrowserWindow#${this.id}.showInactive`, []);
    this.visible = true;
    this.emitter.emit("show");
    if (this.isAvatarOverlay) {
      BrowserWindow.notifyAvatarOverlay({
        action: "show",
        windowId: this.id,
        bounds: this.getBounds(),
        ignore: this.ignoreMouseEvents,
        forward: this.forwardMouseEvents,
      });
    }
  }

  hide(): void {
    log(`BrowserWindow#${this.id}.hide`, []);
    mobileViews.delete(this);
    this.visible = false;
    this.emitter.emit("hide");
    if (this.isAvatarOverlay) {
      BrowserWindow.notifyAvatarOverlay({
        action: "hide",
        windowId: this.id,
      });
    }
  }

  focus(): void {
    log(`BrowserWindow#${this.id}.focus`, []);
    if (!this.isAvatarOverlay) {
      BrowserWindow.focusedWindow = this;
    }
    this.emitter.emit("focus");
  }
}

{
  const bridge = getIpcMainBridgeState();
  bridge.getAvatarOverlayWindow = () => {
    const win = BrowserWindow.avatarOverlayWindow;
    return win && !win.isDestroyed() ? (win as unknown as { id: number; webContents: { id: number }; destroy: () => void }) : null;
  };
  bridge.markAvatarOverlayReady = (windowId: number) => {
    const win = BrowserWindow.fromId(windowId);
    if (win && win.isAvatarOverlay && !win.isDestroyed()) {
      win.emitReadyToShow();
    }
  };
}

class WebContentsView {
  constructor(...args: unknown[]) {
    log("new WebContentsView", args);
  }
}

class Menu {
  static applicationMenu: Menu | null = null;
  items: MenuItem[] = [];

  constructor(items: MenuItem[] = []) {
    this.items = items;
  }

  static buildFromTemplate(template: unknown[]): Menu {
    log("Menu.buildFromTemplate", [template]);
    const items = template.map((entry) => new MenuItem(entry));
    return new Menu(items);
  }

  static setApplicationMenu(menu: Menu | null): void {
    log("Menu.setApplicationMenu", [menu]);
    Menu.applicationMenu = menu;
  }

  static getApplicationMenu(): Menu | null {
    log("Menu.getApplicationMenu", []);
    return Menu.applicationMenu;
  }

  getMenuItemById(id: string): MenuItem | undefined {
    log("Menu.getMenuItemById", [id]);
    const queue = [...this.items];
    while (queue.length > 0) {
      const candidate = queue.shift();
      if (!candidate) {
        continue;
      }
      if (candidate.id === id) {
        return candidate;
      }
      if (candidate.submenu) {
        queue.push(...candidate.submenu.items);
      }
    }
    return undefined;
  }

  append(item: MenuItem): void {
    log("Menu.append", [item]);
    this.items.push(item);
  }

  insert(pos: number, item: MenuItem): void {
    log("Menu.insert", [pos, item]);
    const index = Math.max(0, Math.min(pos, this.items.length));
    this.items.splice(index, 0, item);
  }

  popup(options: { window?: BrowserWindow; x?: number; y?: number; callback?: () => void } = {}): void {
    const parent = options.window ?? BrowserWindow.getFocusedWindow();
    const cancel = () => options.callback?.();
    if (process.env.SOL_MOBILE !== "1" || !parent?.isFocused() || !mobileViews.has(parent) ||
        !getIpcMainBridgeState().sendToRenderer) return cancel();

    const choices = new Map<number, () => void>();
    const describe = (menu: Menu, parents: MenuItem[] = []): MobileMenuItem[] => {
      const rows: MobileMenuItem[] = [];
      for (const item of menu.items) {
        if (item.visible === false) continue;
        if (item.type === "separator") {
          rows.push({ separator: true });
          continue;
        }
        if (!item.label?.trim()) continue;
        const row: MobileMenuItem = {
          label: item.label.replaceAll("&&", "&"),
          enabled: item.enabled !== false,
          checked: item.checked,
          shortcut: item.sublabel ?? item.accelerator,
        };
        if (item.submenu) {
          row.submenu = describe(item.submenu, [...parents, item]);
          if (!row.submenu.length) row.enabled = false;
        } else if (item.click && row.enabled && parents.every(p => p.enabled !== false)) {
          const index = choices.size;
          row.index = index;
          choices.set(index, () => {
            if ([...parents, item].some(p => p.enabled === false || p.visible === false)) return;
            item.click?.(item, parent, { triggeredByAccelerator: false });
          });
        } else row.enabled = false;
        rows.push(row);
      }
      return rows;
    };
    const rows = describe(this);
    if (!rows.some(row => !("separator" in row))) return cancel();
    // Keep callbacks in the host. A renderer can select only a numbered entry
    // from its own active menu, never an arbitrary Electron command.
    const sender = parent.webContents as unknown as StubWebContents;
    const id = randomUUID();
    let finished = false;
    const close = (index?: number) => {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      ipcMain.off("solnext:menu-result", receive);
      sender.off("destroyed", abort);
      try {
        if (index != null && parent.isFocused() && mobileViews.has(parent))
          choices.get(index)?.();
      } finally { cancel(); }
    };
    const abort = () => close();
    const receive: StubListener = (event, requestId, index) => {
      if (id !== requestId || (event as IpcMainEvent).sender !== sender) return;
      close(typeof index === "number" ? index : undefined);
    };
    const timer = setTimeout(() => {
      abort();
      try { sender.send("solnext:menu-close", id); } catch {}
    }, 120_000);
    sender.on("destroyed", abort);
    ipcMain.on("solnext:menu-result", receive);
    try { sender.send("solnext:menu", id, { rows, x: options.x, y: options.y }); }
    catch { abort(); }
  }
}

type MobileMenuItem = { separator: true } | {
  label: string;
  checked?: boolean;
  enabled: boolean;
  shortcut?: string;
  index?: number;
  submenu?: MobileMenuItem[];
};

class MenuItem {
  accelerator?: string;
  sublabel?: string;
  checked?: boolean;
  click?: (...args: unknown[]) => unknown;
  enabled?: boolean;
  id?: string;
  label?: string;
  role?: string;
  submenu?: Menu;
  type?: string;
  visible?: boolean;

  constructor(...args: unknown[]) {
    log("new MenuItem", args);
    const [options] = args as [Record<string, unknown>?];
    if (!options || typeof options !== "object") {
      return;
    }
    this.accelerator = typeof options.accelerator === "string" ? options.accelerator : undefined;
    this.sublabel = typeof options.sublabel === "string" ? options.sublabel : undefined;
    this.checked =
      typeof options.checked === "boolean" ? options.checked : undefined;
    this.click =
      typeof options.click === "function"
        ? (options.click as (...args: unknown[]) => unknown)
        : undefined;
    this.enabled =
      typeof options.enabled === "boolean" ? options.enabled : undefined;
    this.id = typeof options.id === "string" ? options.id : undefined;
    this.label = typeof options.label === "string" ? options.label : undefined;
    this.role = typeof options.role === "string" ? options.role : undefined;
    this.type = typeof options.type === "string" ? options.type : undefined;
    this.visible =
      typeof options.visible === "boolean" ? options.visible : undefined;

    const submenu = options.submenu;
    if (Array.isArray(submenu)) {
      this.submenu = Menu.buildFromTemplate(submenu);
      return;
    }
    if (submenu instanceof Menu) {
      this.submenu = submenu;
    }
  }
}

class Tray {
  constructor(...args: unknown[]) {
    log("new Tray", args);
  }
}

// The Android surface owns OS permissions. Keep the original content in the
// desktop process, including any suggested replies and action handlers.
class Notification extends EventEmitter {
  private readonly id = randomUUID();
  private finish?: (failed?: boolean) => void;
  private started = false;

  static isSupported(): boolean {
    return process.env.SOL_MOBILE === "1" && !!process.env.SOL_WEB_PARENT &&
      BrowserWindow.getAllWindows().some(w => mobileViews.has(w)) &&
      !!getIpcMainBridgeState().sendToRenderer;
  }

  constructor(_options: unknown = {}) { super(); }

  show(): void {
    if (this.started) return;
    this.started = true;
    const view = BrowserWindow.getFocusedWindow();
    if (!Notification.isSupported() || !view || !mobileViews.has(view)) {
      this.emit("failed");
      return;
    }
    const sender = view.webContents as unknown as StubWebContents;
    let shown = false;
    const abort = () => this.close();
    const result: StubListener = (event, id, success) => {
      if ((event as IpcMainEvent).sender !== sender || id !== this.id || shown) return;
      if (success !== true) return this.finish?.(true);
      shown = true;
      clearTimeout(timer);
      timer = setTimeout(abort, 300_000);
      timer.unref?.();
      this.emit("show");
    };
    let timer = setTimeout(() => this.finish?.(true), 8_000);
    timer.unref?.();
    this.finish = failed => {
      this.finish = undefined;
      clearTimeout(timer);
      sender.off("destroyed", abort);
      ipcMain.off("solnext:notice-result", result);
      if (!sender.isDestroyed()) {
        try { sender.send("solnext:notice", this.id, false); } catch {}
      }
      this.emit(failed ? "failed" : "close");
    };
    ipcMain.on("solnext:notice-result", result);
    sender.on("destroyed", abort);
    try { sender.send("solnext:notice", this.id, true); }
    catch { this.finish?.(true); }
  }

  close(): void { this.finish?.(); }
}

// The app-host projectlessWorkspace service validates the returned directory
// before persisting it. Keep that check and bind every reply to its own view.
function pickMobileDirectory(sender: StubWebContents): Promise<string | null> {
  const id = randomUUID();
  return new Promise((resolve, reject) => {
    const close = () => {
      ipcMain.off("solnext:directory-result", receive);
      sender.off("destroyed", cancel);
      clearTimeout(timeout);
    };
    const cancel = () => {
      close();
      resolve(null);
    };
    const receive: StubListener = (event, requestId, selected) => {
      if (id !== requestId || (event as IpcMainEvent).sender !== sender) return;
      if (typeof selected !== "string") return cancel();
      close();
      mobileDirectory(selected).then(
        ({ resolvedPath }) => resolve(sender.isDestroyed() ? null : resolvedPath),
        reject,
      );
    };
    const timeout = setTimeout(cancel, 300_000);
    sender.on("destroyed", cancel);
    ipcMain.on("solnext:directory-result", receive);
    try { sender.send("solnext:pick-directory", id); } catch { cancel(); }
  });
}

type MobileMessageBox = {
  title?: string;
  message?: string;
  detail?: string;
  buttons?: string[];
  cancelId?: number;
  checkboxLabel?: string;
  checkboxChecked?: boolean;
};

function mobileMessageBox(args: unknown[]): Promise<{ response: number; checkboxChecked?: boolean }> {
  const options = args.at(-1) as MobileMessageBox | undefined;
  const buttons = options?.buttons?.length ? options.buttons : ["确定"];
  const cancel = options?.cancelId;
  const canceled = { response: typeof cancel === "number" && Number.isInteger(cancel) &&
    cancel >= 0 && cancel < buttons.length ? cancel : -1 };
  const parent = args.length > 1 ? args[0] : BrowserWindow.getFocusedWindow();
  if (!(parent instanceof BrowserWindow) || parent.isDestroyed() || !mobileViews.has(parent) ||
      !parent.isFocused() || !getIpcMainBridgeState().sendToRenderer ||
      typeof options?.message !== "string" || !Array.isArray(buttons) ||
      !buttons.every(button => typeof button === "string" && button.trim())) {
    return Promise.resolve(canceled);
  }
  const sender = parent.webContents as unknown as StubWebContents;
  const id = randomUUID();
  return new Promise(resolve => {
    const finish = (result: {response: number; checkboxChecked?: boolean}) => {
      clearTimeout(timer);
      ipcMain.off("solnext:confirm-result", receive);
      sender.off("destroyed", abort);
      resolve(result);
    };
    const abort = () => finish(canceled);
    const receive: StubListener = (event, requestId, index, checked) => {
      if (requestId !== id || (event as IpcMainEvent).sender !== sender) return;
      if (!parent.isFocused() || !mobileViews.has(parent) || typeof index !== "number" ||
          !Number.isInteger(index) || index < 0 || index >= buttons.length) return abort();
      finish({ response: index, checkboxChecked: !!options.checkboxLabel && checked === true });
    };
    const timer = setTimeout(() => {
      abort();
      try { sender.send("solnext:confirm-close", id); } catch {}
    }, 120_000);
    sender.on("destroyed", abort);
    ipcMain.on("solnext:confirm-result", receive);
    try {
      sender.send("solnext:confirm", id, {
        title: options.title, message: options.message, detail: options.detail,
        buttons, cancelId: canceled.response,
        checkboxLabel: options.checkboxLabel, checkboxChecked: options.checkboxChecked,
      });
    } catch { abort(); }
  });
}

type MobileOpenOptions = {
  properties?: string[];
  title?: string;
  filters?: {extensions: string[]}[];
};

function pickMobileFiles(parent: BrowserWindow, options: MobileOpenOptions): Promise<string[]> {
  const connected = () => parent.isFocused() && mobileViews.has(parent) &&
    !parent.isDestroyed() && !!getIpcMainBridgeState().sendToRenderer;
  if (!connected()) return Promise.resolve([]);
  const multiple = options.properties?.includes("multiSelections") === true;
  const raw = options.filters?.flatMap(filter => filter.extensions) ?? [];
  if (raw.some(ext => typeof ext !== "string" || !/^(?:\*|[\p{L}\p{N}_.+-]+)$/u.test(ext))) return Promise.resolve([]);
  const extensions = raw.includes("*") ? [] : raw.map(ext => ext.toLowerCase().replace(/^\./, ""));
  const sender = parent.webContents as unknown as StubWebContents;
  const upload = reservePickerUpload();
  return new Promise(resolve => {
    function close() {
      ipcMain.off("solnext:files-result", receive);
      sender.off("destroyed", cancel);
      clearTimeout(timeout);
    }
    function cancel() {
      close();
      upload.cancel();
      resolve([]);
    }
    const receive: StubListener = (event, id, success) => {
      if (id !== upload.id || (event as IpcMainEvent).sender !== sender) return;
      if (success !== true || !connected()) return cancel();
      close();
      void upload.take(multiple, extensions).then(
        paths => resolve(connected() ? paths : []),
        () => resolve([]),
      );
    };
    const timeout = setTimeout(() => {
      cancel();
      try { sender.send("solnext:pick-files-close", upload.id); } catch {}
    }, 300_000);
    sender.on("destroyed", cancel);
    ipcMain.on("solnext:files-result", receive);
    try { sender.send("solnext:pick-files", upload.id, multiple, extensions); } catch { cancel(); }
  });
}

const dialog = {
  async showOpenDialog(...args: unknown[]) {
    const options = (args.at(-1) ?? {}) as MobileOpenOptions;
    const parent = args.length > 1 ? args[0] : BrowserWindow.getFocusedWindow();
    if (process.env.SOL_MOBILE !== "1" || !(parent instanceof BrowserWindow) ||
        parent.isDestroyed() || !getIpcMainBridgeState().sendToRenderer ||
        options.title === "Choose Downloads Folder") {
      return { canceled: true, filePaths: [] };
    }
    if (!options.properties?.includes("openDirectory")) {
      const filePaths = await pickMobileFiles(parent, options);
      return { canceled: !filePaths.length, filePaths };
    }
    const selected = await pickMobileDirectory(parent.webContents as unknown as StubWebContents);
    return { canceled: selected == null, filePaths: selected ? [selected] : [] };
  },
  async showMessageBox(...args: unknown[]): Promise<{ response: number }> {
    log("dialog.showMessageBox", args);
    if (process.env.SOL_MOBILE === "1") return mobileMessageBox(args);
    return { response: 0 };
  },
};

const crashReporter = {
  start(...args: unknown[]): void {
    log("crashReporter.start", args);
  },
};

const net = {
  isOnline(): boolean {
    // There is no Chromium network monitor in the headless host. Let transports
    // attempt reconnects and determine connectivity from their own results.
    return true;
  },
  async fetch(input: string | URL, init?: RequestInit): Promise<Response> {
    // log("net.fetch", [input, init]);
    if (typeof globalThis.fetch === "function") {
      return globalThis.fetch(input as URL | RequestInfo, init);
    }
    return new Response("", { status: 204 });
  },
  request(options: ConstructorParameters<typeof NetRequest>[0]): NetRequest {
    return new NetRequest(options);
  },
};

const autoUpdater = createEmitterStub("autoUpdater");
const ipcMain = createIpcMainStub();
ipcMain.handle("solnext:create-project", (event, command) => {
  const sender = (event as IpcMainEvent).sender;
  const view = BrowserWindow.fromWebContents(sender);
  return createMobileProject(command, () => !!view && view.webContents === sender &&
    view.isFocused() && mobileViews.has(view) && !!getIpcMainBridgeState().sendToRenderer);
});
if (process.env.SOL_MOBILE === "1") {
  ipcMain.handle("solnext:config-toml", (_event, command) => mobileConfig(command));
}
const nativeTheme = {
  ...createEmitterStub("nativeTheme"),
  shouldUseDarkColors: false,
  shouldUseDarkColorsForSystemIntegratedUI: false,
  shouldUseHighContrastColors: false,
  shouldUseInvertedColorScheme: false,
  themeSource: "system",
};
const nativeImage = {
  createFromDataURL(): { isEmpty: () => boolean } {
    return { isEmpty: () => true };
  },
  createEmpty(): { isEmpty: () => boolean } {
    log("nativeImage.createEmpty", []);
    return {
      isEmpty: () => true,
    };
  },
  createFromPath(imagePath: string): { isEmpty: () => boolean } {
    log("nativeImage.createFromPath", [imagePath]);
    return {
      // Image decoding is unsupported in the headless host.
      isEmpty: () => true,
    };
  },
};
const powerMonitor = {
  ...createEmitterStub("powerMonitor"),
  getSystemIdleState(_idleThreshold: number): string {
    return "unknown";
  },
  getSystemIdleTime(): number {
    return 0;
  },
  isOnBatteryPower(): boolean {
    return false;
  },
};
// Desktop global shortcuts have no native window in the web host.
const globalShortcut = {
  register(...args: unknown[]): boolean {
    log("globalShortcut.register", args);
    return false;
  },
  isRegistered(_accelerator: string): boolean {
    return false;
  },
  unregister(...args: unknown[]): void {
    log("globalShortcut.unregister", args);
  },
  unregisterAll(): void {},
};
let nextDisplayId = 0;
const displayRequests = new Set<number>();
function publishDisplayRequest(active: boolean) {
  for (const view of BrowserWindow.getAllWindows()) {
    if (mobileViews.has(view)) {
      try { (view.webContents as unknown as StubWebContents).send("solnext:display", active); } catch {}
    }
  }
}
const powerSaveBlocker = {
  start(type: string): number {
    // App suspension is handled by CodexMobileService for actual running turns.
    if (type !== "prevent-display-sleep" || process.env.SOL_MOBILE !== "1") return 0;
    const id = ++nextDisplayId;
    displayRequests.add(id);
    if (displayRequests.size === 1) publishDisplayRequest(true);
    return id;
  },
  stop(id: number): void {
    if (displayRequests.delete(id) && !displayRequests.size) publishDisplayRequest(false);
  },
  isStarted(id: number): boolean {
    return displayRequests.has(id);
  },
};
const screen = {
  ...createEmitterStub("screen"),
  isCursorScreenPointSupported(): boolean {
    return false;
  },
  getAllDisplays(): Array<{
    id: number;
    scaleFactor: number;
    size: { height: number; width: number };
    workArea: { height: number; width: number; x: number; y: number };
    workAreaSize: { height: number; width: number };
    bounds: { height: number; width: number; x: number; y: number };
  }> {
    log("screen.getAllDisplays", []);
    return [this.getPrimaryDisplay()];
  },
  getDisplayMatching(): {
    id: number;
    scaleFactor: number;
    size: { height: number; width: number };
    workArea: { height: number; width: number; x: number; y: number };
    workAreaSize: { height: number; width: number };
    bounds: { height: number; width: number; x: number; y: number };
  } {
    log("screen.getDisplayMatching", []);
    return this.getPrimaryDisplay();
  },
  getDisplayNearestPoint(point?: { x?: number; y?: number }): {
    id: number;
    scaleFactor: number;
    size: { height: number; width: number };
    workArea: { height: number; width: number; x: number; y: number };
    workAreaSize: { height: number; width: number };
    bounds: { height: number; width: number; x: number; y: number };
  } {
    log("screen.getDisplayNearestPoint", [point]);
    return this.getPrimaryDisplay();
  },
  getPrimaryDisplay(): {
    id: number;
    scaleFactor: number;
    size: { height: number; width: number };
    workArea: { height: number; width: number; x: number; y: number };
    workAreaSize: { height: number; width: number };
    bounds: { height: number; width: number; x: number; y: number };
  } {
    log("screen.getPrimaryDisplay", []);
    return {
      id: 1,
      scaleFactor: 2,
      size: { width: 1440, height: 900 },
      workArea: { x: 0, y: 0, width: 1440, height: 900 },
      workAreaSize: { width: 1440, height: 900 },
      bounds: { x: 0, y: 0, width: 1440, height: 900 },
    };
  },
};
const protocol = {
  registerSchemesAsPrivileged(...args: unknown[]): void {
    log("protocol.registerSchemesAsPrivileged", args);
  },
  handle(...args: unknown[]): void {
    log("protocol.handle", args);
  },
  registerStringProtocol(...args: unknown[]): void {
    log("protocol.registerStringProtocol", args);
  },
};
function createSessionStub(label: string): {
  cookies: ReturnType<typeof createEmitterStub> & {
    get: (...args: unknown[]) => Promise<unknown[]>;
    remove: (...args: unknown[]) => Promise<void>;
    set: (...args: unknown[]) => Promise<void>;
  };
  getUserAgent: () => string;
  getDownloadHistory: () => Promise<unknown[]>;
  loadExtension: (extensionPath: string) => Promise<{
    id: string;
    name: string;
    path: string;
    version: string;
  }>;
  off: (event: string, listener: StubListener) => unknown;
  on: (event: string, listener: StubListener) => unknown;
  once: (event: string, listener: StubListener) => unknown;
  protocol: typeof protocol;
  removeListener: (event: string, listener: StubListener) => unknown;
  setPermissionCheckHandler: (...args: unknown[]) => void;
  setPermissionRequestHandler: (...args: unknown[]) => void;
  setPermissionPromptHandler: (...args: unknown[]) => void;
  setOpenURLHandler: (...args: unknown[]) => void;
  setWebContentsActivationHandler: (...args: unknown[]) => void;
  setPreferredLanguages: (languages: string[]) => void;
  setWebsiteReportingEnabled: (enabled: boolean) => void;
  webRequest: {
    onBeforeRequest: (...args: unknown[]) => void;
    onBeforeSendHeaders: (...args: unknown[]) => void;
  };
} {
  const emitter = createEmitterStub(label);
  return {
    cookies: {
      ...createEmitterStub(`${label}.cookies`),
      async get(...args: unknown[]): Promise<unknown[]> {
        log(`${label}.cookies.get`, args);
        return [];
      },
      async remove(...args: unknown[]): Promise<void> {
        log(`${label}.cookies.remove`, args);
      },
      async set(...args: unknown[]): Promise<void> {
        log(`${label}.cookies.set`, args);
      },
    },
    async getDownloadHistory(): Promise<unknown[]> {
      return [];
    },
    async loadExtension(extensionPath: string): Promise<{
      id: string;
      name: string;
      path: string;
      version: string;
    }> {
      log(`${label}.loadExtension`, [extensionPath]);
      if (process.env.SOL_MOBILE === "1") throw Error("手机端不支持加载桌面浏览器扩展");
      return {
        id: "stub-extension",
        name: "Stub Extension",
        path: extensionPath,
        version: "0.0.0",
      };
    },
    getUserAgent(): string {
      log(`${label}.getUserAgent`, []);
      return "Mozilla/5.0 AppleWebKit/537.36 Chrome/120 Safari/537.36";
    },
    off: emitter.off,
    on: emitter.on,
    once: emitter.once,
    protocol,
    removeListener: emitter.removeListener,
    setPermissionCheckHandler(...args: unknown[]): void {
      log(`${label}.setPermissionCheckHandler`, args);
    },
    setPermissionRequestHandler(...args: unknown[]): void {
      log(`${label}.setPermissionRequestHandler`, args);
    },
    setPermissionPromptHandler(...args: unknown[]): void {
      log(`${label}.setPermissionPromptHandler`, args);
    },
    setOpenURLHandler(...args: unknown[]): void {
      log(`${label}.setOpenURLHandler`, args);
    },
    setWebContentsActivationHandler(...args: unknown[]): void {
      log(`${label}.setWebContentsActivationHandler`, args);
    },
    setPreferredLanguages(languages: string[]): void {
      log(`${label}.setPreferredLanguages`, [languages]);
    },
    setWebsiteReportingEnabled(enabled: boolean): void {
      log(`${label}.setWebsiteReportingEnabled`, [enabled]);
    },
    webRequest: {
      onBeforeRequest(...args: unknown[]): void {
        log(`${label}.webRequest.onBeforeRequest`, args);
      },
      onBeforeSendHeaders(...args: unknown[]): void {
        log(`${label}.webRequest.onBeforeSendHeaders`, args);
      },
    },
  };
}
const partitionSessions = new Map<
  string,
  ReturnType<typeof createSessionStub>
>();
const session = {
  defaultSession: createSessionStub("session.defaultSession"),
  fromPartition(partition: string): ReturnType<typeof createSessionStub> {
    log("session.fromPartition", [partition]);
    let partitionSession = partitionSessions.get(partition);
    if (!partitionSession) {
      partitionSession = createSessionStub(
        `session.fromPartition(${partition})`,
      );
      partitionSessions.set(partition, partitionSession);
    }
    return partitionSession;
  },
};
let nextUtilityPid = 900001;
const isolatedUtilityProcessEvents = new Set([
  "exit",
  "beforeExit",
  "uncaughtException",
  "unhandledRejection",
  "SIGTERM",
  "SIGINT",
]);

function forkInProcessUtility(
  modulePath: string,
  args: string[] = [],
  options?: { serviceName?: string },
): EventEmitter & {
  pid: number;
  postMessage: (message: unknown, transfer?: StubMessagePort[]) => void;
  kill: () => boolean;
} {
  const resolvedPath = path.resolve(modulePath);
  const pid = nextUtilityPid++;
  const parentEmitter = new EventEmitter();
  const childProcessEvents = new EventEmitter();
  const channel = new MessageChannelMain();
  const hostPort = channel.port1;
  const childPort = channel.port2;
  let exited = false;

  // Electron's UtilityProcess emits raw message data on the parent side,
  // whereas process.parentPort emits { data, ports } inside the utility module.
  hostPort.on("message", (event: unknown) => {
    if (exited) return;
    const payload = (event as { data?: unknown })?.data;
    parentEmitter.emit("message", payload);
  });
  hostPort.start();

  const terminate = (code = 0): boolean => {
    if (exited) return false;
    exited = true;
    hostPort.close();
    childPort.close();
    childProcessEvents.emit("exit", code);
    queueMicrotask(() => {
      parentEmitter.emit("exit", code);
    });
    return true;
  };

  const utilityHandle = Object.assign(parentEmitter, {
    pid,
    postMessage(message: unknown, transfer?: StubMessagePort[]): void {
      if (exited) return;
      hostPort.postMessage(message, transfer);
    },
    kill(): boolean {
      return terminate(0);
    },
  });

  const childArgv = [process.execPath, resolvedPath, ...args];
  const childProcess = new Proxy(process as unknown as Record<string, unknown>, {
    get(target, prop) {
      if (prop === "parentPort") return childPort;
      if (prop === "type") return "utility";
      if (prop === "pid") return pid;
      if (prop === "argv") return childArgv;
      if (prop === "exit") return (code = 0) => terminate(code);
      if (
        prop === "on" ||
        prop === "once" ||
        prop === "addListener" ||
        prop === "off" ||
        prop === "removeListener" ||
        prop === "prependListener"
      ) {
        return (event: string, listener: StubListener) => {
          if (isolatedUtilityProcessEvents.has(event)) {
            (childProcessEvents[prop] as (e: string, l: StubListener) => unknown)(
              event,
              listener,
            );
            return childProcess;
          }
          (target[prop] as (e: string, l: StubListener) => unknown).call(
            target,
            event,
            listener,
          );
          return childProcess;
        };
      }
      const value = Reflect.get(target, prop, target);
      return typeof value === "function" ? value.bind(target) : value;
    },
  });

  log("utilityProcess.fork", [resolvedPath, options?.serviceName]);
  queueMicrotask(() => {
    if (exited) return;
    parentEmitter.emit("spawn");
    try {
      const source = fs.readFileSync(resolvedPath, "utf8");
      const childRequire = createRequire(resolvedPath);
      const childModule: { exports: Record<string, unknown> } = { exports: {} };
      const compiled = vm.compileFunction(
        source,
        ["exports", "require", "module", "__filename", "__dirname", "process"],
        { filename: resolvedPath },
      );
      compiled(
        childModule.exports,
        childRequire,
        childModule,
        resolvedPath,
        path.dirname(resolvedPath),
        childProcess,
      );
    } catch (error) {
      console.error(
        `[electron-main-stub] utilityProcess(${options?.serviceName ?? path.basename(resolvedPath)}) failed`,
        error,
      );
      terminate(1);
    }
  });

  return utilityHandle;
}

const utilityProcess: {
  fork: typeof forkInProcessUtility;
} = {
  fork: forkInProcessUtility,
};
const webContents = {
  fromId(id: number): Record<string, unknown> | undefined {
    log("webContents.fromId", [id]);
    return BrowserWindow.getAllWindows().find(
      (window) => window.webContents.id === id,
    )?.webContents;
  },
  getAllWebContents(): Record<string, unknown>[] {
    log("webContents.getAllWebContents", []);
    return BrowserWindow.getAllWindows().map((window) => window.webContents);
  },
  getFocusedWebContents(): Record<string, unknown> | null {
    log("webContents.getFocusedWebContents", []);
    return BrowserWindow.getFocusedWindow()?.webContents ?? null;
  },
};
class MessageChannelMain {
  port1: InProcessMessagePort;
  port2: InProcessMessagePort;

  constructor() {
    this.port1 = new InProcessMessagePort();
    this.port2 = new InProcessMessagePort();
    this.port1.peer = this.port2;
    this.port2.peer = this.port1;
  }
}

function revealMobilePath(name: string, reveal: boolean): void {
  const parent = BrowserWindow.getFocusedWindow();
  if (!parent?.isFocused() || !mobileViews.has(parent) || !getIpcMainBridgeState().sendToRenderer)
    throw Error("当前没有可用的前台窗口");
  if (typeof name !== "string" || !path.isAbsolute(name)) throw Error("请选择完整路径");
  const actual = fs.realpathSync(name);
  const info = fs.statSync(actual);
  if (!info.isDirectory() && !info.isFile()) throw Error("此路径不可用");
  // Display files in their containing folder. Never execute a file or hand it
  // to another application simply because a desktop component requested it.
  const folder = reveal || info.isFile() ? path.dirname(actual) : actual;
  fs.accessSync(folder, fs.constants.R_OK | fs.constants.X_OK);
  (parent.webContents as unknown as StubWebContents).send(
    "solnext:show-folder", folder, actual === folder ? null : actual,
  );
}

const shell = new Proxy({
  showItemInFolder(name: string): void {
    if (process.env.SOL_MOBILE === "1") revealMobilePath(name, true);
  },
  async openPath(name: string): Promise<string> {
    if (process.env.SOL_MOBILE !== "1") return "No file manager is available.";
    try {
      revealMobilePath(name, false);
      return "";
    } catch { return "无法访问此路径，请检查文件和设备权限"; }
  },
  async openExternal(url: string): Promise<void> {
    if (process.env.SOL_MOBILE !== "1") return;
    if (typeof url !== "string" || !/^https?:\/\/[^/]/i.test(url) ||
        /[\x00-\x20\\\x7f]/.test(url)) throw Error("仅支持有效的 HTTP 或 HTTPS 链接");
    let parsed: URL;
    try { parsed = new URL(url); }
    catch { throw Error("链接格式无效"); }
    if (!parsed.hostname || parsed.username || parsed.password ||
        /^(?:127\.|0\.0\.0\.0$|localhost\.?$|\[::(?:1)?\]$)/i.test(parsed.hostname)) {
      throw Error("不支持在外部浏览器中打开此链接");
    }
    const window = BrowserWindow.getFocusedWindow();
    if (!window?.isFocused() || !mobileViews.has(window) || !getIpcMainBridgeState().sendToRenderer) {
      throw Error("当前没有可用的前台窗口");
    }
    (window.webContents as unknown as StubWebContents).send("solnext:external-link", url);
  },
}, {
  get(target, prop) {
    if (prop in target) return Reflect.get(target, prop);
    return createDeepStub("electron.shell." + String(prop));
  },
});

const electronModule = new Proxy(
  {
    app,
    BrowserWindow,
    ipcMain,
    autoUpdater,
    crashReporter,
    MessageChannelMain,
    Menu,
    MenuItem,
    net,
    nativeImage,
    nativeTheme,
    Notification,
    powerMonitor,
    powerSaveBlocker,
    globalShortcut,
    protocol,
    screen,
    session,
    shell,
    Tray,
    utilityProcess,
    WebContentsView,
    webContents,
    dialog,
  } as Record<string, unknown>,
  {
    get(target, prop) {
      if (prop in target) {
        return target[prop as keyof typeof target];
      }

      return createDeepStub(`electron.${String(prop)}`);
    },
  },
);

export {
  app,
  autoUpdater,
  BrowserWindow,
  ipcMain,
  Menu,
  MenuItem,
  MessageChannelMain,
  net,
  nativeImage,
  nativeTheme,
  Notification,
  powerMonitor,
  powerSaveBlocker,
  globalShortcut,
  protocol,
  screen,
  session,
  shell,
  Tray,
  utilityProcess,
  WebContentsView,
  webContents,
  crashReporter,
  dialog,
};
export default electronModule;
