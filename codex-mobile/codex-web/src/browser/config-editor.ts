import type { mobileConfig } from "../server/mobile-config";

export async function openConfigEditor(invoke: (command: object) => Promise<unknown>) {
  if (document.getElementById("solnext-config-editor")) return;
  const label = (cn: string, en: string) => {
    const tr = (window as unknown as { __codexMobileI18n?: { t?: (k: string, l?: string) => string } }).__codexMobileI18n?.t;
    if (typeof tr === "function") return tr(cn, document.documentElement.lang);
    return /^zh(?:[-_]|$)/i.test(document.documentElement.lang || "zh") ? cn : en;
  };
  const errors = {
    invalid: label("TOML 格式有误，请检查引号、括号和重复键。", "Check TOML quotes, brackets and duplicate keys."),
    conflict: label("配置已被其他操作修改。请先复制所需更改，再重新读取文件。", "Configuration changed elsewhere. Copy your edits before reloading."),
    unavailable: label("无法访问当前账户的配置，请检查存储空间或重新连接。", "Configuration unavailable. Check storage or reconnect."),
    size: label("配置文件不能超过 512 KB。", "The configuration file cannot exceed 512 KB."),
  };
  const dialog = document.createElement("dialog");
  dialog.id = "solnext-config-editor";
  dialog.setAttribute("aria-labelledby", "solnext-config-name");
  dialog.style.cssText = "pointer-events:auto;margin:auto;padding:16px;border:0;border-radius:18px;width:min(94vw,640px);height:min(80dvh,700px);color:var(--color-token-foreground,CanvasText);background:var(--color-token-dropdown-background,Canvas);box-shadow:0 8px 60px #0004";
  // Keep file contents out of markup, browser storage, and the conversation.
  dialog.innerHTML = `<div style="display:flex;flex-direction:column;gap:12px;height:100%">
    <strong id="solnext-config-name">config.toml</strong>
    <textarea autocapitalize="off" autocomplete="off" autocorrect="off" spellcheck="false"
      style="flex:1;min-height:0;resize:none;border:1px solid #8886;border-radius:10px;padding:10px;white-space:pre;overflow:auto;font:14px/1.5 monospace;color:inherit;background:transparent;user-select:text"></textarea>
    <p role="status" aria-live="polite" style="font-size:13px"></p>
    <div style="display:flex;flex-wrap:wrap;gap:8px;justify-content:flex-end">
      <button type="button"></button><button type="button"></button><button type="button"></button>
    </div></div>`;
  const area = dialog.querySelector("textarea")!;
  area.setAttribute("aria-label", label("当前账户配置", "Current account configuration"));
  const status = dialog.querySelector("p")!;
  const [reload, cancel, save] = Array.from(dialog.querySelectorAll("button"));
  for (const button of [reload, cancel, save]) {
    button.style.cssText = "padding:10px 14px;border-radius:20px;background:color-mix(in srgb,currentColor 8%,transparent)";
  }
  save.style.cssText = "padding:10px 18px;border-radius:20px;color:var(--color-token-main-surface-primary,Canvas);background:var(--color-token-foreground,CanvasText)";
  let revision = "";
  let original = "";
  let saving = false;
  let busy = false;
  let pending: "close" | "reload" | null = null;
  const edited = () => area.value !== original;
  function update() {
    const isDirty = edited();
    if (isDirty) dialog.setAttribute("data-sol-dirty", "true");
    else dialog.removeAttribute("data-sol-dirty");
    save.disabled = busy || !revision || !isDirty || !!pending;
    save.hidden = !!pending;
    save.textContent = label("保存", "Save");
    save.style.opacity = save.disabled ? "0.4" : "1";
    area.readOnly = busy || !revision;
    reload.disabled = busy;
    reload.textContent = pending ? label("丢弃更改", "Discard changes") : label("重新读取", "Reload");
    cancel.disabled = saving;
    cancel.textContent = pending ? label("继续编辑", "Keep editing")
      : revision && !isDirty ? label("关闭", "Close") : label("取消", "Cancel");
  }
  async function run(write: boolean) {
    if (busy) return;
    busy = true;
    saving = write;
    update();
    status.textContent = write ? label("正在保存…", "Saving…") : label("正在读取…", "Reading…");
    try {
      const result = await invoke(write ? { action: "write", revision, text: area.value } :
        { action: "read" }) as Awaited<ReturnType<typeof mobileConfig>>;
      if (!dialog.open) return;
      if (!result.ok) {
        status.textContent = errors[result.reason];
        return;
      }
      revision = result.snapshot.revision;
      area.value = result.snapshot.text;
      original = area.value;
      if (write) {
        window.dispatchEvent(new CustomEvent("solnext-language-preference-changed"));
      }
      status.textContent = write
        ? label("已保存，部分更改需重新连接后生效。", "Saved. Some changes require reconnecting.")
        : label("当前账户的配置可能含有敏感信息，请勿分享。", "This configuration may contain sensitive information. Keep it private.");
    } catch { status.textContent = errors.unavailable; }
    finally { busy = saving = false; update(); }
  }
  function keepEditing() {
    pending = null;
    status.textContent = "";
    update();
  }
  function confirmDiscard(intent: "close" | "reload") {
    pending = intent;
    status.textContent = intent === "close"
      ? label("关闭将丢弃未保存的更改。", "Closing will discard your unsaved changes.")
      : label("重新读取将丢弃未保存的更改。", "Reloading will discard your unsaved changes.");
    update();
    cancel.focus();
  }
  function requestClose() {
    if (saving) return;
    if (pending) {
      keepEditing();
      area.focus();
    } else if (edited()) confirmDiscard("close");
    else dialog.close();
  }
  area.oninput = keepEditing;
  reload.onclick = () => {
    if (pending === "close") return dialog.close();
    if (!pending && edited()) return confirmDiscard("reload");
    pending = null;
    void run(false);
  };
  save.onclick = () => { void run(true); };
  cancel.onclick = requestClose;
  dialog.oncancel = event => { event.preventDefault(); requestClose(); };
  dialog.onclose = () => { area.value = original = ""; dialog.removeAttribute("data-sol-dirty"); dialog.remove(); };
  dialog.addEventListener("keydown", event => event.stopPropagation());
  document.body.append(dialog);
  dialog.showModal();
  await run(false);
}
