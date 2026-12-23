import { afterEach, beforeEach, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, realpathSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { app, BrowserWindow, dialog, Notification, session, shell } from "../codex-web/src/server/electron";
import { mobileDirectory } from "../codex-web/src/server/mobile-directories";
import { safeDeviceFilePath, safeWorkspacePath } from "../codex-web/src/server/mobile-transport";

const bridge = (globalThis as any).__codexElectronIpcBridge;
let base: string, workspace: string, shared: string;
let savedEnv: Record<string, string | undefined>;
let sendToRenderer: unknown;
beforeEach(() => {
  savedEnv = Object.fromEntries(["CODEX_WEB_WORKSPACE", "SOL_MOBILE", "SOL_MOBILE_STORAGE"]
    .map(key => [key, process.env[key]]));
  sendToRenderer = bridge.sendToRenderer;
  base = realpathSync(mkdtempSync(join(tmpdir(), "settings-picker-")));
  workspace = join(base, "me");
  shared = join(base, "storage");
  mkdirSync(workspace);
  mkdirSync(join(shared, "Documents"), { recursive: true });
  process.env.CODEX_WEB_WORKSPACE = workspace;
  process.env.SOL_MOBILE = "1";
  process.env.SOL_MOBILE_STORAGE = "0";
});
afterEach(() => {
  for (const win of BrowserWindow.getAllWindows()) win.destroy();
  bridge.sendToRenderer = sendToRenderer;
  for (const [key, value] of Object.entries(savedEnv)) {
    if (value === undefined) delete process.env[key];
    else process.env[key] = value;
  }
  rmSync(base, { recursive: true, force: true });
});

test("shared storage is probed live and unrestricted phone directories are browsable", async () => {
  const deviceRoot = "/";
  for (const grant of ["0", undefined]) {
    if (grant == null) delete process.env.SOL_MOBILE_STORAGE;
    else process.env.SOL_MOBILE_STORAGE = grant;
    expect((await mobileDirectory(null, [shared])).roots).toEqual({ workspace, shared, device: deviceRoot });
    expect((await mobileDirectory(shared, [shared])).resolvedPath).toBe(shared);
  }
  const file = join(base, "not-a-directory");
  writeFileSync(file, "hello");
  expect((await mobileDirectory(null, [file])).roots.shared).toBeNull();
  const docs = join(shared, "Documents");
  expect(await mobileDirectory(docs, [file, shared])).toEqual({
    resolvedPath: docs, rootPath: deviceRoot, roots: { workspace, shared, device: deviceRoot },
  });
  expect(await safeDeviceFilePath(file)).toBe(file);
  await expect(safeDeviceFilePath(docs)).rejects.toThrow("Not a file");
  await expect(safeWorkspacePath(docs)).rejects.toThrow("Outside workspace");
  rmSync(shared, { recursive: true });
  expect((await mobileDirectory(null, [shared])).roots.shared).toBeNull();
});

test("Android storage aliases and external device directories resolve freely while rejecting invalid paths", async () => {
  const alias = join(base, "sdcard");
  const other = workspace + "-other";
  mkdirSync(other);
  symlinkSync(shared, alias);
  const list = (name: string) => mobileDirectory(name, [alias, shared]);
  expect((await list(join(alias, "Documents"))).resolvedPath).toBe(join(shared, "Documents"));
  expect((await list(workspace)).rootPath).toBe("/");
  expect((await list(other)).resolvedPath).toBe(other);
  expect((await list(shared + "/../me-other")).resolvedPath).toBe(other);
  for (const bad of [".", join(base, "does-not-exist")]) {
    await expect(list(bad)).rejects.toThrow();
  }
});

test("settings picker accepts only replies from its requesting renderer and rechecks the path", async () => {
  const first = new BrowserWindow();
  const second = new BrowserWindow();
  let requestId: string;
  bridge.sendToRenderer = (id: number, { channel, args }: any) => {
    expect(id).toBe(first.webContents.id);
    expect(channel).toBe("solnext:pick-directory");
    requestId = args[0];
  };
  const reply = (windowId: number, path: string | null, id = requestId) =>
    bridge.handleRendererSend("solnext:directory-result", [id, path], windowId);
  const pick = () => dialog.showOpenDialog(first, { properties: ["openDirectory", "createDirectory"] });
  const result = pick();
  reply(second.id, null);
  reply(first.id, null, "stale");
  reply(first.id, workspace);
  expect(await result).toEqual({ canceled: false, filePaths: [workspace] });
  const sharedPick = pick();
  reply(first.id, shared);
  expect(await sharedPick).toEqual({ canceled: false, filePaths: [shared] });
  const rejected = pick();
  reply(first.id, join(base, "missing-dir"));
  await expect(rejected).rejects.toThrow();
  const canceled = pick();
  reply(first.id, null);
  expect(await canceled).toEqual({ canceled: true, filePaths: [] });
  const closed = pick();
  first.destroy();
  expect(await closed).toEqual({ canceled: true, filePaths: [] });
});

test("a desktop-only confirmation cannot silently select its primary action", async () => {
  const options = { buttons: ["Apply", "Cancel"], defaultId: 0 };
  expect(await dialog.showMessageBox({}, { ...options, cancelId: 1 })).toEqual({ response: 1 });
  expect(await dialog.showMessageBox(options)).toEqual({ response: -1 });
  expect(await dialog.showMessageBox({ ...options, cancelId: 4 })).toEqual({ response: -1 });
  process.env.SOL_MOBILE = "0";
  expect(await dialog.showMessageBox(options)).toEqual({ response: 0 });
});

test("external links only go to the focused connected mobile window, including show:false", async () => {
  const first = new BrowserWindow({ show: false });
  const second = new BrowserWindow({ show: false });
  const events: unknown[] = [];
  bridge.sendToRenderer = (id: number, msg: any) => events.push([id, msg.channel, msg.args]);
  const url = "https://example.org/docs?a=1#top";
  await expect(shell.openExternal(url)).rejects.toThrow();
  for (const win of [first, second]) bridge.handleRendererSend("ready", [], win.id);
  await shell.openExternal(url);
  first.focus();
  await shell.openExternal("http://example.org");
  for (const bad of ["file:///tmp/demo", "content://docs", "javascript:alert(1)", "https:///bad",
    "http://localhost/", "http://127.1", "https://user@example.org/", "https://example.org\n"]) {
    await expect(shell.openExternal(bad)).rejects.toThrow();
  }
  first.hide();
  await expect(shell.openExternal(url)).rejects.toThrow();
  expect(events).toEqual([
    [second.webContents.id, "solnext:external-link", [url]],
    [first.webContents.id, "solnext:external-link", ["http://example.org"]],
  ]);
});

test("message boxes use explicit choices, window-bound replies and cancel on back or disconnect", async () => {
  const first = new BrowserWindow({ show: false });
  const other = new BrowserWindow({ show: false });
  bridge.handleRendererSend("ready", [], first.id);
  first.focus();
  let id = "";
  let payload: any;
  bridge.sendToRenderer = (windowId: number, msg: any) => {
    expect(windowId).toBe(first.webContents.id);
    expect(msg.channel).toBe("solnext:confirm");
    [id, payload] = msg.args;
  };
  const options = { message: "保存修改？", detail: "只修改此账户", buttons: ["保存", "保留草稿", "取消"],
    cancelId: 2, defaultId: 0, checkboxLabel: "记住选择" };
  const reply = (windowId: number, choice: unknown, request = id) =>
    bridge.handleRendererSend("solnext:confirm-result", [request, choice, true], windowId);
  const selected = dialog.showMessageBox(first, options);
  expect(payload.buttons).toEqual(options.buttons);
  expect(payload.detail).toBe(options.detail);
  reply(other.id, 0);
  reply(first.id, 0, "stale");
  reply(first.id, 1);
  expect(await selected).toEqual({ response: 1, checkboxChecked: true });
  for (const response of [null, false, -1, 3, "0"]) {
    const next = dialog.showMessageBox(options);
    reply(first.id, response);
    expect(await next).toEqual({ response: 2 });
  }
  const pending = dialog.showMessageBox(options);
  first.destroy();
  expect(await pending).toEqual({ response: 2 });
});

test("diagnostics report real host memory and no desktop-only capabilities", async () => {
  const win = new BrowserWindow();
  const [host] = app.getAppMetrics() as any[];
  expect(host.pid).toBe(process.pid);
  expect(host.memory.workingSetSize).toBeGreaterThan(0);
  expect(win.webContents.getProcessMemoryInfo).toBeUndefined();
  expect(Object.entries(app.getGPUFeatureStatus())).toEqual([]);
  expect(app.isRuntimeFeatureEnabled("desktop-only")).toBe(false);
  expect(Notification.isSupported()).toBe(false);
  await expect(session.defaultSession.loadExtension("/no-extension")).rejects.toThrow();
});
