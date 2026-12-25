#!/usr/bin/env node

declare global {
  var __CODEX_SHIM_VALUES__: {
    version: string;
  };
}

import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { parseArgs as parseCliArgs } from "node:util";
import type { WebSocket } from "ws";
import { openMobileTransport } from "./mobile-transport";
import { MobileDeltaCoalescer } from "./mobile-delta-coalescer";
import { mobileDirectory } from "./mobile-directories";
import { installModuleAliasHook } from "./module";

type ServerOptions = {
  host: string;
  port: number;
};

type RendererToMainMessage =
  | {
      type: "ipc-renderer-invoke";
      requestId: string;
      channel: string;
      args: unknown[];
      sourceUrl: string;
    }
  | {
      type: "ipc-renderer-send";
      channel: string;
      args: unknown[];
      sourceUrl: string;
    }
  | {
      type: "ipc-renderer-post-message";
      channel: string;
      message: unknown;
      portIds: string[];
      sourceUrl?: string;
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

type WorkspaceDirectoryEntry = {
  name: string;
  path: string;
  type: "directory" | "file";
};

type WorkspaceDirectoryEntries = {
  directoryPath: string;
  parentPath: string | null;
  entries: WorkspaceDirectoryEntry[];
  roots?: { workspace: string; shared: string | null; device?: string };
};

type MessagePortListener = (...args: unknown[]) => void;

type BridgedMessagePort = {
  close: () => void;
  off?: (event: string, listener: MessagePortListener) => unknown;
  on: (event: string, listener: MessagePortListener) => unknown;
  once?: (event: string, listener: MessagePortListener) => unknown;
  postMessage: (message: unknown, transfer?: BridgedMessagePort[]) => void;
  start: () => void;
};

type SocketPortBinding = {
  receiveMessage: (data: unknown) => void;
  disconnect: () => void;
};

class WebSocketMessagePort implements BridgedMessagePort {
  private closed = false;
  private readonly pendingMessages: unknown[] = [];
  private readonly listeners = new Map<string, Set<MessagePortListener>>();

  constructor(
    private readonly portId: string,
    private readonly sendToRenderer: (message: MainToRendererMessage) => void,
    private readonly onClosed: () => void,
  ) {}

  on(event: string, listener: MessagePortListener): this {
    const listeners = this.listeners.get(event) ?? new Set();
    listeners.add(listener);
    this.listeners.set(event, listeners);
    if (event === "message") {
      for (const data of this.pendingMessages.splice(0)) {
        this.receiveMessage(data);
      }
    }

    return this;
  }

  once(event: string, listener: MessagePortListener): this {
    const wrapped: MessagePortListener = (...args) => {
      this.off(event, wrapped);
      listener(...args);
    };
    return this.on(event, wrapped);
  }

  off(event: string, listener: MessagePortListener): this {
    this.listeners.get(event)?.delete(listener);
    return this;
  }

  removeListener(event: string, listener: MessagePortListener): this {
    return this.off(event, listener);
  }

  postMessage(data: unknown): void {
    if (this.closed) {
      return;
    }
    this.sendToRenderer({
      type: "message-port-message",
      portId: this.portId,
      data,
    });
  }

  start(): void {}

  close(): void {
    if (!this.markClosed()) {
      return;
    }
    this.sendToRenderer({
      type: "message-port-close",
      portId: this.portId,
    });
    this.emit("close");
  }

  receiveMessage(data: unknown): void {
    if (this.closed) {
      return;
    }
    const listeners = this.listeners.get("message");
    if (!listeners || listeners.size === 0) {
      this.pendingMessages.push(data);
      return;
    }
    for (const listener of listeners) {
      listener({ data });
    }
  }

  disconnect(): void {
    if (!this.markClosed()) {
      return;
    }
    this.emit("close");
  }

  private emit(event: string, ...args: unknown[]): void {
    for (const listener of this.listeners.get(event) ?? []) {
      listener(...args);
    }
  }

  private markClosed(): boolean {
    if (this.closed) {
      return false;
    }
    this.closed = true;
    this.pendingMessages.length = 0;
    this.onClosed();
    return true;
  }
}

function workspaceDirectoryEntryTypeRank(
  entry: WorkspaceDirectoryEntry,
): number {
  return entry.type === "directory" ? 0 : 1;
}

function workspaceDirectoryEntryHiddenRank(
  entry: WorkspaceDirectoryEntry,
): number {
  return entry.name.startsWith(".") ? 1 : 0;
}

function compareWorkspaceDirectoryEntries(
  left: WorkspaceDirectoryEntry,
  right: WorkspaceDirectoryEntry,
): number {
  return (
    workspaceDirectoryEntryTypeRank(left) -
      workspaceDirectoryEntryTypeRank(right) ||
    workspaceDirectoryEntryHiddenRank(left) -
      workspaceDirectoryEntryHiddenRank(right) ||
    left.name.localeCompare(right.name)
  );
}

type RendererWindow = {
  id: number;
  webContents: { id: number };
  destroy: () => void;
};

type IpcMainBridgeState = {
  setRendererWindowFactory?: (factory: () => Promise<RendererWindow>) => void;
  sendToRenderer?: (
    webContentsId: number,
    message: MainToRendererMessage,
  ) => void;
  postMessageToRenderer?: (
    webContentsId: number,
    channel: string,
    message: unknown,
    ports: BridgedMessagePort[],
  ) => void;
  handleRendererInvoke?: (
    channel: string,
    args: unknown[],
    windowId: number,
  ) => Promise<unknown>;
  handleRendererPostMessage?: (
    channel: string,
    message: unknown,
    ports: BridgedMessagePort[],
    windowId: number,
  ) => void;
  handleRendererSend?: (
    channel: string,
    args: unknown[],
    windowId: number,
  ) => void;
  getAvatarOverlayWindow?: () => RendererWindow | null;
  markAvatarOverlayReady?: (windowId: number) => void;
};

function printUsage(): void {
  console.log(
    [
      "Usage:",
      "  server [--host <host>] [--port <port>]",
      "",
      "Defaults:",
      "  --host 127.0.0.1",
      "  --port 8214",
      "",
      "Examples:",
      "  yarn server",
      "  yarn server --port 9000",
    ].join("\n"),
  );
}

function parsePort(raw: string): number {
  const parsed = Number(raw);
  if (!Number.isInteger(parsed) || parsed <= 0 || parsed > 65535) {
    throw new Error(`Invalid port: ${raw}`);
  }
  return parsed;
}

function parseServerArgs(args: string[]): ServerOptions {
  const parsed = parseCliArgs({
    args,
    allowPositionals: false,
    options: {
      help: {
        short: "h",
        type: "boolean",
      },
      host: {
        type: "string",
      },
      port: {
        type: "string",
      },
    },
    strict: true,
  });

  if (parsed.values.help) {
    printUsage();
    process.exit(0);
  }

  return {
    host: parsed.values.host ?? "127.0.0.1",
    port: parsed.values.port ? parsePort(parsed.values.port) : 8214,
  };
}

function getIpcMainBridgeState(): IpcMainBridgeState {
  const globals = globalThis as typeof globalThis & {
    __codexElectronIpcBridge?: IpcMainBridgeState;
  };
  if (!globals.__codexElectronIpcBridge) {
    globals.__codexElectronIpcBridge = {};
  }
  return globals.__codexElectronIpcBridge;
}

function errorMessage(error: unknown): string {
  if (error instanceof Error) {
    return error.stack ?? error.message;
  }
  return String(error);
}

async function getWorkspaceDirectoryEntries({
  directoryPath,
  directoriesOnly,
}: {
  directoryPath: string | null;
  directoriesOnly: boolean;
}): Promise<WorkspaceDirectoryEntries> {
  const requestedPath = directoryPath || process.env.CODEX_WEB_WORKSPACE || os.homedir();
  const mobile = process.env.SOL_MOBILE === "1" ? await mobileDirectory(directoryPath) : null;
  const resolvedPath = mobile?.resolvedPath ?? path.resolve(requestedPath);
  const stat = await fs.stat(resolvedPath);
  if (!stat.isDirectory()) {
    throw new Error(`Directory not found: ${requestedPath}`);
  }

  const entries = (await fs.readdir(resolvedPath, { withFileTypes: true }))
    .flatMap((entry): WorkspaceDirectoryEntry[] => {
      const type = entry.isDirectory() ? "directory" : "file";
      if (directoriesOnly && type !== "directory") {
        return [];
      }

      return [
        {
          name: entry.name,
          path: path.join(resolvedPath, entry.name),
          type,
        },
      ];
    })
    .sort(compareWorkspaceDirectoryEntries);

  const rootPath = mobile?.rootPath ?? path.parse(resolvedPath).root;
  const parentPath =
    resolvedPath === rootPath ? null : path.dirname(resolvedPath);

  return {
    directoryPath: resolvedPath,
    parentPath,
    entries,
    roots: mobile?.roots,
  };
}

function ensureElectronLikeProcessContext(): void {
  process.env.BUILD_FLAVOR = "prod";

  const versions = process.versions as NodeJS.ProcessVersions & {
    electron?: string;
  };
  if (!versions.electron) {
    Object.defineProperty(versions, "electron", {
      value: "41.2.0",
      configurable: true,
      enumerable: true,
      writable: false,
    });
  }

  const processWithElectronFields = process as NodeJS.Process & {
    getSystemVersion?: () => string;
    resourcesPath?: string;
    type?: string;
  };
  const systemVersion =
    process.platform === "darwin"
      ? execFileSync("/usr/bin/sw_vers", ["-productVersion"], {
          encoding: "utf8",
        }).trim()
      : os.release();
  processWithElectronFields.getSystemVersion ??= () => systemVersion;
  processWithElectronFields.resourcesPath ??= path.resolve(
    __dirname,
    "../../scratch/asar",
  );
  processWithElectronFields.type ??= "browser";
}

async function openDesktopTransport() {
  const { WebSocketServer } = await import("ws");
  const Fastify = (await import("fastify")).default;
  const fastifyMultipart = (await import("@fastify/multipart")).default;
  const fastifyStatic = (await import("@fastify/static")).default;
  const app = Fastify({ logger: false });
  const websocketServer = new WebSocketServer({ noServer: true });

  await app.register(fastifyMultipart, {
    limits: {
      fileSize: 100 * 1024 * 1024,
      files: 20,
    },
  });

  const uploadRoot = process.env.CODEX_WEB_UPLOAD_ROOT || await fs.mkdtemp(path.join(os.tmpdir(), "codex-web-uploads-"));
  await fs.mkdir(uploadRoot, { recursive: true, mode: 0o700 });

  app.post("/__backend/upload", async (request, reply) => {
    if (!request.isMultipart()) {
      return reply.code(400).send({ error: "expected multipart upload body" });
    }

    const files = await Array.fromAsync(
      (async function* () {
        for await (const part of request.files()) {
          const label = part.filename?.trim() || "upload";

          const uploadedPath = path.join(uploadRoot, randomUUID() + "-" + path.basename(label).replace(/[^\p{L}\p{N}._-]/gu, "_").slice(-100));

          await fs.writeFile(uploadedPath, await part.toBuffer());

          yield {
            label,
            path: uploadedPath,
            fsPath: uploadedPath,
          };
        }
      })(),
    );

    return reply.send({ files });
  });

  await app.register(fastifyStatic, {
    root: "/",
    prefix: "/@fs/",
    decorateReply: false,
  });

  await app.register(fastifyStatic, {
    root: path.resolve(__dirname, "../../scratch/asar/webview"),
    prefix: "/",
  });

  app.get("/", async (_request, reply) => {
    return reply.sendFile("index.html");
  });

  app.setNotFoundHandler((request, reply) => {
    if (request.url.startsWith("/@fs/")) {
      return reply.code(404).send({ error: "Not Found" });
    }

    if (request.method === "GET") {
      return reply.sendFile("index.html");
    }
    return reply.code(404).send({ error: "Not Found" });
  });

  app.server.on("upgrade", (request, socket, head) => {
    const requestUrl = request.url ?? "/";
    const host = request.headers.host ?? "localhost";
    const url = new URL(requestUrl, `http://${host}`);
    if (url.pathname !== "/__backend/ipc") {
      socket.destroy();
      return;
    }

    websocketServer.handleUpgrade(request, socket, head, (upgradedSocket) => {
      websocketServer.emit("connection", upgradedSocket, request);
    });
  });


  return { websocketServer, listen: (options: ServerOptions) => app.listen(options) };
}

async function startIpcBridgeServer(options: ServerOptions): Promise<void> {
  const bridgeState = getIpcMainBridgeState();
  const transport = process.env.SOL_MOBILE === "1" ? openMobileTransport() : await openDesktopTransport();
  const websocketServer = transport.websocketServer;
  const rendererSockets = new Map<
    number,
    {
      socket: WebSocket;
      messagePorts: Map<string, SocketPortBinding>;
    }
  >();

  const rendererWindowFactory = new Promise<() => Promise<RendererWindow>>(
    (resolve) => {
      bridgeState.setRendererWindowFactory = resolve;
    },
  );
  rendererWindowFactory.then(() => console.log("SOL_WINDOW_READY"));
  const emitToSocket = (webContentsId: number, message: MainToRendererMessage): void => {
    const socket = rendererSockets.get(webContentsId)?.socket;
    if (socket?.readyState === 1) {
      socket.send(JSON.stringify(message));
    }
  };
  const deltaCoalescer =
    process.env.SOL_MOBILE === "1"
      ? new MobileDeltaCoalescer<MainToRendererMessage>(emitToSocket)
      : null;
  bridgeState.sendToRenderer = (webContentsId, message): void => {
    if (deltaCoalescer) {
      deltaCoalescer.send(webContentsId, message);
      return;
    }
    emitToSocket(webContentsId, message);
  };
  bridgeState.postMessageToRenderer = (
    webContentsId,
    channel,
    message,
    ports,
  ): void => {
    const entry = rendererSockets.get(webContentsId);
    if (!entry || entry.socket.readyState !== 1) {
      for (const port of ports) {
        port.close();
      }
      return;
    }
    const { socket, messagePorts } = entry;
    const portIds: string[] = [];
    for (const port of ports) {
      const portId = `main_port_${randomUUID()}`;
      portIds.push(portId);
      let closed = false;
      const cleanup = () => {
        if (closed) return;
        closed = true;
        messagePorts.delete(portId);
      };
      messagePorts.set(portId, {
        receiveMessage: (data) => {
          if (!closed) {
            port.postMessage(data);
          }
        },
        disconnect: () => {
          if (closed) return;
          cleanup();
          port.close();
        },
      });
      port.on("message", (event: unknown) => {
        if (closed || socket.readyState !== 1) return;
        const data = (event as { data?: unknown })?.data;
        bridgeState.sendToRenderer?.(webContentsId, {
          type: "message-port-message",
          portId,
          data,
        });
      });
      port.on("close", () => {
        if (closed) return;
        cleanup();
        if (socket.readyState === 1) {
          bridgeState.sendToRenderer?.(webContentsId, {
            type: "message-port-close",
            portId,
          });
        }
      });
    }
    bridgeState.sendToRenderer?.(webContentsId, {
      type: "ipc-main-post-message",
      channel,
      message,
      portIds,
    });
    for (const port of ports) {
      port.start();
    }
  };

  websocketServer.on("connection", (socket) => {
    const isAvatarOverlaySocket =
      (socket as unknown as { role?: string }).role === "avatar-overlay";
    let rendererWindow: RendererWindow | undefined;
    const messagePorts = new Map<string, SocketPortBinding>();
    // Each primary tab creates a registered app view; the official /avatar-overlay
    // iframe binds directly to the main process's existing avatarOverlay BrowserWindow.
    const rendererReady = (async () => {
      if (isAvatarOverlaySocket) {
        for (let attempt = 0; attempt < 60 && socket.readyState === 1; attempt++) {
          const overlayWin = bridgeState.getAvatarOverlayWindow?.();
          if (overlayWin) {
            const existing = rendererSockets.get(overlayWin.webContents.id);
            if (existing && existing.socket !== socket && existing.socket.readyState === 1) {
              try {
                existing.socket.close(1000, "Avatar overlay reassigned");
              } catch {}
            }
            rendererWindow = overlayWin;
            rendererSockets.set(overlayWin.webContents.id, { socket, messagePorts });
            bridgeState.markAvatarOverlayReady?.(overlayWin.id);
            return overlayWin;
          }
          await new Promise((resolve) => setTimeout(resolve, 50));
        }
        if (socket.readyState === 1) socket.close(1000, "Avatar overlay closed");
        return undefined;
      }
      const createWindow = await rendererWindowFactory;
      if (socket.readyState !== 1) return undefined;
      const window = await createWindow();
      if (socket.readyState !== 1) {
        window.destroy();
        return undefined;
      }
      rendererWindow = window;
      rendererSockets.set(window.webContents.id, { socket, messagePorts });
      return window;
    })().catch((error) => {
      console.error("[ipc-bridge] failed to create renderer window", error);
      socket.close(1011, "Renderer initialization failed");
      return undefined;
    });
    const dispatchPostMessage = (
      channel: string,
      message: unknown,
      ports: WebSocketMessagePort[],
      windowId: number,
    ): void => {
      const handler = bridgeState.handleRendererPostMessage;
      if (handler) {
        handler(channel, message, ports, windowId);
        return;
      }

      console.error(
        `[ipc-bridge] no ipcMain postMessage handler for channel ${channel}`,
      );
      for (const port of ports) {
        port.close();
      }
    };

    socket.on("close", () => {
      for (const port of messagePorts.values()) {
        port.disconnect();
      }
      messagePorts.clear();
      if (rendererWindow) {
        const currentEntry = rendererSockets.get(rendererWindow.webContents.id);
        if (!currentEntry || currentEntry.socket === socket) {
          deltaCoalescer?.dispose(rendererWindow.webContents.id);
          rendererSockets.delete(rendererWindow.webContents.id);
        }
        if (!isAvatarOverlaySocket) {
          rendererWindow.destroy();
        }
      }
    });

    socket.on("message", async (rawData) => {
      const window = await rendererReady;
      if (!window || socket.readyState !== 1) return;
      let message: RendererToMainMessage;
      try {
        message = JSON.parse(String(rawData)) as RendererToMainMessage;
      } catch (error) {
        console.error("[ipc-bridge] invalid JSON payload", error);
        return;
      }

      if (message.type === "ipc-renderer-send") {
        bridgeState.handleRendererSend?.(
          message.channel,
          message.args,
          window.id,
        );
        return;
      }

      if (message.type === "ipc-renderer-post-message") {
        if (new Set(message.portIds).size !== message.portIds.length) {
          console.error("[ipc-bridge] duplicate transferred MessagePort id");
          return;
        }

        const ports = message.portIds.map((portId) => {
          const existingPort = messagePorts.get(portId);
          if (existingPort) {
            existingPort.disconnect();
          }
          const port = new WebSocketMessagePort(
            portId,
            (message) => {
              if (socket.readyState === 1) {
                socket.send(JSON.stringify(message));
              }
            },
            () => messagePorts.delete(portId),
          );
          messagePorts.set(portId, port);
          return port;
        });

        dispatchPostMessage(message.channel, message.message, ports, window.id);
        return;
      }

      if (message.type === "message-port-message") {
        messagePorts.get(message.portId)?.receiveMessage(message.data);
        return;
      }

      if (message.type === "message-port-close") {
        messagePorts.get(message.portId)?.disconnect();
        return;
      }

      if (message.type === "workspace-directory-entries-request") {
        const { requestId } = message;
        getWorkspaceDirectoryEntries(message)
          .then((result) => {
            const payload: MainToRendererMessage = {
              type: "workspace-directory-entries-result",
              requestId,
              ok: true,
              result,
            };
            if (socket.readyState === 1) {
              socket.send(JSON.stringify(payload));
            }
          })
          .catch((error) => {
            const payload: MainToRendererMessage = {
              type: "workspace-directory-entries-result",
              requestId,
              ok: false,
              errorMessage: errorMessage(error),
            };
            if (socket.readyState === 1) {
              socket.send(JSON.stringify(payload));
            }
          });
        return;
      }

      if (message.type === "ipc-renderer-invoke") {
        const { channel, requestId, args } = message;
        Promise.resolve(
          bridgeState.handleRendererInvoke?.(channel, args, window.id) ??
            Promise.reject(
              new Error(
                `[ipc-bridge] no ipcMain.handle for channel ${channel}`,
              ),
            ),
        )
          .then((result) => {
            const payload: MainToRendererMessage = {
              type: "ipc-renderer-invoke-result",
              requestId,
              ok: true,
              result,
            };
            if (socket.readyState === 1) {
              socket.send(JSON.stringify(payload));
            }
          })
          .catch((error) => {
            const payload: MainToRendererMessage = {
              type: "ipc-renderer-invoke-result",
              requestId,
              ok: false,
              errorMessage: errorMessage(error),
            };
            if (socket.readyState === 1) {
              socket.send(JSON.stringify(payload));
            }
          });
      }
    });
  });

  await transport.listen(options);
  console.log(`IPC bridge listening at ws://${options.host}:${options.port}`);

  ensureElectronLikeProcessContext();
  if (process.env.SOL_MOBILE !== "1") installModuleAliasHook();

  const packageJson = JSON.parse(
    await fs.readFile(
      path.resolve(__dirname, "../../scratch/asar/package.json"),
      "utf8",
    ),
  );

  globalThis.__CODEX_SHIM_VALUES__ = {
    version: packageJson.version,
  };

  // The upstream entrypoint initializes network policy and starts the app once.
  require(path.resolve(__dirname, "../../scratch/asar", packageJson.main));
}

async function main(args: string[]) {
  const options = process.env.SOL_MOBILE === '1' ? {host:'127.0.0.1',port:0} : parseServerArgs(args);

  await startIpcBridgeServer(options);
}

main(process.argv.slice(2));
