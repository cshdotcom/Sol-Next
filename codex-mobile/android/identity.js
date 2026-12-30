/* The 26.1103 renderer owns each button, command, draft and project. Relabel
 * only the application's own chrome. No changes to routes or input events. */
(() => {
  "use strict";
  const root = document.documentElement;
  if (root.hasAttribute("data-codex-identity")) return;
  root.setAttribute("data-codex-identity", "");
  const name =
    /(?<![\w./-])(?:ChatGPT(?: Work)?|Codex)(?![\w/-]|\.\w| (?:CLI|Cloud|Web|Plus|Pro|Enterprise|Business)\b)/g;
  const brand = (text) => text.replace(name, value => value === "Codex" ? value : "Codex");
  const composer = '[data-codex-composer-root] [data-codex-composer][role="textbox"]';
  const welcome = '[class~="group/home-composer-layout"] .heading-xl > [class~="group/title"]';
  const sections = "h1.heading-xl + .text-secondary";
  const settings = "nav.sidebar-navigation:has(#settings-search)";
  const panel = '[class~="group/settings"]';
  const menus = '[role="menu"][aria-labelledby]';
  const appName = /^(?:ChatGPT(?: Work)?|Codex)$/;
  const hints = new Map([
    ["运行", "让 codex go 操作虚拟屏"],
    ["补充", "补充任务要求"],
    ["暂不能补充", "暂不能补充虚拟屏任务"],
    ["输入", "输入要发送到虚拟屏的文字"],
    ["连接", "连接虚拟屏后继续"],
    ["启动中", "正在启动虚拟屏…"],
  ]);
  const hintsEn=new Map([["运行","Ask Codex to use the virtual screen"],["补充","Add task instructions"],["暂不能补充","Cannot add instructions right now"],["输入","Enter text for the virtual screen"],["连接","Connect the virtual screen to continue"],["启动中","Starting virtual screen…"]]);
  const tr = (zhKey, enFallback) => {
    const fn = window.__codexMobileI18n?.t;
    if (typeof fn === "function") return fn(zhKey, root.lang);
    return /^zh(?:[-_]|$)/i.test(root.lang || "zh") ? zhKey : (enFallback || zhKey);
  };
  const originals = new WeakMap();
  const editors = new Set();

  function updateHint(editor) {
    editors.add(editor);
    const live = editor.getAttribute("aria-label");
    if (live !== editor.dataset.codexHint) originals.set(editor, live);
    const original = originals.get(editor);
    const actionKey = root.dataset.codexAction || "运行";
    const zhHint = hints.get(actionKey) || hints.get("运行");
    const enHint = hintsEn.get(actionKey) || hintsEn.get("运行");
    const hint = root.hasAttribute("data-phone-wide") ? original : root.hasAttribute("data-codex-task")
      ? tr(zhHint, enHint)
      : original && brand(original);
    // Keep the original ProseMirror decoration and all text in the draft.
    if (hint && hint !== original) {
      if (editor.dataset.codexHint !== hint) editor.dataset.codexHint = hint;
      if (editor.style.getPropertyValue("--codex-mobile-hint") !== JSON.stringify(hint))
        editor.style.setProperty("--codex-mobile-hint", JSON.stringify(hint));
    } else if (editor.hasAttribute("data-codex-hint")) {
      editor.removeAttribute("data-codex-hint");
      editor.style.removeProperty("--codex-mobile-hint");
    }
    if (live !== hint) {
      if (hint == null) editor.removeAttribute("aria-label");
      else editor.setAttribute("aria-label", hint);
    }
  }

  // Touch only direct text nodes, never nested file links, inputs or buttons.
  function label(el, pattern = appName) {
    for (const node of el.childNodes) {
      if (node.nodeType !== Node.TEXT_NODE || !pattern.test(node.data.trim())) continue;
      const text = brand(node.data);
      if (text !== node.data) node.data = text;
    }
  }
  function aria(el) {
    const value = el.getAttribute("aria-label");
    if (value && value !== brand(value)) el.setAttribute("aria-label", brand(value));
  }

  function updateChrome(el) {
    if (el.matches("head title")) {
      label(
        el,
        /^(?:(?:设置|技能|插件|定时任务|新聊天|Settings|Skills|Plugins|Scheduled tasks|New chat) [|–-] )?(?:ChatGPT(?: Work)?|Codex)$/,
      );
    } else if (el.matches(welcome)) {
      label(el, /^(?:(?:欢迎使用|欢迎来到|Welcome to) )?(?:ChatGPT(?: Work)?|Codex)[!！]?$/);
    } else if (el.matches(sections)) {
      if (/^(插件|技能|定时任务|Plugins|Skills|Scheduled tasks)$/.test(el.previousElementSibling.textContent))
        label(
          el,
          /^(?:连接插件，让|通过任务专用技能扩展|让 .+ 安排任务|询问 .+，让其安排任务|Connect plugins|Extend |Ask .+ to schedule)/i,
        );
    }
  }

  const theme = 'button:is([aria-label$="代码主题"],[aria-label$="code theme" i])';
  function updateMenu(menu) {
    const owner = document.getElementById(menu.getAttribute("aria-labelledby"));
    if (!owner) return;
    if (owner.matches(theme)) {
      for (const el of menu.querySelectorAll("span.truncate,span.font-medium"))
        label(el, /^(?:ChatGPT(?: Work)?|Codex)(?: 主题| themes)?$/i);
    } else if (owner.matches('[data-composer-navigation-target="permissions"]')) {
      for (const el of menu.querySelectorAll(".text-codex-description span"))
        label(el, /^(?:应如何批准|How should .+ actions be approved)/);
    } else if (owner.matches("[data-codex-browser-destination]")) {
      for (const el of menu.querySelectorAll("[data-menu-row-content] span.text-sm")) label(el);
    }
  }

  // Only renderer-supplied settings labels. Avoid custom instructions, paths,
  // profile names, model IDs, extension metadata and raw configuration values.
  const settingsText =
    /^(?:默认情况下，.+ 可以读取和编辑|当 .+ 以完整访问权限运行时|在 .+ 运行任务时|压缩较早的本地聊天历史记录|允许 .+ 使用已安装的插件|在 .+ 运行时将后续消息|设置 .+ 完成后何时|选择 .+ (?:何时请求批准|运行命令时的权限范围|访问网络的方式|回复包含细节的详细程度|总结其推理的方式|合并 Pull Request 的方式)|(?:启用 |删除 (?:.+ 上的全部 )?)?(?:Codex|ChatGPT(?: Work)?) (?:记忆(?:功能)?|指令)$|配置 .+ 在 .+ 上管理记忆的方式|管理 .+ 如何使用你电脑上的其他应用程序|截图可帮助 .+ 更好地理解和处理评论|.+ 创建新分支时使用的前缀|从 .+ (?:推送时使用 --force-with-lease|创建 PR 时默认使用草稿 Pull Request)|本地环境用于指导 .+ 如何为项目设置工作树|(?:Codex|ChatGPT) (?:设置|依赖项)$|编辑后重启 .+ 以应用更改|启用 .+ 依赖项$|(?:允许|选择) .+ (?:安装并提供随附的|在计划模式之外提问|发现并调用网站提供的工具|在网站上的访问权限|编辑文件时使用工作树的方式)|用于 .+ 的指令，会在桌面端和网页端同步|在 .+ 中开启自定义，即可编辑|(?:无法加载|正在加载|未能更新) .+ 通知设置$|(?:Allow|Choose how|Choose when) (?:ChatGPT|Codex) (?:to use installed plugins|to ask questions|to install and provide|asks for approval|accesses the web|summarizes|merges pull requests)|Restart (?:ChatGPT|Codex) after editing|(?:ChatGPT|Codex) (?:instructions|memories|dependencies|settings)$)/;
  let activeRail;
  function updateRail(nav) {
    const rail = nav?.closest("aside.app-shell-left-panel, .settings-dialog-sidebar");
    if (activeRail === rail && (!rail || rail.querySelector("[data-settings-all]"))) return;
    activeRail?.removeAttribute("data-codex-settings-rail");
    activeRail?.removeAttribute("data-settings-expanded");
    rail?.setAttribute("data-codex-settings-rail", "");
    activeRail = rail;
    const header = rail?.querySelector("[data-sidebar-primary-navigation], nav > div > div:first-child");
    if (!header || header.querySelector("[data-settings-all]")) return;
    const more = document.createElement("button");
    more.type = "button";
    more.dataset.settingsAll = "";
    more.setAttribute("aria-label", tr("全部设置", "All settings"));
    more.setAttribute("aria-expanded", "false");
    more.innerHTML = '<svg viewBox="0 0 20 20" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"><path d="m5 8 5 5 5-5"/></svg>';
    more.onclick = () => {
      if (!clearSearch(rail)) expandSettings(rail, !rail.hasAttribute("data-settings-expanded"));
    };
    header.append(more);
  }
  function expandSettings(rail, value) {
    rail.toggleAttribute("data-settings-expanded", value);
    rail.querySelector("[data-settings-all]")?.setAttribute("aria-expanded", String(value));
    if (!value) requestAnimationFrame(() => {
      const selected = rail.querySelector('[data-settings-panel-slug][aria-current="page"]');
      selected?.scrollIntoView({block:"nearest",inline:"nearest",behavior:"instant"});
    });
  }
  function clearSearch(rail) {
    const input = rail.querySelector("#settings-search");
    if (!input?.value) return false;
    const clear =
      input.closest("[data-sidebar-header-search]")?.querySelector("button") ||
      input.closest("nav")?.querySelector("[data-sidebar-primary-navigation] > div button, nav > div > div:first-child > div button");
    if (!clear) return false;
    clear.click();
    input.blur();
    expandSettings(rail, false);
    return true;
  }
  // A search field autofocus on every settings mount pops up the Android
  // keyboard even if the user only wants to switch a preference.
  const focused = new WeakSet();
  let touched;
  document.addEventListener("pointerdown", e => { touched=e.target.id==="settings-search"; },true);
  document.addEventListener("focus", e => {
    if (e.target.id !== "settings-search" || focused.has(e.target)) return;
    focused.add(e.target);
    if (!touched && matchMedia("(max-width:768px)").matches) e.target.blur();
  },true);
  document.addEventListener("click", e => {
    if (!activeRail || !matchMedia("(max-width:768px)").matches ||
        !e.target.closest?.("[data-codex-settings-rail] :is([data-settings-nav-scroll-container], nav .overflow-y-auto) button")) return;
    const rail = activeRail;
    if (rail.hasAttribute("data-settings-expanded") || rail.querySelector("#settings-search")?.value)
      requestAnimationFrame(() => { if (activeRail === rail && !clearSearch(rail)) expandSettings(rail,false); });
  },true);
  window.codexSettingsBack = () => {
    const rail = activeRail;
    if (!rail?.isConnected) return false;
    if (clearSearch(rail)) return true;
    if (rail.hasAttribute("data-settings-expanded")) { expandSettings(rail,false); return true; }
    const back = rail.querySelector('[data-sidebar-primary-navigation] > button[role="link"], nav > div > div:first-child > button[role="link"]');
    back?.click();
    return !!back;
  };
  function updateSettings(page) {
    const heading = page.querySelector("header h1, .settings-dialog-panel-header h1")?.textContent;
    if (heading === "外观" || heading === "Appearance") {
      for (const el of page.querySelectorAll(theme + " span.truncate")) label(el);
    }
    if (heading === "浏览器" || heading === "Browser") {
      for (const el of page.querySelectorAll('button[aria-haspopup="menu"]')) {
        if (!/^(?:默认浏览器|Default browser|ChatGPT(?: Work)?|Codex)$/.test(el.textContent)) continue;
        if (!el.hasAttribute("data-codex-browser-destination"))
          el.setAttribute("data-codex-browser-destination", "");
        for (const span of el.querySelectorAll(":scope > span")) label(span);
      }
    }
    for (const el of page.querySelectorAll(
      "div.text-secondary,p.text-secondary,span.text-secondary,.text-codex-description,div.text-default,div.text-secondary > div.select-none,div.text-wrap > div > div:not([class])",
    )) {
      if (el.closest(privateContent)) continue;
      label(el, settingsText);
      if (
        /^(?:通知|Notifications)$/.test(heading) &&
        el.matches("div.text-default") &&
        !el.closest("button,[role=option],a")
      )
        label(el);
      if (el.textContent === "The original Codex companion.") {
        const sibling = el.parentElement.querySelector("div.text-default");
        if (sibling) label(sibling);
        label(el, /^The original Codex companion\.$/);
      }
    }
    for (const el of page.querySelectorAll("button[aria-label]")) {
      if (
        /^(?:启用 (?:Codex|ChatGPT) (?:记忆|依赖项)|编辑 (?:Codex|ChatGPT) 自定义指令|(?:Enable|Edit) (?:Codex|ChatGPT) (?:memories|dependencies|custom instructions))$/.test(
          el.getAttribute("aria-label"),
        )
      )
        aria(el);
    }
    for (const el of page.querySelectorAll("input[placeholder],textarea[placeholder]")) {
      const value = el.getAttribute("placeholder");
      if (
        /^(?:希望 ChatGPT 记住的兴趣、价值观或偏好|ChatGPT 应该怎么称呼你？|希望 ChatGPT 在语音输入时识别的词语)$/.test(
          value,
        )
      )
        el.setAttribute("placeholder", brand(value));
    }
  }

  const privateContent =
    '[data-thread-user-message-navigation-content],[data-markdown-text-style="assistant-message"],[contenteditable="true"],pre,code,[data-thread-title],[data-message-id],[data-message-author-role],[data-turn-id],[data-testid^="conversation-turn"],[data-plugin-id],[data-skill-id],[data-model-id]';
  const notices =
    '[role="status"],[role="alert"],[role="alertdialog"],[role="dialog"] h2,[role="dialog"] [id$="-description"]';
  // Only stock UI copy. Do not touch account providers, external tools, links or model labels.
  const noticeText =
    /^(?:正在(?:启动|打开|连接(?:到)?|加载) (?:ChatGPT|Codex)[…。.! ]*|(?:ChatGPT|Codex) (?:遇到了问题|无法加载你的配置。请检查配置，然后重启并重试。|正在(?:工作|思考|运行|处理)[…。.! ]*|设置|可根据需要创建工作树，将修改与你的修改分开。)|请重试。如果问题持续出现，请更新 ChatGPT。|是否允许 (?:ChatGPT|Codex) (?:创建工作树|更改其设置)？|(?:Loading|Starting|Connecting to|Opening) (?:ChatGPT|Codex)[…. ]*|(?:ChatGPT|Codex) (?:is (?:thinking|working|running)|ran into a problem)[…. ]*)$/i;
  const permissionText =
    /^(?:(?:ChatGPT|Codex) (?:将能够在未经你许可的情况下运行命令|将能够在未经您许可的情况下，在这台计算机|可以在未经你批准的情况下编辑任何文件|可在工作时自动批准符合条件的操作)|开启 Ultra 和完整访问权限后，(?:ChatGPT|Codex) 可在未经询问的前提下|选中后，(?:ChatGPT|Codex) 可以访问互联网，并在无需请求批准的情况下读取和编辑文件)/;
  function updateNotice(el) {
    label(el, noticeText);
    label(el, permissionText);
    if (noticeText.test(el.getAttribute("aria-label") || "")) aria(el);
    for (const child of el.querySelectorAll("span,p,div,h2")) {
      if (!child.childElementCount && !child.closest(privateContent + ',a,button,[role="option"]')) {
        label(child, noticeText);
        label(child, permissionText);
      }
    }
  }

  // Queue the owning UI element, never a global rescan. New subtrees are inspected
  // once on insertion. Streaming text and ProseMirror edits skip the queue entirely.
  const watched = ["head title", menus, panel, welcome, settings, sections, composer, notices].join(
    ",",
  );
  const dirty = new Set();
  const textOwners = new WeakSet();
  let scheduled = false;
  function queue(el) {
    if (!el) return;
    dirty.add(el);
    if (scheduled) return;
    scheduled = true;
    requestAnimationFrame(() => {
      scheduled = false;
      for (const editor of editors) if (!editor.isConnected) editors.delete(editor);
      if (
        activeRail &&
        (!activeRail.isConnected || (dirty.has(activeRail) && !activeRail.querySelector(settings)))
      )
        updateRail(null);
      for (const el of dirty) {
        if (!el.isConnected) continue;
        if (el.matches(composer)) {
          updateHint(el);
          continue;
        }
        if (el.closest(privateContent)) continue;
        // React can replace text in place. Observe that only on chrome we
        // relabel, so typing and streaming tokens never create text records.
        if (!textOwners.has(el) && el.matches(watched)) {
          observer.observe(el, { characterData: true, subtree: true });
          textOwners.add(el);
        }
        if (el.matches(settings)) updateRail(el);
        else if (el.matches(panel)) updateSettings(el);
        else if (el.matches(menus)) updateMenu(el);
        else if (el.matches(notices)) updateNotice(el);
        else updateChrome(el);
      }
      dirty.clear();
    });
  }

  function inserted(node) {
    if (node.nodeType !== Node.ELEMENT_NODE) return;
    if (node.matches(watched)) queue(node);
    if (!node.childElementCount || node.matches(privateContent)) return;
    for (const el of node.querySelectorAll(watched)) queue(el);
  }
  function textOnlyChildList(record) {
    if (record.type !== "childList") return false;
    const added = record.addedNodes, removed = record.removedNodes;
    return (added.length === 1 || removed.length === 1) &&
      (!added.length || (added.length === 1 && added[0].nodeType === Node.TEXT_NODE)) &&
      (!removed.length || (removed.length === 1 && removed[0].nodeType === Node.TEXT_NODE));
  }
  const observer = new MutationObserver((records) => {
    for (const record of records) {
      if (textOnlyChildList(record)) continue;
      const el = record.target.nodeType === Node.TEXT_NODE ? record.target.parentElement : record.target;
      if (!el || !el.isConnected) continue;
      if (record.type === "attributes" && el.matches(composer)) {
        queue(el);
        continue;
      }
      if (el.closest(privateContent)) continue;
      if (activeRail && !activeRail.isConnected) queue(activeRail);
      const owner = el.closest(watched);
      if (owner) queue(owner);
      if (record.type === "childList") for (const node of record.addedNodes) inserted(node);
    }
  });
  observer.observe(root, {
    childList: true,
    subtree: true,
    attributes: true,
    attributeFilter: ["aria-label", "aria-labelledby", "placeholder"],
  });
  new MutationObserver(() => {
    const all=activeRail?.querySelector("[data-settings-all]");
    if(all)all.setAttribute("aria-label", tr("全部设置", "All settings"));
    for (const editor of editors) queue(editor);
  }).observe(root, { attributes: true, attributeFilter: ["data-codex-task", "data-codex-action","data-phone-wide","lang"] });
  inserted(root);
})();
