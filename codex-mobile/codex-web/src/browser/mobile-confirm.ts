type Options = {
  title?: string;
  message: string;
  detail?: string;
  buttons: string[];
  cancelId: number;
  checkboxLabel?: string;
  checkboxChecked?: boolean;
};
let active: { id: string; abort: () => void } | undefined;

export function closeMobileConfirm(id?: string): void {
  if (active && (id === undefined || active.id === id)) active.abort();
}

// Android's back handler calls requestClose() on the open dialog. Only a
// trusted button click can produce a selection. Every other close is cancel.
export function mobileConfirm(id: string, payload: unknown): Promise<[number | null, boolean]> {
  return new Promise(resolve => {
    let dialog: HTMLDialogElement | undefined;
    function finish(index: number | null = null, checked = false) {
      if (active?.id === id) active = undefined;
      dialog?.remove();
      resolve([index, checked]);
    }
    if (active || document.hidden || document.querySelector("dialog[open]")) {
      resolve([null, false]);
      return;
    }
    try {
      const options = payload as Options;
      if (typeof options?.message !== "string" || !Array.isArray(options.buttons) ||
          !options.buttons.length || !options.buttons.every(x => typeof x === "string")) return finish();
      dialog = document.createElement("dialog");
      dialog.id = "solnext-confirm";
      dialog.setAttribute("role", "alertdialog");
      dialog.setAttribute("aria-labelledby", "solnext-confirm-message");
      dialog.tabIndex = -1;
      dialog.style.cssText = "pointer-events:auto;margin:auto;padding:20px;border:0;border-radius:18px;width:min(92vw,460px);max-height:82dvh;overflow:auto;overflow-wrap:anywhere;color:var(--color-token-foreground,CanvasText);background:var(--color-token-dropdown-background,Canvas);box-shadow:0 8px 60px #0004";
      if (options.title) {
        const title = document.createElement("p");
        title.textContent = options.title;
        title.style.cssText = "font-size:13px;opacity:.75;margin-bottom:8px";
        dialog.append(title);
      }
      const message = document.createElement("strong");
      message.id = "solnext-confirm-message";
      message.textContent = options.message;
      dialog.append(message);
      if (options.detail) {
        const detail = document.createElement("p");
        detail.style.cssText = "white-space:pre-wrap;margin-top:10px;font-size:14px";
        detail.textContent = options.detail;
        dialog.append(detail);
      }
      const check = document.createElement("input");
      if (options.checkboxLabel) {
        check.type = "checkbox";
        check.checked = options.checkboxChecked === true;
        const label = document.createElement("label");
        label.style.cssText = "display:flex;gap:8px;margin-top:12px;align-items:center";
        label.append(check, options.checkboxLabel);
        dialog.append(label);
      }
      const actions = document.createElement("div");
      actions.style.cssText = "display:flex;flex-wrap:wrap;gap:8px;justify-content:flex-end;margin-top:18px";
      options.buttons.forEach((name, index) => {
        const button = document.createElement("button");
        button.type = "button";
        button.style.cssText = "padding:10px 15px;min-height:44px;border-radius:22px;background:color-mix(in srgb,currentColor 8%,transparent)";
        button.textContent = name;
        button.onclick = event => {
          if (event.isTrusted && active?.id === id && dialog?.open) finish(index, check.checked);
        };
        actions.append(button);
      });
      dialog.append(actions);
      dialog.oncancel = () => finish();
      dialog.onclose = () => finish();
      dialog.addEventListener("keydown", event => event.stopPropagation());
      active = { id, abort: () => finish() };
      document.body.append(dialog);
      dialog.showModal();
      // Never let the primary action receive focus by default.
      (actions.children[options.cancelId] as HTMLElement | undefined ?? dialog).focus();
    } catch { finish(); }
  });
}
