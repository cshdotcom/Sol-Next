import type { mobileConfig } from "../server/mobile-config";

const errors = {
  invalid: "TOML 格式有误，请检查引号、括号和重复键。",
  conflict: "配置已被其他操作修改。请先复制所需更改，再重新读取文件。",
  unavailable: "无法访问当前账户的配置，请检查存储空间或重新连接。",
  size: "配置文件不能超过 512 KB。",
};

export async function openConfigEditor(invoke: (command: object) => Promise<unknown>) {
  if (document.getElementById("solnext-config-editor")) return;
  const dialog = document.createElement("dialog");
  dialog.id = "solnext-config-editor";
  dialog.setAttribute("aria-labelledby", "solnext-config-name");
  dialog.style.cssText = "pointer-events:auto;margin:auto;padding:16px;border:0;border-radius:18px;width:min(94vw,640px);height:min(80dvh,700px);color:var(--color-token-foreground,CanvasText);background:var(--color-token-dropdown-background,Canvas);box-shadow:0 8px 60px #0004";
  // Keep file contents out of markup, browser storage, and the conversation.
  dialog.innerHTML = `<div style="display:flex;flex-direction:column;gap:12px;height:100%">
    <strong id="solnext-config-name">config.toml</strong>
    <textarea aria-label="当前账户配置" autocapitalize="off" autocomplete="off" autocorrect="off" spellcheck="false"
      style="flex:1;min-height:0;resize:none;border:1px solid #8886;border-radius:10px;padding:10px;white-space:pre;overflow:auto;font:14px/1.5 monospace;color:inherit;background:transparent;user-select:text"></textarea>
    <p role="status" aria-live="polite" style="font-size:13px"></p>
    <div style="display:flex;gap:8px;justify-content:flex-end">
      <button type="button">重新读取</button><button type="button">取消</button><button type="button">保存</button>
    </div></div>`;
  const area = dialog.querySelector("textarea")!;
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
  function update() {
    save.disabled = busy || !revision || area.value === original;
    save.style.opacity = save.disabled ? "0.4" : "1";
    area.readOnly = busy || !revision;
    reload.disabled = busy;
    cancel.disabled = saving;
    cancel.textContent = revision && area.value === original ? "关闭" : "取消";
  }
  async function run(write: boolean) {
    if (busy) return;
    busy = true;
    saving = write;
    update();
    status.textContent = write ? "正在保存…" : "正在读取…";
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
      status.textContent = write ? "已保存，部分更改需重新连接后生效。" : "当前账户的配置可能含有敏感信息，请勿分享。";
    } catch { status.textContent = errors.unavailable; }
    finally { busy = saving = false; update(); }
  }
  area.oninput = () => { status.textContent = ""; update(); };
  reload.onclick = () => {
    if (area.value !== original && reload.textContent !== "丢弃更改") {
      reload.textContent = "丢弃更改";
      status.textContent = "重新读取将丢弃未保存的更改。";
      return;
    }
    reload.textContent = "重新读取";
    void run(false);
  };
  save.onclick = () => { void run(true); };
  cancel.onclick = () => dialog.close();
  dialog.oncancel = event => { if (saving) event.preventDefault(); };
  dialog.onclose = () => { area.value = original = ""; dialog.remove(); };
  dialog.addEventListener("keydown", event => event.stopPropagation());
  document.body.append(dialog);
  dialog.showModal();
  await run(false);
}
