import { mkdirSync, mkdtempSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, expect, test } from "bun:test";
import { BrowserWindow, Menu, shell, Notification, powerSaveBlocker } from "../codex-web/src/server/electron";
import { adaptMobileBrowser, adaptMobileClipboard } from "../codex-web/src/browser/mobile-desktop";

const bridge = (globalThis as any).__codexElectronIpcBridge;
let previousMobile: string | undefined;
let sendToRenderer: unknown;
const restore: (() => void)[] = [];
function override(name: string, value: unknown) {
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, name);
  Object.defineProperty(globalThis, name, { value, configurable: true });
  restore.push(() => {
    if (descriptor) Object.defineProperty(globalThis, name, descriptor);
    else Reflect.deleteProperty(globalThis, name);
  });
}
beforeEach(() => {
  previousMobile = process.env.SOL_MOBILE;
  process.env.SOL_MOBILE = "1";
  sendToRenderer = bridge.sendToRenderer;
});
afterEach(() => {
  for (const win of BrowserWindow.getAllWindows()) win.destroy();
  bridge.sendToRenderer = sendToRenderer;
  if (previousMobile == null) delete process.env.SOL_MOBILE;
  else process.env.SOL_MOBILE = previousMobile;
  while (restore.length) restore.pop()!();
});

function connectedWindow() {
  const win = new BrowserWindow({ show: false });
  bridge.handleRendererSend("ready", [], win.id);
  return win;
}

test("desktop notifications wait for Android confirmation, ignore stale windows and never transmit content", () => {
  const previous = process.env.SOL_WEB_PARENT;
  try {
    process.env.SOL_WEB_PARENT = "1";
    const other = connectedWindow(), own = connectedWindow();
    const sent: any[] = [], lifecycle: string[] = [];
    bridge.sendToRenderer = (id: number, m: any) => sent.push([id, m.channel, ...m.args]);
    const notice = new Notification({title:"sensitive",body:"private",actions:[{text:"reply"}]});
    for (const event of ["show", "failed", "close"]) notice.on(event, () => lifecycle.push(event));
    notice.show();
    const id = sent[0][2];
    expect(sent).toEqual([[own.webContents.id, "solnext:notice", id, true]]);
    bridge.handleRendererSend("solnext:notice-result", [id, true], other.id);
    expect(lifecycle).toEqual([]);
    bridge.handleRendererSend("solnext:notice-result", [id, true], own.id);
    notice.close();
    notice.close();
    expect(lifecycle).toEqual(["show","close"]);
    expect(sent[1]).toEqual([own.webContents.id,"solnext:notice",id,false]);
    const denied = new Notification();
    denied.on("failed",()=>lifecycle.push("denied"));
    denied.show();
    bridge.handleRendererSend("solnext:notice-result",[sent[2][2],false],own.id);
    expect(lifecycle.at(-1)).toBe("denied");
  } finally {
    if(previous==null) delete process.env.SOL_WEB_PARENT;
    else process.env.SOL_WEB_PARENT = previous;
  }
});

test("overlapping display requests release once and app suspension never lights up the screen", () => {
  connectedWindow();
  const changes: boolean[] = [];
  bridge.sendToRenderer = (_:number, message:any) => changes.push(message.args[0]);
  const app = powerSaveBlocker.start("prevent-app-suspension");
  const first = powerSaveBlocker.start("prevent-display-sleep");
  const next = powerSaveBlocker.start("prevent-display-sleep");
  powerSaveBlocker.stop(app);
  powerSaveBlocker.stop(first);
  powerSaveBlocker.stop(first);
  expect(changes).toEqual([true]);
  expect(powerSaveBlocker.isStarted(next)).toBe(true);
  powerSaveBlocker.stop(next);
  expect(changes).toEqual([true, false]);
});

test("menu commits one enabled nested choice and dismisses without leaking host callbacks", () => {
  const other = connectedWindow();
  const win = connectedWindow();
  const calls: string[] = [];
  const menu = Menu.buildFromTemplate([
    { label: "Hidden", visible: false, click: () => calls.push("hidden") },
    { label: "Disabled", enabled: false, click: () => calls.push("disabled") },
    { type: "separator" },
    { label: "More", submenu: [
      { label: "Copy && paste", checked: true, accelerator: "Ctrl+C", click: () => calls.push("copy") },
      { label: "Unavailable", role: "system" },
    ] },
  ]);
  let id: string, options: any;
  bridge.sendToRenderer = (senderId: number, message: any) => {
    expect(senderId).toBe(win.webContents.id);
    expect(message.channel).toBe("solnext:menu");
    [id, options] = message.args;
  };
  menu.popup({ window: win, x: 20, y: 52, callback: () => calls.push("dismiss") });
  expect(options.x).toBe(20);
  expect(options.rows.length).toBe(3);
  expect(options.rows[0].enabled).toBe(false);
  expect(options.rows[0].index).toBeUndefined();
  expect(options.rows[1]).toEqual({ separator: true });
  const [copy, unsupported] = options.rows[2].submenu;
  expect(copy).toMatchObject({ label: "Copy & paste", checked: true, shortcut: "Ctrl+C", enabled: true });
  expect(copy.click).toBeUndefined();
  expect(unsupported.enabled).toBe(false);
  const reply = (target = win, req = id) => bridge.handleRendererSend("solnext:menu-result", [req, copy.index], target.id);
  reply(other);
  reply(win, "stale");
  expect(calls).toEqual([]);
  reply();
  reply();
  expect(calls).toEqual(["copy", "dismiss"]);
});

test("menu cancels on missing view, dismissal, out-of-date enabled state, focus loss or disconnect", () => {
  let id = "", dismissed = 0, invoked = 0;
  const win = new BrowserWindow();
  const menu = Menu.buildFromTemplate([{ label: "More", submenu: [{ label: "Save", click: () => invoked++ }] }]);
  bridge.sendToRenderer = (_: number, message: any) => { id = message.args[0]; };
  const open = () => menu.popup({window: win, callback: () => dismissed++});
  const reply = (value: unknown) => bridge.handleRendererSend("solnext:menu-result", [id, value], win.id);
  open();
  expect(dismissed).toBe(1);
  bridge.handleRendererSend("ready", [], win.id);
  for (const value of ["0", null, -1, 10, false]) {
    open();
    reply(value);
  }
  open();
  menu.items[0]!.enabled = false;
  reply(0);
  menu.items[0]!.enabled = true;
  open();
  connectedWindow();
  reply(0);
  win.focus();
  open();
  win.destroy();
  expect(invoked).toBe(0);
  expect(dismissed).toBe(9);
});

test("clipboard uses the mobile foreground WebView and returns permission errors without reporting success", async () => {
  const activation = { isActive: false };
  const page = { hidden: false, hasFocus: () => true };
  let copied = "", allowed = true, mobile = false;
  const api = {
    async writeText(value: string) {
      if (!allowed) throw new DOMException("Denied", "NotAllowedError");
      copied = value;
    },
    async readText() { return copied; },
  };
  override("sessionStorage", { getItem: () => mobile ? "present" : null });
  override("navigator", { userActivation: activation, clipboard: api });
  override("document", page);
  const original = {
    clipboard: { readText: async () => "", writeText: async (_: string) => {}, kind: "system" },
    workspaceFiles: {},
  };
  expect(adaptMobileClipboard(original)).toBe(original);
  mobile = true;
  const services = adaptMobileClipboard(original);
  expect(services.workspaceFiles).toBe(original.workspaceFiles);
  expect(services.clipboard.kind).toBe("system");
  await expect(services.clipboard.writeText("no gesture")).rejects.toThrow();
  await expect(services.clipboard.readText()).rejects.toThrow();
  activation.isActive = true;
  await services.clipboard.writeText("示例\ncopy");
  expect(await services.clipboard.readText()).toBe("示例\ncopy");
  page.hidden = true;
  await expect(services.clipboard.readText()).rejects.toThrow();
  page.hidden = false;
  allowed = false;
  await expect(services.clipboard.writeText("denied")).rejects.toThrow("Denied");
  expect(copied).toBe("示例\ncopy");
});

test("workspace reveal opens an accessible folder without exporting or executing the selected file", async () => {
  const dir = realpathSync(mkdtempSync(join(tmpdir(), "mobile-reveal-")));
  const file = join(dir, "100%25 中文 #+.txt");
  const folder = join(dir, "nested");
  try {
    writeFileSync(file, "example");
    mkdirSync(folder);
    const events: unknown[] = [];
    const win = new BrowserWindow();
    bridge.sendToRenderer = (id: number, msg: any) => events.push([id, msg.channel, msg.args]);
    expect(await shell.openPath(folder)).not.toBe("");
    bridge.handleRendererSend("ready", [], win.id);
    expect(await shell.openPath(join(folder, "missing"))).not.toBe("");
    expect(await shell.openPath("relative")).not.toBe("");
    expect(events).toEqual([]);
    shell.showItemInFolder(file);
    shell.showItemInFolder(folder);
    expect(await shell.openPath(folder)).toBe("");
    expect(await shell.openPath(file)).toBe("");
    win.hide();
    expect(await shell.openPath(file)).not.toBe("");
    expect(events).toEqual([
      [win.webContents.id, "solnext:show-folder", [dir, file]],
      [win.webContents.id, "solnext:show-folder", [dir, folder]],
      [win.webContents.id, "solnext:show-folder", [folder, null]],
      [win.webContents.id, "solnext:show-folder", [dir, file]],
    ]);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("browser host bridges exactly one navigation, preserves sync, lifecycle and desktop callers", async () => {
  let mobile = false;
  override("sessionStorage", { getItem: () => mobile ? "1" : null });
  const calls: unknown[] = [], events: any[] = [];
  const host = {
    syncPage(p: object) { calls.push(["sync", p]); return "sync" },
    runSidebarCommand(p: object) { calls.push(["command", p]); return "host" },
    other: 42,
  };
  const services = { browserHost: Object.assign(function rpcStub() {}, host), settings: {} };
  const handle = (e: any) => { events.push(e); return e.command?.type === "navigate" };
  expect(adaptMobileBrowser(services, handle)).toBe(services);
  mobile = true;
  const wrapped = adaptMobileBrowser(services, handle);
  expect(wrapped.settings).toBe(services.settings);
  const page = { conversationId: "qa", browserTabId: "tab", visible: true };
  const nav = { ...page, command: {type: "navigate", url: "https://example.com/"} };
  const close = { ...page, command: {type: "close-tab"} };
  expect(wrapped.browserHost.syncPage(page)).toBe("sync");
  const done = wrapped.browserHost.runSidebarCommand(nav) as unknown as Promise<void> & Disposable;
  expect(typeof done[Symbol.dispose]).toBe("function");
  await done;
  done[Symbol.dispose]();
  expect(wrapped.browserHost.runSidebarCommand(close)).toBe("host");
  expect(calls).toEqual([["sync", page], ["command", close]]);
  expect(events).toEqual([{type: "browser-sidebar-sync", payload: page},
    {...nav, type: "browser-sidebar-command"}, {...close, type: "browser-sidebar-command"}]);
  expect(wrapped.browserHost.other).toBe(42);
});
