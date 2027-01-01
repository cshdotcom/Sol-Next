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
  pickMobileFiles,
} from "./files";
import type { WorkspaceDirectoryEntries } from "./workspace-root-dialog";
import type { ProjectResult } from "../server/mobile-worktrees";
import { closeMobileConfirm, mobileConfirm } from "./mobile-confirm";
import { adaptMobileBrowser, adaptMobileClipboard, adaptMobileSettings, closeMobileMenu, showMobileMenu } from "./mobile-desktop";

let filePicker: { id: string; controller: AbortController } | undefined;
const shimLabel = (cn: string, en: string) => {
  const tr = (window as unknown as { __codexMobileI18n?: { t?: (k: string, l?: string) => string } }).__codexMobileI18n?.t;
  if (typeof tr === "function") return tr(cn, document.documentElement.lang);
  return /^zh(?:[-_]|$)/i.test(document.documentElement.lang || "zh") ? cn : en;
};

// The directory picker has its own React runtime. Load it only when requested,
// so normal chat startup does not parse a second UI runtime before opening IPC.
async function openSelectWorkspaceRootDialog(
  options: Parameters<typeof import("./workspace-root-dialog").openSelectWorkspaceRootDialog>[0],
): Promise<string | null> {
  const owner = socket;
  const dialog = await import("./workspace-root-dialog");
  if (options.mode === "browse" || !sessionStorage.getItem("codex.mobile"))
    return dialog.openSelectWorkspaceRootDialog(options);
  return dialog.openSelectWorkspaceRootDialog({
    ...options,
    createProject: async command => {
      // Never queue a filesystem mutation to a future connection, even if
      // the user expands this picker, switches accounts and then confirms.
      if (!owner || socket !== owner || owner.readyState !== WebSocket.OPEN || document.hidden)
        return { error: "connection" };
      const result = await invokeMain("solnext:create-project", [command]);
      if (socket !== owner || owner.readyState !== WebSocket.OPEN) return { error: "connection" };
      return result as ProjectResult;
    },
  });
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
    codexDesktopSignal?: (signal: "display" | "notice", active: boolean, id?: string) => void;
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

// Register exactly one live endpoint per ID. Late events from a replaced
// endpoint, a server-initiated close or a disconnected socket must be ignored.
function bindMessagePort(portId: string, port: MessagePort, peer?: MessagePort) {
  messagePorts.get(portId)?.close();
  messagePorts.set(portId, port);
  const release = () => {
    if (messagePorts.get(portId) !== port) return;
    messagePorts.delete(portId);
    port.close();
    enqueueMessage({ type: "message-port-close", portId });
  };
  // Some Android WebViews do not dispatch the peer's "close" event. Put a
  // private marker after pending messages so closing cannot drop a final reply.
  const end = peer ? "__codex_end_" + crypto.getRandomValues(new Uint32Array(4)).join("_") : null;
  if (peer) {
    const close = peer.close.bind(peer);
    let closed = false;
    peer.close = () => {
      if (closed) return;
      closed = true;
      try { peer.postMessage(end); } finally { close(); }
    };
  }
  port.addEventListener("message", event => {
    if (messagePorts.get(portId) !== port) return;
    if (end !== null && event.data === end) return release();
    enqueueMessage({ type: "message-port-message", portId, data: event.data });
  });
  port.addEventListener("messageerror", release);
  port.addEventListener("close", release);
  port.start();
}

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

const isAvatarOverlayFrame = window.location.pathname === "/avatar-overlay";
if (isAvatarOverlayFrame) {
  document.documentElement.dataset.avatarOverlay = "1";
}
let avatarOverlayFrame: HTMLIFrameElement | null = null;
let avatarOverlayOpen = false;
let avatarOverlayIgnorePointer = false;
let avatarOverlayForwardPointer = false;
let avatarOverlayLastBounds: { x?: number; y?: number; width?: number; height?: number } | null = null;
// Only the position of the visible mascot belongs to the phone. Keep the
// desktop's window size and scene layout, including its expandable tray.
let avatarPosition: { x: number; y: number } | null = null;
let cancelAvatarDrag: (() => void) | undefined;
let avatarDefaultTop = 0;
const avatarHeaderHeight = 54;

function avatarViewport() {
  const height = window.innerHeight || 780;
  const view = window.visualViewport;
  // Some WebViews resize only the visual viewport for the IME. Don't
  // mistake a pinch zoom for a keyboard or apply an inset twice.
  if (!view || !(view.height > 0) || view.height >= height || Math.abs(view.scale - 1) > 0.02) {
    return { top: 0, bottom: height };
  }
  const top = Math.max(0, Math.min(view.offsetTop || 0, height - view.height));
  return { top, bottom: top + view.height };
}

function applyAvatarOverlayPointerMode(): void {
  const frame = avatarOverlayFrame;
  if (!frame) return;
  const clipped = !!frame.style.clipPath && frame.style.clipPath !== "inset(50%)";
  const interactive = !avatarOverlayIgnorePointer || (clipped && avatarOverlayForwardPointer);
  // An unclipped iframe includes the whole transparent desktop window,
  // including the interval before its first layout.
  frame.style.pointerEvents = avatarOverlayOpen && interactive && clipped ? "auto" : "none";
}

function presentAvatarOverlay(open: boolean): void {
  avatarOverlayOpen = open;
  const frame = avatarOverlayFrame;
  if (!frame) return;
  // Mini measures its content before Electron sends showInactive(). A frame
  // with display:none never delivers the first nonzero ResizeObserver result.
  // Keep layout live without making a pending or hidden window interactive.
  if (!open) {
    cancelAvatarDrag?.();
    frame.style.clipPath = "";
    if (document.activeElement === frame) frame.blur();
  }
  frame.inert = !open;
  frame.tabIndex = open ? 0 : -1;
  if (open) frame.removeAttribute("aria-hidden");
  else frame.setAttribute("aria-hidden", "true");
  frame.style.opacity = open ? "1" : "0";
  if (open) refreshAvatarLayout?.();
  applyAvatarOverlayPointerMode();
}

// Electron lays out Mini against a desktop display. Its CSS coordinates can
// extend well outside the phone iframe. Move the common scene as one unit so
// React retains ownership of the individual sprite, tray and drag transforms.
let stopAvatarLayout: (() => void) | undefined;
let refreshAvatarLayout: (() => void) | undefined;
function watchAvatarLayout(frame: HTMLIFrameElement): void {
  stopAvatarLayout?.();
  const doc = frame.contentDocument;
  if (!doc?.body) return;
  let scene: HTMLElement | null = null;
  let pending = 0;
  let dx = 0, dy = 0, scale = 1;
  let lastWidth = 0, lastHeight = 0;
  let handle: HTMLElement | null = null;
  let composer: Element | null = null;
  let recovery: Element | null = null;
  let recoveryButton: Element | null = null;
  let findRecovery = true;
  const answerSelector = '[data-markdown-text-style="assistant-message"]';
  const userSelector = "[data-user-message-bubble]";
  let userBubble: Element | null = null;
  let answer: Element | null = null;
  let answerRow: Element | null = null;
  let findMessages = true;
  let drag: {
    id: number; startX: number; startY: number; centerX: number; centerY: number;
    width: number; angle: number | undefined; moved: boolean; previous: typeof avatarPosition;
  } | null = null;
  const update = () => {
    pending = 0;
    if (!avatarOverlayOpen || frame !== avatarOverlayFrame) return;
    if (!composer?.isConnected || !composer.getClientRects().length) {
      const next = Array.from(document.querySelectorAll("[data-codex-composer-root]"))
        .find(node => node.getClientRects().length && !node.closest("[inert],[aria-hidden=true]")) ?? null;
      if (composer !== next) {
        if (composer) sizes.unobserve(composer);
        composer = next;
        findMessages = true;
        if (composer) sizes.observe(composer);
      }
    }
    // Only the last failed turn owns these buttons. Earlier errors and quoted
    // tool output must not keep the pet displaced after a reply or navigation.
    if (findRecovery || (recoveryButton && !recoveryButton.isConnected)) {
      findRecovery = false;
      const button = document.querySelector?.("button.codex-phone-recovery");
      const next = button?.closest("aside") ?? button?.parentElement ?? null;
      recoveryButton = button ?? null;
      if (next !== recovery) {
        if (recovery) sizes.unobserve(recovery);
        recovery = next;
        if (next) sizes.observe(next);
      }
    }
    // Resolve the newest rendered messages only when their DOM identities change.
    // ResizeObserver tracks the growing row, including the actions below it.
    if (findMessages || (answer && !answer.isConnected) || (userBubble && !userBubble.isConnected)) {
      findMessages = false;
      const main = composer?.closest("main");
      const users = main?.querySelectorAll(userSelector);
      const user = users?.[users.length - 1] ?? null;
      if (user !== userBubble) {
        if (userBubble) sizes.unobserve(userBubble);
        userBubble = user;
        if (user) sizes.observe(user);
      }
      const answers = main?.querySelectorAll(answerSelector);
      answer = answers?.[answers.length - 1] ?? null;
      const next = answer?.closest("[data-transcript-key]") ?? answer;
      if (next !== answerRow) {
        if (answerRow) sizes.unobserve(answerRow);
        answerRow = next;
        if (next) sizes.observe(next);
      }
    }
    const card = !drag && recovery?.getBoundingClientRect();
    const bubble = !drag && userBubble?.getBoundingClientRect();
    const reply = !drag && !card && answerRow?.getBoundingClientRect();
    const text = reply && answer?.getBoundingClientRect();
    const field = !drag && composer?.getBoundingClientRect();
    const anchor = doc.querySelector<HTMLElement>(".codex-avatar-button.relative, .codex-avatar-root");
    handle = anchor?.closest<HTMLElement>(".absolute.cursor-grab") ?? null;
    // WebView otherwise converts a vertical drag to scrolling and sends
    // pointercancel. Limit this to the mascot so chat and tray still scroll.
    if (handle?.style && handle.style.touchAction !== "none") handle.style.touchAction = "none";
    let root: HTMLElement | null = handle?.parentElement ??
      doc.querySelector<HTMLElement>("#root .relative.h-full.w-full.pointer-events-none");
    // Mini wraps the sprite and tray in display:contents. That wrapper has
    // no CSS box: transform is accepted inline but has no effect on layout.
    const isContents = (node: Element) => doc.defaultView?.getComputedStyle(node).display === "contents";
    while (root && isContents(root)) root = root.parentElement;
    if (!root || root === doc.body || root === doc.documentElement || !frame.clientWidth || !frame.clientHeight) {
      frame.style.clipPath = "";
      applyAvatarOverlayPointerMode();
      return;
    }
    if (scene !== root || doc.defaultView?.getComputedStyle(root).transform === "none") {
      scene = root;
      dx = dy = 0;
      scale = 1;
    }
    // Walk through boxless wrappers when finding the actual painted children.
    const layers = new Set<Element>();
    const addLayer = (node: Element) => {
      if (isContents(node)) Array.from(node.children).forEach(addLayer);
      else layers.add(node);
    };
    Array.from(root.children).forEach(addLayer);
    root.querySelectorAll("button, input, textarea, [contenteditable=true], [role=button]").forEach(addLayer);
    const boxes = Array.from(layers).flatMap(node => {
      const rect = node.getBoundingClientRect();
      if (!(rect.width > 0 && rect.height > 0) ||
          (rect.width >= frame.clientWidth * scale && rect.height >= frame.clientHeight * scale &&
            node.classList.contains("pointer-events-none"))) return [];
      const style = doc.defaultView?.getComputedStyle(node);
      if (style?.visibility === "hidden" || style?.opacity === "0") return [];
      // After the greeting fades the desktop reserves its old tray rectangle,
      // even though all descendants collapse. Leave that empty area to chat.
      if (style?.pointerEvents === "none" && !node.textContent?.trim() &&
          !Array.from(node.children).some(child => {
            const box = child.getBoundingClientRect();
            return box.width > 0 && box.height > 0;
          })) return [];
      return [{ node, x: (rect.left - dx) / scale, y: (rect.top - dy) / scale,
        w: rect.width / scale, h: rect.height / scale }];
    });
    if (!boxes.length) {
      frame.style.clipPath = "";
      applyAvatarOverlayPointerMode();
      return;
    }
    const l = Math.min(...boxes.map(r => r.x)), t = Math.min(...boxes.map(r => r.y));
    const r = Math.max(...boxes.map(r => r.x + r.w)), b = Math.max(...boxes.map(r => r.y + r.h));
    const width = frame.clientWidth, height = frame.clientHeight, pad = 8;
    const mascot = boxes.find(box => box.node === handle);
    // Restore the original anchor after rotation or temporary shrinking.
    if (lastWidth !== width || lastHeight !== height || scale < 1) {
      dx = dy = 0;
      lastWidth = width;
      lastHeight = height;
    }
    scale = Math.min(1, (width - pad * 2) / (r - l), (height - pad * 2) / (b - t));
    dx = Math.max(pad - l * scale, Math.min(dx, width - pad - r * scale));
    dy = Math.max(pad - t * scale, Math.min(dy, height - pad - b * scale));
    const viewport = avatarViewport();
    // Calculate from the preferred anchor. Write only the final position once
    // so a scrolling transcript never moves the overlay back and forth.
    const previousTop = parseFloat(frame.style.top);
    let preferredTop = avatarPosition ? previousTop : avatarDefaultTop;
    if (avatarPosition && mascot) {
      // The transparent desktop iframe can span the whole width of the
      // phone. Clamp the painted content, not the invisible margins.
      const x = avatarPosition.x * window.innerWidth - (mascot.x + mascot.w / 2) * scale;
      const y = avatarPosition.y * window.innerHeight - (mascot.y + mascot.h / 2) * scale;
      const left = Math.max(pad - l * scale, Math.min(x, window.innerWidth - pad - r * scale));
      const top = Math.max(viewport.top + pad - t * scale, Math.min(y, viewport.bottom - pad - b * scale));
      frame.style.left = `${Math.round(left - dx)}px`;
      preferredTop = Math.round(top - dy);
    }
    // The desktop drag handle is rectangular, including the sprite's
    // transparent corners. Park it clear of the real composer after release.
    // Keep the user's chosen position intact for keyboard/rotation changes.
    const cuts: Pick<DOMRect, "top" | "bottom">[] = [];
    const x1 = parseFloat(frame.style.left) + dx + l * scale;
    const x2 = x1 + (r - l) * scale;
    for (const rect of [field, card, bubble]) {
      if (rect && rect.width && rect.height && rect.bottom > viewport.top && rect.top < viewport.bottom &&
          x1 < rect.right + pad && x2 > rect.left - pad) cuts.push(rect);
    }
    if (reply && text && text.width && text.height && text.top < viewport.bottom &&
        x1 < Math.max(text.right, reply.right) + pad && x2 > Math.min(text.left, reply.left) - pad) {
      // Toolbars may be siblings of the markdown. For very long answers only
      // reserve the last lines and actions so the mascot stays reachable.
      const bottom = Math.max(reply.bottom, text.bottom + 40);
      const visibleBottom = field && field.height ? Math.min(viewport.bottom, field.top) : viewport.bottom;
      if (bottom > viewport.top && text.top < visibleBottom) {
        const end = Math.min(visibleBottom, bottom);
        const room = visibleBottom - viewport.top - (b - t) * scale - pad * 3;
        const start = Math.max(text.top, end - Math.max(48, Math.min(room, 180)));
        if (start < end) cuts.push({ top: start, bottom: end });
      }
    }
    const y1 = preferredTop + dy + t * scale, y2 = preferredTop + dy + b * scale;
    const targetSize = mascot ? Math.min(mascot.w, mascot.h) : Math.min(r - l, b - t);
    const minScale = Math.min(1, 44 / targetSize);
    let parked = scale >= minScale;
    if (cuts.some(area => y2 > area.top - pad && y1 < area.bottom + pad)) {
      // Prefer a full-size gap near the current position. If none fits,
      // shrink the whole scene into the largest gap instead of clipping a
      // strip out of the sprite (and its touch target) above the keyboard.
      const prior = reply ? previousTop + dy + t * scale : y1;
      let cursor = viewport.top + avatarHeaderHeight, bestTop = 0, bestHeight = 0;
      cuts.push({top: viewport.bottom, bottom: viewport.bottom});
      for (const area of cuts.sort((a,b) => a.top - b.top)) {
        const end = Math.floor(area.top - pad);
        const available = Math.min(y2 - y1, end - cursor);
        const start = Math.max(cursor, Math.min(prior, end - available));
        if (available > bestHeight ||
            (available === bestHeight && Math.abs(start - prior) < Math.abs(bestTop - prior))) {
          bestTop = start;
          bestHeight = available;
        }
        cursor = Math.max(cursor, Math.ceil(area.bottom + pad));
      }
      const nextScale = Math.min(scale, bestHeight / (b - t));
      if (nextScale < minScale) parked = false;
      else {
        dx += (l + r) / 2 * (scale - nextScale);
        dy += (t + b) / 2 * (scale - nextScale);
        scale = nextScale;
        preferredTop = Math.round(bestTop - dy - t * scale);
      }
    }
    root.style.transformOrigin = "0 0";
    root.style.transform = `translate(${dx}px,${dy}px) scale(${scale})`;
    if (preferredTop !== previousTop) frame.style.top = `${preferredTop}px`;
    // A clipped iframe receives a real first touch on the pet even when the
    // desktop requested hover forwarding. Gaps still hit the chat underneath.
    const path = parked ? boxes.map(box => {
      const x = box.x * scale + dx, y = box.y * scale + dy;
      const left = Math.floor(x) - 4, top = Math.floor(y) - 4;
      const right = Math.ceil(x + box.w * scale) + 4, bottom = Math.ceil(y + box.h * scale) + 4;
      return `M${left} ${top}H${right}V${bottom}H${left}Z`;
    }).join("") : "";
    frame.style.clipPath = path ? `path("${path}")` : "inset(50%)";
    applyAvatarOverlayPointerMode();
  };
  const schedule = () => {
    if (!pending && avatarOverlayOpen) pending = requestAnimationFrame(update);
  };
  // Observe the renderer's captured pointer without synthesizing clicks or
  // intercepting its tap, animation, context menu or quick-chat controls.
  const cancel = () => {
    const prior = drag;
    drag = null;
    if (!prior?.moved) return;
    avatarPosition = prior.previous;
    layoutAvatarOverlayFrame();
  };
  const down = (e: PointerEvent) => {
    if (!e.isTrusted || !avatarOverlayOpen || frame !== avatarOverlayFrame) return;
    if (drag) return cancel();
    const target = e.target as Element | null;
    if (!handle || !e.isPrimary || e.button !== 0 || e.ctrlKey || !target ||
        !handle.contains(target) || target.closest(".no-drag,button,input,textarea,[contenteditable=true]")) return;
    const rect = handle.getBoundingClientRect(), origin = frame.getBoundingClientRect();
    drag = {
      id: e.pointerId, startX: origin.left + e.clientX, startY: origin.top + e.clientY,
      centerX: origin.left + rect.left + rect.width / 2, centerY: origin.top + rect.top + rect.height / 2,
      width: window.innerWidth, angle: window.screen?.orientation?.angle, moved: false, previous: avatarPosition,
    };
  };
  const move = (e: PointerEvent) => {
    if (!drag || e.pointerId !== drag.id || !e.isTrusted) return;
    // Android resizes the WebView as the keyboard opens or closes. The pointer
    // still belongs to this gesture unless the display rotated or width changed.
    const height = window.innerHeight;
    if (!avatarOverlayOpen || frame !== avatarOverlayFrame || height <= 0 ||
        drag.width !== window.innerWidth || drag.angle !== window.screen?.orientation?.angle) return cancel();
    // Child client coordinates move with the iframe. Convert back to parent
    // CSS pixels before computing deltas, including on a zoomed WebView.
    const origin = frame.getBoundingClientRect();
    const x = origin.left + e.clientX - drag.startX, y = origin.top + e.clientY - drag.startY;
    if (!drag.moved && Math.max(Math.abs(x), Math.abs(y)) < 4) return;
    drag.moved = true;
    avatarPosition = { x: (drag.centerX + x) / drag.width, y: (drag.centerY + y) / height };
    schedule();
  };
  const end = (e: PointerEvent) => {
    if (!drag || e.pointerId !== drag.id || !e.isTrusted) return;
    if (e.type !== "pointerup") return cancel();
    move(e);
    drag = null;
  };
  cancelAvatarDrag = cancel;
  doc.addEventListener("pointerdown", down, true);
  doc.addEventListener("pointermove", move, true);
  doc.addEventListener("pointerup", end, true);
  doc.addEventListener("pointercancel", end, true);
  doc.addEventListener("lostpointercapture", end, true);
  const mutations = new MutationObserver(records => {
    // Streaming text changes frequently. Rescan for recovery controls only
    // when the last card changes, never on every frame of a drag or scroll.
    for (const m of records) {
      if (m.target.ownerDocument !== document) {
        if (m.type === "childList" || (m.target !== scene &&
            !(m.target as Element).classList.contains("codex-avatar-root"))) schedule();
        continue;
      }
      if (!findMessages && m.addedNodes?.length && !answer?.contains(m.target)) {
        for (let i = 0; i < m.addedNodes.length; ++i) {
          const node = m.addedNodes[i] as Element;
          if (node.nodeType === 1 && (node.matches(answerSelector) || node.matches(userSelector) ||
              (node.childElementCount && node.querySelector(`${answerSelector},${userSelector}`)))) {
            findMessages = true;
            break;
          }
        }
      }
      if (!findRecovery && !recoveryButton?.isConnected && m.addedNodes?.length) {
        for (let i = 0; i < m.addedNodes.length; ++i) {
          if ((m.addedNodes[i] as Element).classList?.contains("codex-phone-recovery")) {
            findRecovery = true;
            break;
          }
        }
      }
      if (findRecovery || findMessages || !composer?.isConnected || (answer && !answer.isConnected) ||
          (userBubble && !userBubble.isConnected) ||
          (recoveryButton && !recoveryButton.isConnected)) schedule();
    }
  });
  mutations.observe(doc.body, {
    subtree: true, childList: true, attributes: true, attributeFilter: ["style", "class", "hidden"],
  });
  // Detect replacement between home and a thread, not every streamed token.
  mutations.observe(document.body, {subtree:true, childList:true});
  const sizes = new ResizeObserver(schedule);
  sizes.observe(frame);
  const scroll = () => { if (recovery || answerRow || userBubble) schedule(); };
  document.addEventListener("scroll", scroll, true);
  doc.addEventListener("transitionend", schedule, true);
  doc.addEventListener("animationend", schedule, true);
  refreshAvatarLayout = schedule;
  applyAvatarOverlayPointerMode();
  stopAvatarLayout = () => {
    cancelAvatarDrag = undefined;
    doc.removeEventListener("pointerdown", down, true);
    doc.removeEventListener("pointermove", move, true);
    doc.removeEventListener("pointerup", end, true);
    doc.removeEventListener("pointercancel", end, true);
    doc.removeEventListener("lostpointercapture", end, true);
    mutations.disconnect();
    sizes.disconnect();
    document.removeEventListener?.("scroll", scroll, true);
    doc.removeEventListener("transitionend", schedule, true);
    doc.removeEventListener("animationend", schedule, true);
    if (pending) cancelAnimationFrame(pending);
    refreshAvatarLayout = stopAvatarLayout = undefined;
  };
  schedule();
}

function layoutAvatarOverlayFrame(): void {
  const frame = avatarOverlayFrame;
  if (!frame) return;
  const vw = Math.max(240, window.innerWidth || 390);
  const viewport = avatarViewport();
  const vh = viewport.bottom - viewport.top;
  const b = avatarOverlayLastBounds;
  const rawW = typeof b?.width === "number" && b.width > 40 ? b.width : 220;
  const rawH = typeof b?.height === "number" && b.height > 40 ? b.height : 240;
  const width = Math.min(Math.max(rawW, 140), Math.max(160, vw - 16));
  const height = Math.min(Math.max(rawH, 140), Math.max(180, vh - 96), Math.max(17, vh - avatarHeaderHeight - 8));
  // Anchor inside the visible mobile viewport cleanly without clipping off-screen.
  const marginX = 8;
  const topSafe = avatarHeaderHeight;
  const bottomSafe = 96;
  let left = vw - width - marginX;
  let top = Math.max(topSafe, vh - height - bottomSafe);
  if (typeof b?.x === "number" && typeof b?.y === "number" && b.x >= 0 && b.y >= 0 && b.x < vw && b.y < vh) {
    left = Math.min(Math.max(marginX, b.x), Math.max(marginX, vw - width - marginX));
    top = Math.min(Math.max(topSafe, b.y), Math.max(topSafe, vh - height - 24));
  }
  frame.style.width = `${Math.round(width)}px`;
  frame.style.height = `${Math.round(height)}px`;
  if (!avatarPosition) {
    frame.style.left = `${Math.round(left)}px`;
    avatarDefaultTop = Math.round(viewport.top + top);
    frame.style.top = `${avatarDefaultTop}px`;
  }
  refreshAvatarLayout?.();
}

function handleAvatarOverlayControl(payload: unknown): void {
  if (isAvatarOverlayFrame || !isRecord(payload)) return;
  const action = typeof payload.action === "string" ? payload.action : "";
  if (isRecord(payload.bounds)) {
    avatarOverlayLastBounds = payload.bounds as { x?: number; y?: number; width?: number; height?: number };
  }
  if (typeof payload.ignore === "boolean") {
    avatarOverlayIgnorePointer = payload.ignore;
    if (typeof payload.forward === "boolean") {
      avatarOverlayForwardPointer = payload.forward;
    }
    applyAvatarOverlayPointerMode();
  }
  if (action === "pointer") {
    return;
  }
  if (action === "close") {
    presentAvatarOverlay(false);
    stopAvatarLayout?.();
    avatarOverlayIgnorePointer = false;
    avatarOverlayForwardPointer = false;
    avatarOverlayLastBounds = null;
    avatarPosition = null;
    avatarOverlayFrame?.remove();
    avatarOverlayFrame = null;
    return;
  }
  if (action === "hide") {
    presentAvatarOverlay(false);
    return;
  }
  if (action === "mount" || action === "show" || action === "bounds") {
    if (!avatarOverlayFrame) {
      const frame = document.createElement("iframe");
      frame.id = "solnext-avatar-overlay-frame";
      frame.title = "Codex Companion";
      frame.onload = () => {
        if (frame === avatarOverlayFrame) watchAvatarLayout(frame);
      };
      frame.src = "/avatar-overlay";
      frame.setAttribute("allow", "microphone; autoplay; clipboard-read; clipboard-write");
      frame.setAttribute("allowtransparency", "true");
      Object.assign(frame.style, {
        position: "fixed",
        border: "0",
        background: "transparent",
        zIndex: "9998",
        display: "block",
        colorScheme: "normal",
        overflow: "hidden",
      });
      avatarOverlayFrame = frame;
      layoutAvatarOverlayFrame();
      presentAvatarOverlay(action === "show");
      document.body.append(frame);
      return;
    }
    layoutAvatarOverlayFrame();
    if (action === "show") presentAvatarOverlay(true);
  }
}

window.addEventListener("resize", layoutAvatarOverlayFrame);
window.visualViewport?.addEventListener("resize", layoutAvatarOverlayFrame);
window.visualViewport?.addEventListener("scroll", layoutAvatarOverlayFrame);

function handleIncomingMessage(message: MainToRendererMessage): void {
  if (message.type === "ipc-main-event") {
    const event = message.args[0];
    if (message.channel === "solnext:avatar-overlay" && sessionStorage.getItem("codex.mobile")) {
      handleAvatarOverlayControl(event);
      return;
    }
    if (message.channel === "solnext:display" && typeof event === "boolean" && sessionStorage.getItem("codex.mobile")) {
      window.codexDesktopSignal?.("display", event);
      return;
    }
    if (message.channel === "solnext:notice" && typeof event === "string" && typeof message.args[1] === "boolean" &&
        sessionStorage.getItem("codex.mobile")) {
      window.codexDesktopSignal?.("notice", message.args[1], event);
      return;
    }
    if (message.channel === "solnext:menu" && typeof event === "string" &&
        sessionStorage.getItem("codex.mobile")) {
      const owner = socket;
      void showMobileMenu(event, message.args[1]).catch(() => null).then(index => {
        if (owner && socket === owner && owner.readyState === WebSocket.OPEN)
          ipcRenderer.send("solnext:menu-result", event, index);
      });
      return;
    }
    if (message.channel === "solnext:menu-close" && typeof event === "string") {
      closeMobileMenu(event);
      return;
    }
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
    if (message.channel === "solnext:show-folder" && typeof event === "string" &&
        sessionStorage.getItem("codex.mobile")) {
      const owner = socket;
      const selected = message.args[1];
      void openSelectWorkspaceRootDialog({
        mode: "browse",
        initialDirectory: event,
        revealedPath: typeof selected === "string" ? selected : null,
        listDirectory: path => requestWorkspaceDirectoryEntries(path, false),
      }).then(async file => {
        if (file == null || !owner || owner !== socket || owner.readyState !== WebSocket.OPEN) return;
        const url = "/__backend/download?path=" + encodeURIComponent(file);
        const response = await fetch(url, { method: "HEAD" });
        if (!response.ok) throw Error("Cannot export the selected file");
        if (owner === socket && owner.readyState === WebSocket.OPEN && !document.hidden)
          window.location.href = url;
      }).catch(() => window.dispatchEvent(new CustomEvent("solnext-file-transfer-error", {
        detail: shimLabel(
          "文件不可用，请检查文件或存储权限",
          "File unavailable. Check the file or storage permissions.",
        ),
      })));
      return;
    }
    if (message.channel === "solnext:pick-files-close" && typeof event === "string") {
      if (filePicker?.id === event) {
        filePicker.controller.abort();
        closeMobileConfirm(event);
      }
      return;
    }
    if (message.channel === "solnext:pick-files" && typeof event === "string" &&
        sessionStorage.getItem("codex.mobile")) {
      const owner = socket;
      const multiple = message.args[1] === true;
      const extensions = message.args[2];
      const pick = async () => {
        if (filePicker || document.hidden || !Array.isArray(extensions)) return false;
        const controller = new AbortController();
        filePicker = { id: event, controller };
        try {
          // A delayed IPC round trip can outlive Chromium's transient user
          // activation. Only prompt for a fresh tap when the picker needs it.
          if (navigator.userActivation && !navigator.userActivation.isActive) {
            const label = shimLabel("选择文件", "Choose files");
            const [choice] = await mobileConfirm(event, {
              message: label, buttons: [label, shimLabel("取消", "Cancel")], cancelId: 1,
            });
            if (choice !== 0 || controller.signal.aborted) return false;
          }
          return await pickMobileFiles(event, multiple, extensions, controller.signal);
        } finally {
          if (filePicker?.controller === controller) filePicker = undefined;
        }
      };
      void pick().catch(() => false).then(ok => {
        if (owner && socket === owner && owner.readyState === WebSocket.OPEN)
          ipcRenderer.send("solnext:files-result", event, ok);
      });
      return;
    }
    if (message.channel === "solnext:pick-directory" && typeof event === "string" &&
        sessionStorage.getItem("codex.mobile")) {
      const owner = socket;
      void openSelectWorkspaceRootDialog({
        listDirectory: requestWorkspaceDirectoryEntries,
        mode: "pick",
      }).catch(() => null).then(root => {
        if (owner && socket === owner && owner.readyState === WebSocket.OPEN)
          ipcRenderer.send("solnext:directory-result", event, root);
      });
      return;
    }
    if (message.channel === "codex_desktop:message-for-view" && isRecord(event) && event.type === "browser-sidebar-state") {
      window.solnextBrowser?.merge(event);
    }
    emitRendererEvent(message.channel, message.args);
    return;
  }

  if (message.type === "ipc-main-post-message") {
    if (!rendererListeners.get(message.channel)?.size) {
      for (const portId of new Set(message.portIds)) {
        const old = messagePorts.get(portId);
        messagePorts.delete(portId);
        old?.close();
        enqueueMessage({ type: "message-port-close", portId });
      }
      return;
    }
    const deliveredPorts = message.portIds.map((portId) => {
      const channel = new MessageChannel();
      bindMessagePort(portId, channel.port1, channel.port2);
      return channel.port2;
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
  const ipcPath = isAvatarOverlayFrame ? "/__backend/ipc?role=avatar-overlay" : "/__backend/ipc";
  socket = reusable ? early.socket : new WebSocket(
    `${window.location.protocol === "https:" ? "wss:" : "ws:"}//${window.location.host}${ipcPath}`,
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
    filePicker?.controller.abort();
    closeMobileConfirm();
    closeMobileMenu();
    window.codexDesktopSignal?.("display", false);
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
    /^\/(?:skills|plugins|automations|scheduled|library|explore)(?:\/|$)/.test(path)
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
  directoriesOnly = true,
): Promise<WorkspaceDirectoryEntries> {
  const requestId = nextRequestId();
  return new Promise((resolve, reject) => {
    pendingDirectoryEntries.set(requestId, { resolve, reject });
    enqueueMessage({
      type: "workspace-directory-entries-request",
      requestId,
      directoryPath,
      directoriesOnly,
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
        if (handleBrowserMessage(message)) return Promise.resolve();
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
      if (transfer.some(item => !(item instanceof MessagePort)) || new Set(transfer).size !== transfer.length) {
        throw new TypeError("Only distinct MessagePort transfers are supported by the browser IPC bridge.");
      }
      const portIds = (transfer as MessagePort[]).map(transferable => {
        const portId = `message_port_${nextRequestId()}`;
        bindMessagePort(portId, transferable);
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
      const file = _args[0] as {hostId?: unknown; path?: unknown} | null;
      if (!file || file.hostId !== "local" || typeof file.path !== "string") return false;
      // The top-level phone document accepts this only during a real drag.
      // Android still requires a long-press on the read-only file preview.
      return !window.dispatchEvent(new CustomEvent("solnext-local-file-drag", {
        cancelable: true, detail: file.path,
      }));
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

window.addEventListener("codex-notice-result", event => {
  const detail = (event as CustomEvent).detail;
  if (socket?.readyState === WebSocket.OPEN && typeof detail?.id === "string" &&
      typeof detail?.shown === "boolean" && sessionStorage.getItem("codex.mobile"))
    ipcRenderer.send("solnext:notice-result", detail.id, detail.shown);
});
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

function handleBrowserMessage(message: Record<string, unknown>): boolean {
  return window.solnextBrowser?.handle(message, state => {
    emitRendererEvent("codex_desktop:message-for-view", [{ ...state, type: "browser-sidebar-state" }]);
  }) ?? false;
}
Reflect.set(window, "__OPENBLUE_NATIVE_COMPAT__", (services: object) =>
  adaptMobileBrowser(adaptMobileSettings(adaptMobileClipboard(adaptNativeFileServices(services))), handleBrowserMessage));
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
    detail: shimLabel(
      "无法打开网页，请检查连接后重试",
      "Unable to open the page. Check your connection and try again.",
    ),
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
