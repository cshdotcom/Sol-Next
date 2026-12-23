import { expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { closeMobileConfirm, mobileConfirm } from "../codex-web/src/browser/mobile-confirm";

test("the Android back handler, IPC loss and a failed dialog all cancel; only a trusted choice commits", async () => {
  const original = Object.getOwnPropertyDescriptor(globalThis, "document");
  let current: any, focused: any, broken = false;
  const elements: any[] = [];
  const document = {
    addEventListener() {},
    querySelector(selector: string) { return selector === "dialog[open]" && current?.open ? current : null; },
    body: { append(element: any) { current = element; } },
    createElement(tag: string) {
      const element: any = {
        tag, style: {}, children: [],
        setAttribute() {}, addEventListener() {},
        append(...nodes: any[]) { this.children.push(...nodes); },
        focus() { focused = this; },
        showModal() { if (broken) throw Error("no modal"); this.open = true; },
        requestClose() { this.oncancel(); },
        remove() { this.open = false; if (this === current) current = null; },
      };
      elements.push(element);
      return element;
    },
  };
  const window: any = { addEventListener() {} };
  const options = { message: "继续吗？", buttons: ["确认", "返回"], cancelId: 1 };
  Object.defineProperty(globalThis, "document", { value: document, configurable: true });
  try {
    runInNewContext(readFileSync(new URL("../android/personal.js", import.meta.url), "utf8"), {
      window, document, URL, MutationObserver: class {},
    });
    const back = mobileConfirm("back", options);
    expect(focused.textContent).toBe("返回");
    expect(window.codexGoBack()).toBe(true);
    expect(await back).toEqual([null, false]);
    expect(current).toBeNull();
    const lost = mobileConfirm("lost", options);
    closeMobileConfirm("older");
    expect(current.open).toBe(true);
    closeMobileConfirm();
    expect(await lost).toEqual([null, false]);
    const choice = mobileConfirm("choice", options);
    const buttons = elements.filter(item => item.tag === "button").slice(-2);
    buttons[0].onclick({ isTrusted: false });
    expect(current.open).toBe(true);
    buttons[1].onclick({ isTrusted: true });
    expect(await choice).toEqual([1, false]);
    broken = true;
    expect(await mobileConfirm("broken", options)).toEqual([null, false]);
    expect(current).toBeNull();
  } finally {
    closeMobileConfirm();
    if (original) Object.defineProperty(globalThis, "document", original);
    else Reflect.deleteProperty(globalThis, "document");
  }
});
