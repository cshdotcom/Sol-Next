import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { randomUUID } from "node:crypto";
import { EventEmitter } from "node:events";
import { createRequire } from "node:module";
import { inspect } from "node:util";
import { NetRequest } from "./net-request";
import { mobileDirectory } from "../mobile-directories";
import { mobileConfig } from "../mobile-config";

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
  if (process.env.SOL_MOBILE === "1") mobileViews.add(window);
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
    return process.env.CODEX_WEB_LOCALE || "en-US";
  },
  getSystemLocale(): string {
    log("app.getSystemLocale", []);
    return process.env.CODEX_WEB_LOCALE || "en-US";
  },
  getPreferredSystemLanguages(): string[] {
    log("app.getPreferredSystemLanguages", []);
    return [process.env.CODEX_WEB_LOCALE || "en-US"];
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
  id: number;
  private destroyed = false;
  private visible = true;
  private title = "Codex";
  private bounds = { x: 0, y: 0, width: 1280, height: 820 };
  webContents: Record<string, unknown>;
  private readonly emitter: ReturnType<typeof createEmitterStub>;

  constructor(...args: unknown[]) {
    log("new BrowserWindow", args);
    this.visible = (args[0] as { show?: boolean } | undefined)?.show !== false;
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
    BrowserWindow.focusedWindow = window;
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
  }

  close(): void {
    log(`BrowserWindow#${this.id}.close`, []);
    this.emitter.emit("close", {
      preventDefault: () => undefined,
    });
    this.destroy();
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
  }

  show(): void {
    log(`BrowserWindow#${this.id}.show`, []);
    this.visible = true;
  }

  hide(): void {
    log(`BrowserWindow#${this.id}.hide`, []);
    mobileViews.delete(this);
    this.visible = false;
  }

  focus(): void {
    log(`BrowserWindow#${this.id}.focus`, []);
    BrowserWindow.focusedWindow = this;
    this.emitter.emit("focus");
  }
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

  popup(...args: unknown[]): void {
    log("Menu.popup", args);
  }
}

class MenuItem {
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

class Notification {
  static isSupported(): boolean {
    // Desktop notification delivery is separate from Android notifications.
    return false;
  }

  constructor(...args: unknown[]) {
    log("new Notification", args);
  }

  show(): void {
    log("Notification.show", []);
  }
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
    sender.send("solnext:pick-directory", id);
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

const dialog = {
  async showOpenDialog(...args: unknown[]) {
    const options = args.at(-1) as { properties?: string[]; title?: string } | undefined;
    const parent = args.length > 1 ? args[0] : BrowserWindow.getFocusedWindow();
    if (process.env.SOL_MOBILE !== "1" || !(parent instanceof BrowserWindow) ||
        parent.isDestroyed() || !options?.properties?.includes("openDirectory") ||
        options.title === "Choose Downloads Folder") {
      return { canceled: true, filePaths: [] };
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
// Desktop shortcuts and sleep inhibitors have no native window in the web host.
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
const powerSaveBlocker = {
  start(type: string): number {
    log("powerSaveBlocker.start", [type]);
    return 0;
  },
  stop(id: number): void {
    log("powerSaveBlocker.stop", [id]);
  },
  isStarted(_id: number): boolean {
    return false;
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

const shell = new Proxy({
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
