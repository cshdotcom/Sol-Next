import {
  mapBrowserPathToInitialRoute,
  mapMemoryPathToBrowserPath,
} from "./routes";
import {
  handleLocalFilePickerMessage,
  isLocalFilePickerMessage,
  adaptNativeFileServices,
  getUploadedFilePath,
  installNativeFileTransfer,
} from "./files";
import type { WorkspaceDirectoryEntries } from "./workspace-root-dialog";
import { closeMobileConfirm, mobileConfirm } from "./mobile-confirm";

// The directory picker has its own React runtime. Load it only when requested,
// so normal chat startup does not parse a second UI runtime before opening IPC.
async function openSelectWorkspaceRootDialog(
  options: Parameters<typeof import("./workspace-root-dialog").openSelectWorkspaceRootDialog>[0],
): Promise<string | null> {
  const dialog = await import("./workspace-root-dialog");
  return dialog.openSelectWorkspaceRootDialog(options);
}

type IpcListener = (event: unknown, ...args: unknown[]) => void;

type RendererToMainMessage =
  | {
      type: "ipc-renderer-invoke";
      requestId: string;
      channel: string;
      args: unknown[];
    }
  | {
      type: "ipc-renderer-post-message";
      channel: string;
      message: unknown;
      portIds: string[];
    }
  | {
      type: "message-port-message";
      portId: string;
      data: unknown;
    }
  | {
      type: "message-port-close";
      portId: string;
    }
  | {
      type: "ipc-renderer-send";
      channel: string;
      args: unknown[];
    }
  | {
      type: "workspace-directory-entries-request";
      requestId: string;
      directoryPath: string | null;
      directoriesOnly: boolean;
    };

type MainToRendererMessage =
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
    }
  | {
      type: "ipc-renderer-invoke-result";
      requestId: string;
      ok: true;
      result: unknown;
    }
  | {
      type: "ipc-renderer-invoke-result";
      requestId: string;
      ok: false;
      errorMessage: string;
    }
  | {
      type: "workspace-directory-entries-result";
      requestId: string;
      ok: true;
      result: WorkspaceDirectoryEntries;
    }
  | {
      type: "workspace-directory-entries-result";
      requestId: string;
      ok: false;
      errorMessage: string;
    }
  | {
      type: "message-port-message";
      portId: string;
      data: unknown;
    }
  | {
      type: "message-port-close";
      portId: string;
    };

const RECONNECT_BASE_MS = 300;
const RECONNECT_MAX_MS = 15_000;

type MemoryNavigationChange = {
  action: "POP" | "PUSH" | "REPLACE";
  delta: number;
  location: {
    hash: string;
    key: string;
    pathname: string;
    search: string;
    state: unknown;
  };
};

type StatsigGateEvaluation = {
  name: string;
  value: boolean;
  [key: string]: unknown;
};

type ElectronShimState = {
  initialRoute?: string;
  initialSidebarState?: boolean;
  closeSidebar?: () => void;
  onMemoryNavigationChanged?: (navigation: MemoryNavigationChange) => void;
  overrideAdapter?: {
    getGateOverride?: (
      evaluation: StatsigGateEvaluation,
      ...args: unknown[]
    ) => StatsigGateEvaluation | null;
  };
};

declare global {
  interface Window {
    solnextBrowser?: {
      external: (url: string) => void;
      handle: (message: Record<string, unknown>, emit: (state: object) => void) => boolean;
      merge: (message: Record<string, unknown>) => void;
    };
    __ELECTRON_SHIM__?: ElectronShimState;
    __OPENBLUE_EARLY_IPC__?: {
      socket: WebSocket;
      claim: () => string[];
    };
  }
}

declare const __CODEX_APP_VERSION__: string;

let requestCounter = 0;
let socket: WebSocket | null = null;
let needsReload = false;
let reconnectTimeoutId: number | null = null;
let reconnectAttempts = 0;
let hasConnected = false;
const outboundQueue: RendererToMainMessage[] = [];
const pendingInvokes = new Map<
  string,
  {
    reject: (reason?: unknown) => void;
    resolve: (value: unknown) => void;
  }
>();
const pendingDirectoryEntries = new Map<
  string,
  {
    reject: (reason?: unknown) => void;
    resolve: (value: WorkspaceDirectoryEntries) => void;
  }
>();
const rendererListeners = new Map<string, Set<IpcListener>>();
const messagePorts = new Map<string, MessagePort>();

function unimplemented(method: string): never {
  debugger;
  throw new Error(`[electron-stub] ${method} is not implemented`);
}

export function emitRendererEvent(
  channel: string,
  args: unknown[],
  ports: MessagePort[] = [],
): void {
  const listeners = rendererListeners.get(channel);
  if (!listeners || listeners.size === 0) {
    for (const port of ports) port.close();
    return;
  }
  const event = { sender: null, ports };
  for (const listener of [...listeners]) {
    listener(event, ...args);
  }
}

function handleIncomingMessage(message: MainToRendererMessage): void {
  if (message.type === "ipc-main-event") {
    const event = message.args[0];
    if (message.channel === "solnext:confirm" && typeof event === "string" &&
        sessionStorage.getItem("codex.mobile")) {
      const owner = socket;
      void mobileConfirm(event, message.args[1]).catch(() => [null, false]).then(([index, checked]) => {
        if (owner && socket === owner && owner.readyState === WebSocket.OPEN)
          ipcRenderer.send("solnext:confirm-result", event, index, checked);
      });
      return;
    }
    if (message.channel === "solnext:confirm-close" && typeof event === "string") {
      closeMobileConfirm(event);
      return;
    }
    if (message.channel === "solnext:external-link" && typeof event === "string" &&
        sessionStorage.getItem("codex.mobile")) {
      window.solnextBrowser?.external(event);
      return;
    }
    if (message.channel === "solnext:pick-directory" && typeof event === "string" &&
        sessionStorage.getItem("codex.mobile")) {
      void openSelectWorkspaceRootDialog({
        listDirectory: requestWorkspaceDirectoryEntries,
        mode: "pick",
      }).then(
        root => ipcRenderer.send("solnext:directory-result", event, root),
        () => ipcRenderer.send("solnext:directory-result", event, null),
      );
      return;
    }
    if (message.channel === "codex_desktop:message-for-view" && isRecord(event) && event.type === "browser-sidebar-state") {
      window.solnextBrowser?.merge(event);
    }
    emitRendererEvent(message.channel, message.args);
    return;
  }

  if (message.type === "ipc-main-post-message") {
    const deliveredPorts = message.portIds.map((portId) => {
      const channel = new MessageChannel();
      const bridgePort = channel.port1;
      const deliveredPort = channel.port2;
      const existing = messagePorts.get(portId);
      if (existing) existing.close();
      messagePorts.set(portId, bridgePort);
      bridgePort.addEventListener("message", (event) => {
        enqueueMessage({
          type: "message-port-message",
          portId,
          data: event.data,
        });
      });
      bridgePort.addEventListener("messageerror", () => {
        messagePorts.delete(portId);
        enqueueMessage({ type: "message-port-close", portId });
      });
      bridgePort.start();
      return deliveredPort;
    });
    emitRendererEvent(message.channel, [message.message], deliveredPorts);
    return;
  }

  if (message.type === "ipc-renderer-invoke-result") {
    const pending = pendingInvokes.get(message.requestId);
    if (!pending) {
      return;
    }
    pendingInvokes.delete(message.requestId);
    if (message.ok) {
      pending.resolve(message.result);
      return;
    }
    pending.reject(new Error(message.errorMessage));
    return;
  }

  if (message.type === "message-port-message") {
    messagePorts.get(message.portId)?.postMessage(message.data);
    return;
  }

  if (message.type === "message-port-close") {
    const port = messagePorts.get(message.portId);
    messagePorts.delete(message.portId);
    port?.close();
    return;
  }

  if (message.type === "workspace-directory-entries-result") {
    const pending = pendingDirectoryEntries.get(message.requestId);
    if (!pending) {
      return;
    }
    pendingDirectoryEntries.delete(message.requestId);
    if (message.ok) {
      pending.resolve(message.result);
      return;
    }
    pending.reject(new Error(message.errorMessage));
  }
}

function flushOutboundQueue(): void {
  if (!socket || socket.readyState !== WebSocket.OPEN) {
    return;
  }
  for (const message of outboundQueue.splice(0)) {
    socket.send(JSON.stringify(message));
  }
}

function scheduleReconnect(): void {
  if (reconnectTimeoutId !== null || navigator.onLine === false) {
    return;
  }
  reconnectTimeoutId = window.setTimeout(() => {
    reconnectTimeoutId = null;
    ensureSocket();
  }, Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * 2 ** Math.min(reconnectAttempts++, 6) * (0.75 + Math.random() * 0.5)));
}

function ensureSocket(): void {
  if (
    socket &&
    (socket.readyState === WebSocket.OPEN ||
      socket.readyState === WebSocket.CONNECTING)
  ) {
    return;
  }

  const early = window.__OPENBLUE_EARLY_IPC__;
  delete window.__OPENBLUE_EARLY_IPC__;
  const buffered = early?.claim() ?? [];
  const reusable = early && (
    early.socket.readyState === WebSocket.OPEN ||
    early.socket.readyState === WebSocket.CONNECTING
  );
  socket = reusable ? early.socket : new WebSocket(
    `${window.location.protocol === "https:" ? "wss:" : "ws:"}//${window.location.host}/__backend/ipc`,
    sessionStorage.getItem("codex.mobile") ? ["sol-ipc", sessionStorage.getItem("codex.mobile")!] : [],
  );
  const opened = () => {
    hasConnected = true;
    reconnectAttempts = 0;
    if (reconnectTimeoutId !== null) {
      clearTimeout(reconnectTimeoutId);
      reconnectTimeoutId = null;
    }
    // App-host RPC transfers MessagePorts once at startup. A new connection needs
    // a fresh app view; replaying requests against the closed ports cannot recover it.
    if (needsReload) {
      window.location.reload();
      return;
    }
    flushOutboundQueue();
  };
  socket.addEventListener("open", opened);
  socket.addEventListener("message", (event) => {
    try {
      const message = JSON.parse(String(event.data)) as MainToRendererMessage;
      handleIncomingMessage(message);
    } catch (error) {
      console.error(
        "[electron-stub] failed to parse IPC bridge message",
        error,
      );
    }
  });
  socket.addEventListener("close", () => {
    closeMobileConfirm();
    // Failed initial handshakes have not sent queued invocations. Preserve
    // those until the first successful connection instead of failing startup.
    if (!hasConnected) {
      scheduleReconnect();
      return;
    }
    needsReload = true;
    const error = new Error("Connection to codex go was lost");
    for (const pending of pendingInvokes.values()) pending.reject(error);
    pendingInvokes.clear();
    for (const pending of pendingDirectoryEntries.values())
      pending.reject(error);
    pendingDirectoryEntries.clear();
    outboundQueue.length = 0;
    for (const port of messagePorts.values()) {
      port.close();
    }
    messagePorts.clear();
    scheduleReconnect();
  });
  socket.addEventListener("error", () => {
    scheduleReconnect();
  });
  // The early handshake may have completed before this module executed.
  // Deliver buffered events only after the native listeners have been attached.
  if (socket.readyState === WebSocket.OPEN) opened();
  if (reusable && buffered.length) queueMicrotask(() => {
    for (const payload of buffered) {
      try { handleIncomingMessage(JSON.parse(payload) as MainToRendererMessage); }
      catch (error) { console.error("[electron-stub] failed to parse early IPC message", error); }
    }
  });
}

function enqueueMessage(message: RendererToMainMessage): void {
  outboundQueue.push(message);
  ensureSocket();
  flushOutboundQueue();
}

function nextRequestId(): string {
  requestCounter += 1;
  return `ipc_bridge_${requestCounter}`;
}

function invokeMain(channel: string, args: unknown[]): Promise<unknown> {
  const requestId = nextRequestId();
  return new Promise((resolve, reject) => {
    pendingInvokes.set(requestId, { resolve, reject });
    enqueueMessage({
      type: "ipc-renderer-invoke",
      requestId,
      channel,
      args,
    });
  });
}

function addIpcListener(channel: string, listener: IpcListener): void {
  const listeners = rendererListeners.get(channel) ?? new Set<IpcListener>();
  listeners.add(listener);
  rendererListeners.set(channel, listeners);
}

function shouldCloseSidebarForMemoryPath(path: string): boolean {
  return (
    path === "/" ||
    path.startsWith("/local/") ||
    path === "/skills" ||
    path === "/automations"
  );
}

export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function isUnhandledAddWorkspaceRootOptionMessage(value: unknown): value is {
  root?: unknown;
  type: "electron-add-new-workspace-root-option";
} {
  return (
    isRecord(value) &&
    value.type === "electron-add-new-workspace-root-option" &&
    typeof value.root !== "string"
  );
}

function isOpenInBrowserMessage(value: unknown): value is {
  type: "open-in-browser";
  url: string;
} {
  return (
    isRecord(value) &&
    value.type === "open-in-browser" &&
    typeof value.url === "string"
  );
}

function requestWorkspaceDirectoryEntries(
  directoryPath: string | null,
): Promise<WorkspaceDirectoryEntries> {
  const requestId = nextRequestId();
  return new Promise((resolve, reject) => {
    pendingDirectoryEntries.set(requestId, { resolve, reject });
    enqueueMessage({
      type: "workspace-directory-entries-request",
      requestId,
      directoryPath,
      directoriesOnly: true,
    });
  });
}

const themeMediaQuery = matchMedia("(prefers-color-scheme: dark)");
// The desktop preload caches the initial system setting and waits for an IPC
// event. Respect the renderer's own explicit Light/Dark preference.
function systemTheme() {
  const theme = sessionStorage.getItem("solnext.systemTheme");
  return theme === "dark" || theme === "light" ? theme : themeMediaQuery.matches ? "dark" : "light";
}
const updateSystemTheme = () => emitRendererEvent("codex_desktop:system-theme-variant-updated", [systemTheme()]);
themeMediaQuery.addEventListener("change",updateSystemTheme);
window.addEventListener("solnext-theme-change",updateSystemTheme);
const mobileMediaQuery = matchMedia("(max-width: 768px)");
const initialSidebarState = !mobileMediaQuery.matches;
const electronShim = (window.__ELECTRON_SHIM__ ??= {});
const buildFlavor: "prod" | "dev" | "agent" | string = "prod";

Object.assign(globalThis, {
  process: {
    arch: "arm64",
    argv: [],
    env: {},
    platform: "darwin",
    versions: {
      electron: "41.2.0",
    },
  },
});

electronShim.overrideAdapter = { getGateOverride() { return null; } };

const initialRoute = mapBrowserPathToInitialRoute(
  window.location.pathname,
  window.location.search,
);
electronShim.initialRoute = initialRoute.memoryPath;

if (initialRoute.browserPath) {
  window.history.pushState(undefined, "", initialRoute.browserPath);
}

electronShim.initialSidebarState = initialSidebarState;
electronShim.onMemoryNavigationChanged = (navigation) => {
  const path = navigation.location.pathname;
  if (
    navigation.action !== "POP" &&
    mobileMediaQuery.matches &&
    shouldCloseSidebarForMemoryPath(path)
  ) {
    electronShim.closeSidebar?.();
  }

  const browserPath = mapMemoryPathToBrowserPath(path);
  if (browserPath == null) {
    return;
  }

  if (browserPath.titleChange) {
    document.title = browserPath.titleChange;
  }

  if (window.location.pathname === browserPath.path) {
    window.history.replaceState(undefined, "", browserPath.path);
    return;
  }

  window.history.pushState(undefined, "", browserPath.path);
};

export const ipcRenderer = {
  invoke(channel: string, ...args: unknown[]): Promise<unknown> {
    if (channel === "codex_desktop:message-from-view" && args.length === 1) {
      const message = args[0];
      if (isRecord(message) && message.type === "open-config-toml" &&
          sessionStorage.getItem("codex.mobile")) {
        return import("./config-editor").then(({ openConfigEditor }) =>
          openConfigEditor(command => invokeMain("solnext:config-toml", [command])),
        );
      }
      if (isRecord(message) && (message.type === "browser-sidebar-sync" || message.type === "browser-sidebar-command")) {
        const handled = window.solnextBrowser?.handle(message, (state) => {
          emitRendererEvent("codex_desktop:message-for-view", [{ ...state, type: "browser-sidebar-state" }]);
        });
        if (handled) return Promise.resolve();
      }
      if (isOpenInBrowserMessage(args[0]) && !sessionStorage.getItem("codex.mobile")) {
        window.open(args[0].url, "_blank", "noopener,noreferrer");
      }

      if (isLocalFilePickerMessage(args[0])) {
        return handleLocalFilePickerMessage(args[0]);
      }

      if (
        isRecord(args[0]) &&
        args[0].type === "electron-pick-workspace-root-option"
      ) {
        return openSelectWorkspaceRootDialog({
          listDirectory: requestWorkspaceDirectoryEntries,
          mode: "pick",
        }).then((root) => {
          if (root) {
            emitRendererEvent("codex_desktop:message-for-view", [
              { type: "workspace-root-option-picked", root },
            ]);
          }
        });
      }

      if (isUnhandledAddWorkspaceRootOptionMessage(args[0])) {
        const message = args[0];
        return openSelectWorkspaceRootDialog({
          listDirectory: requestWorkspaceDirectoryEntries,
        }).then((root) => {
          if (!root) {
            return undefined;
          }

          return invokeMain(channel, [{ ...message, root }]);
        });
      }
    }

    return invokeMain(channel, args);
  },
  on(channel: string, listener: IpcListener): unknown {
    addIpcListener(channel, listener);
    return this;
  },
  once(channel: string, listener: IpcListener): unknown {
    const wrapped: IpcListener = (event, ...args) => {
      this.removeListener(channel, wrapped);
      listener(event, ...args);
    };
    addIpcListener(channel, wrapped);
    return this;
  },
  addListener(channel: string, listener: IpcListener): unknown {
    addIpcListener(channel, listener);
    return this;
  },
  removeListener(channel: string, listener: IpcListener): unknown {
    rendererListeners.get(channel)?.delete(listener);
    return this;
  },
  off(channel: string, listener: IpcListener): unknown {
    return this.removeListener(channel, listener);
  },
  send(channel: string, ...args: unknown[]): void {
    enqueueMessage({
      type: "ipc-renderer-send",
      channel,
      args,
    });
  },
  postMessage(
    channel: string,
    message: unknown,
    transfer?: Transferable[],
  ): void {
    if (transfer && transfer.length > 0) {
      const portIds = transfer.map((transferable) => {
        if (!(transferable instanceof MessagePort)) {
          throw new TypeError(
            "Only MessagePort transfers are supported by the browser IPC bridge.",
          );
        }

        const portId = `message_port_${nextRequestId()}`;
        messagePorts.set(portId, transferable);
        transferable.addEventListener("message", (event) => {
          enqueueMessage({
            type: "message-port-message",
            portId,
            data: event.data,
          });
        });
        transferable.addEventListener("messageerror", () => {
          messagePorts.delete(portId);
          enqueueMessage({ type: "message-port-close", portId });
        });
        transferable.start();
        return portId;
      });

      enqueueMessage({
        type: "ipc-renderer-post-message",
        channel,
        message,
        portIds,
      });
      return;
    }

    enqueueMessage({
      type: "ipc-renderer-send",
      channel,
      args: [message],
    });
  },
  sendSync(channel: string, ..._args: unknown[]): unknown {
    if (channel === "codex_desktop:get-preload-bootstrap-info") {
      const widthDip = Math.max(1, Math.round(window.screen?.width || 1440));
      const heightDip = Math.max(1, Math.round(window.screen?.height || 900));
      const dpr = window.devicePixelRatio;
      const scaleFactor = Number.isFinite(dpr) && dpr > 0 ? dpr : 2;
      return {
        buildFlavor,
        displays: [{ widthDip, heightDip, scaleFactor }],
        sentryInitOptions: {
          codexAppSessionId: "42626fde-7064-471f-b44d-b1a7ad849c7f",
          buildFlavor,
          buildNumber: null,
          appVersion: __CODEX_APP_VERSION__,
          enabled: false,
          initialDesktopTraceSampleRate: 0,
        },
        networkOnlineKey: undefined,
        initialAppearance: {
          systemThemeVariant: systemTheme(),
          accents: undefined,
          contrastVariant: undefined,
          reducedMotionPreference: "system",
          opaqueWindowSurfaceEnabled: false,
        },
        initialSwitchStatus: null,
      };
    }

    if (channel === "codex_desktop:record-meeting-click") {
      return undefined;
    }

    if (channel === "codex_desktop:read-dragged-image") {
      return null;
    }

    if (channel === "codex_desktop:start-file-drag") {
      return false;
    }

    if (channel === "codex_desktop:get-sentry-init-options") {
      return {
        codexAppSessionId: "42626fde-7064-471f-b44d-b1a7ad849c7f",
        buildFlavor,
        buildNumber: null,
        appVersion: __CODEX_APP_VERSION__,
        enabled: false,
      };
    }

    if (channel === "codex_desktop:get-build-flavor") {
      return buildFlavor;
    }

    if (channel === "codex_desktop:get-uses-owl-app-shell") {
      return false;
    }

    if (channel === "codex_desktop:get-shared-object-snapshot") {
      return {
        host_config: { id: "local", display_name: "Local", kind: "local" },
        remote_ssh_connections: [],
        remote_wsl_connections: [],
        remote_control_connections_state: {
          available: false,
          accessRequired: false,
          authRequired: false,
          clientAuthorized: false,
        },
        local_remote_control_client_id: null,
        pending_worktrees: [],
      };
    }

    if (channel === "codex_desktop:get-initial-sidebar-bootstrap") {
      return null;
    }

    if (channel === "codex_desktop:get-system-theme-variant") {
      return systemTheme();
    }

    return unimplemented("ipcRenderer.sendSync");
  },
};

ensureSocket();
window.addEventListener("online", () => {
  if (reconnectTimeoutId !== null) clearTimeout(reconnectTimeoutId);
  reconnectTimeoutId = null;
  reconnectAttempts = 0;
  ensureSocket();
});

export const contextBridge = {
  exposeInMainWorld(_key: string, _api: unknown): void {
    Reflect.set(window, _key, _api);
  },
};

export const webUtils = {
  getPathForFile(file: File): string | null {
    return getUploadedFilePath(file);
  },
};

Reflect.set(window, "__OPENBLUE_NATIVE_COMPAT__", adaptNativeFileServices);
installNativeFileTransfer();

// Preserve Codex's link policy (including changes made under Browser settings).
// The desktop decides between toggle-browser-panel and the system browser.
window.addEventListener("codex-follow-link", (event) => {
  if (!sessionStorage.getItem("codex.mobile")) return;
  const url = (event as CustomEvent<unknown>).detail;
  if (typeof url !== "string" || url.length > 8192 || !/^https?:\/\//i.test(url)) return;
  void ipcRenderer.invoke("codex_desktop:message-from-view", {
    type: "open-in-browser", url, initiator: "open_in_browser_bridge", source: "manual",
  }).catch(() => window.dispatchEvent(new CustomEvent("solnext-file-transfer-error", {
    detail: "无法打开网页，请检查连接后重试",
  })));
});

Object.assign(globalThis, {
  __mobileOpenConfig(file: {path?: unknown; hostId?: string; cwd?: string | null}) {
    // The IPC is deliberately pathless. Never pass a workspace file name to
    // the private settings editor or accept files from remote environments.
    if (!sessionStorage.getItem("codex.mobile") || file.cwd != null ||
        (file.hostId != null && file.hostId !== "local") || typeof file.path !== "string" ||
        !file.path.endsWith("/.codex/config.toml") ||
        !document.querySelector('[data-settings-panel-slug="agent"][aria-current="page"]')) return false;
    void ipcRenderer.invoke("codex_desktop:message-from-view", {type:"open-config-toml"});
    return true;
  },
});
