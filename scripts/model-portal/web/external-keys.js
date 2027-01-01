// Copyright 2026 重阳. SPDX-License-Identifier: Apache-2.0
// Only the portal's existing temporary session authenticates management calls.
// No session writes, third-party assets, URL parameters or background API calls.
(() => {
  "use strict";
  const allowed = () => window.isSecureContext && window.top === window &&
    location.origin === "https://api.solnext.app" && !location.username && !location.password &&
    /^\/(dashboard|usage|orders|topup)$/.test(location.pathname);
  if (!allowed()) return;
  const root = document.documentElement;
  const endpoint = "/api/v1/go/external-keys";
  const base = "https://api.solnext.app/v1";
  const capabilities = new Map([["go-gpt-6.3-astra","text"],["go-claude-opus-5-5","vision"],["go-claude-fable-5-1","vision"],["go-grok-4.7","vision"],["go-grok-4.7-latest","text"],["go-kimi-k3.1-pro","text"],["go-qwen4-max","vision"],["go-glm-5.4","text"],["go-minimax-m4","vision"],["go-gpt-6.2-astra","text"],["go-gpt-6.2-sol","text"],["go-gpt-6-astra","text"],["go-claude-opus-5","vision"],["go-claude-fable-5","vision"],["go-claude-sonnet-5-5","vision"],["go-grok-4.6","vision"],["go-kimi-k3-1","vision"],["go-qwen3.8-max","vision"],["go-gpt-6.1-sol","text"],["go-gpt-6.1-terra","vision"],["go-gpt-6-sol","text"],["go-gpt-5.6-sol","text"],["go-gpt-5.6-terra","text"],["go-claude-opus-4-8","text"],["go-claude-opus-4-7","text"],["go-claude-opus-4-6","vision"],["go-claude-sonnet-5","vision"],["go-claude-sonnet-4-6","text"],["go-grok-4.5","vision"],["go-grok-4.5-latest","text"],["go-grok-latest","text"],["go-kimi-k3","vision"],["go-grok-4.7-build-fast","vision"],["go-codex-auto-review","text"],["go-claude-haiku-5-5","vision"],["go-glm-5.3-flashx","vision"],["go-glm-5.3-flash","text"],["go-qwen3.8-flash","vision"]]);
  const paths = new Map([
    ["chat","/chat/completions"], ["image","/images/generations"], ["video","/videos"],
    ["speech","/audio/speech"], ["transcription","/audio/transcriptions"]
  ]);
  const validModelID = value => typeof value === "string" && /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,159}$/.test(value)
    && !/^(?:sk-|go_web_)/i.test(value);
  function readModels(result) {
    // Older deployments provide a single model. Never guess extra models or send data to an advertised host.
    if (result.models === undefined && Number.isSafeInteger(result.limit) && result.limit > 0 && validModelID(result.model)) {
      return [{id:result.model,display_name:result.model,capability:"chat",recommended:false}];
    }
    if (result.limit !== null || !Array.isArray(result.models)) throw new Error();
    const seen = new Set();
    const models = [];
    for (const item of result.models) {
      if (!item || !validModelID(item.id) || seen.has(item.id) ||
          typeof item.display_name !== "string" || item.display_name.length > 160 || !item.display_name.trim() ||
          /[\x00-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]/.test(item.display_name) ||
          typeof item.recommended !== "boolean" || typeof item.capability !== "string") throw new Error();
      seen.add(item.id);
      if (paths.has(item.capability) && item.available !== false) {
        const {id, display_name, capability, recommended} = item;
        models.push({id, display_name, capability, recommended});
      }
    }
    return models;
  }
  const idPattern = /^[0-9a-f]{32}$/;
  const validName = name => typeof name === "string" && name.trim() === name && name.length > 0 &&
    Array.from(name).length <= 32 && !/[\x00-\x1f\x7f-\x9f]/.test(name);
  const validRecord = item => item && typeof item.id === "string" && idPattern.test(item.id) &&
    validName(item.name) && typeof item.suffix === "string" && /^[a-f0-9]{6}$/.test(item.suffix) &&
    Number.isSafeInteger(item.created_at_ms) && item.created_at_ms > 0 && item.created_at_ms < 8640000000000000;
  // Project only the displayed fields. A create response must never enter the list.
  const metadata = ({id, name, suffix, created_at_ms}) => ({id, name, suffix, created_at_ms});
  const make = (tag, cls, text) => {
    const node = document.createElement(tag);
    if (cls) node.className = "gek-" + cls;
    if (text) node.textContent = text;
    return node;
  };
  function button(label, action, cls = "button") {
    const b = make("button", cls, label);
    b.type = "button";
    b.addEventListener("click", action);
    return b;
  }
  function session() {
    try {
      if (!allowed() || !/^(paid|trial|spent|empty|available)$/.test(root.dataset.goCredit)) return null;
      const user = JSON.parse(localStorage.getItem("auth_user"));
      const until = Number(localStorage.getItem("token_expires_at"));
      const handle = localStorage.getItem("auth_token");
      if (user?.role !== "user" || user.status !== "active" || !Number.isSafeInteger(user.id) || user.id < 1 ||
          !Number.isSafeInteger(until) || until <= Date.now() || !/^go_web_[a-f0-9]{64}$/.test(handle)) return null;
      if (location.pathname === "/topup" && (document.getElementById("details")?.hidden !== false ||
          document.getElementById("account")?.textContent !== "#" + user.id)) return null;
      return {id:user.id, until, handle, empty:user.credit_available === false || user.balance === 0};
    } catch { return null; }
  }

  let owner, view, stopped = false;
  function mount(anchor, auth) {
    const path = location.pathname;
    const lang = anchor.lang;
    const tr = (cn, en) => lang.startsWith("zh") ? cn : en;
    const paid = () => root.dataset.goCredit === "paid";
    const shell = make("details");
    shell.id = "go-external-keys";
    shell.lang = lang;
    const summary = make("summary");
    const caption = make("span", "caption");
    const heading = make("div", "heading");
    heading.append(make("strong", "", tr("API 接入", "API access")),
      make("span", "subtitle", tr("连接外部工具与应用", "Connect apps and tools")));
    summary.append(heading, caption);
    const body = make("div", "body");
    const status = make("p", "status");
    status.setAttribute("role", "status");
    status.setAttribute("aria-live", "polite");
    const content = make("div", "content");
    const empty = make("p", "empty", tr("余额已用尽，充值后才能调用模型。", "Your balance is empty. Top up before calling the model."));
    body.append(status, empty, content);
    shell.append(summary, body);

    let list = [], eligible = false, loaded = false, pending = null, secret = null;
    let models = [], selected = "", modern = false, page = 0, filter = "";
    let expiryTimer, watchTimer, paidBefore, denied = false;
    const same = s => auth && s && s.id === auth.id && s.until === auth.until && s.handle === auth.handle;
    const attached = () => !stopped && shell.isConnected && anchor.isConnected &&
      shell.previousElementSibling === anchor && location.pathname === path && anchor.lang === lang;
    function wipe() {
      if (secret) secret.textContent = "";
      secret = null;
    }
    function clear() {
      pending?.abort();
      pending = null;
      clearInterval(watchTimer);
      wipe();
      list = [];
      models = [];
      filter = "";
      page = 0;
      modern = false;
      loaded = eligible = false;
      content.replaceChildren();
      status.textContent = "";
      body.removeAttribute("aria-busy");
    }
    function destroy() {
      folds.disconnect();
      clearTimeout(expiryTimer);
      clear();
      selected = "";
      auth = null;
      shell.remove();
    }
    function current() {
      if (!auth || !attached() || !same(session())) {
        if (auth) sync();
        return false;
      }
      return shell.open && !denied;
    }
    function actionable() {
      return current() && !document.hidden && !pending;
    }
    function message(text) {
      if (status.textContent !== text) status.textContent = text;
    }
    function copyRow(label, value) {
      const box = make("div", "copy");
      const field = make("div", "field");
      const code = make("code", "", value);
      if (value.startsWith(base + "/")) {
        code.replaceChildren(base,document.createElement("wbr"),value.slice(base.length));
      }
      code.dir = "ltr";
      code.translate = false;
      field.append(make("span", "", label), code);
      const hint = make("span", "manual");
      hint.setAttribute("role", "status");
      const labelCopy = tr("复制", "Copy");
      const copy = button(labelCopy, async e => {
        if (!e.isTrusted || !actionable() || !code.isConnected || !code.textContent) return;
        let ok = false;
        try { await navigator.clipboard.writeText(code.textContent); ok = true; } catch {}
        if (!current() || !code.isConnected) return;
        copy.textContent = ok ? tr("已复制", "Copied") : labelCopy;
        hint.textContent = ok ? "" : tr("请选中文字手动复制。", "Select the text and copy it manually.");
        if (ok) message(copy.textContent);
      });
      copy.addEventListener("blur", () => { copy.textContent = labelCopy; });
      copy.setAttribute("aria-label", tr("复制", "Copy ") + label);
      box.append(field, copy, hint);
      return {box, code};
    }
    function createControls() {
      const form = make("div", "create");
      const input = make("input");
      const label = tr("密钥名称", "Key name");
      input.type = "text";
      input.autocomplete = "off";
      input.spellcheck = false;
      input.placeholder = tr("例如，工作电脑", "e.g. Work laptop");
      input.setAttribute("aria-label", label);
      const submit = () => {
        if (!actionable() || !paid() || !loaded || !eligible || !input.isConnected) return;
        const name = input.value.trim();
        if (!validName(name) || /[\x00-\x1f\x7f-\x9f]/.test(input.value)) {
          message(tr("名称需为 1 至 32 个字符，不能包含控制字符。", "Use 1–32 characters with no control characters."));
          input.focus();
          return;
        }
        const request_id = Array.from(crypto.getRandomValues(new Uint8Array(16)),
          n => n.toString(16).padStart(2, "0")).join("");
        request({action:"create", name, request_id});
      };
      input.addEventListener("keydown", e => {
        if (e.key === "Enter" && !e.isComposing && !e.repeat) { e.preventDefault(); submit(); }
      });
      const wrapper = make("label", "", label);
      wrapper.append(input);
      form.append(wrapper, button(tr("创建密钥", "Create key"), submit, "primary"));
      return form;
    }
    function record(item) {
      const row = make("div", "item");
      const info = make("div", "field");
      const title = make("bdi", "", item.name);
      const end = "••••" + item.suffix;
      info.append(title, make("span", "", end + " · " + new Date(item.created_at_ms).toLocaleDateString(lang)));
      const revoke = button(tr("撤销", "Revoke"), () => {
        if (!actionable() || !row.isConnected || revoke.hidden) return;
        const confirm = make("div", "confirm");
        const cancel = button(tr("取消", "Cancel"), () => {
          if (!actionable() || !confirm.isConnected) return;
          confirm.remove();
          revoke.hidden = false;
          revoke.focus();
        });
        const yes = button(tr("确认撤销", "Confirm revoke"), () => {
          if (actionable() && yes.isConnected) request({action:"revoke",id:item.id});
        }, "danger");
        confirm.append(make("p", "", tr("撤销后，使用此密钥的工具将立即停用它。", "Clients using this key will lose access immediately.")), cancel, yes);
        revoke.hidden = true;
        row.append(confirm);
        cancel.focus();
      }, "danger");
      revoke.setAttribute("aria-label", tr("撤销 ", "Revoke ") + end);
      row.append(info, revoke);
      return row;
    }
    function connections() {
      const area = make("div","connect");
      if (!models.length) {
        area.append(make("p","",tr("暂无可用型号。请稍后刷新列表。","No models are available. Refresh the list later.")));
        return area;
      }
      const kinds = {
        chat:tr("对话","Chat"), image:tr("图片","Images"), video:tr("视频","Video"),
        speech:tr("语音合成","Speech"), transcription:tr("转写","Transcription")
      };
      const tips = {
        chat:tr("支持 Chat Completions、无状态 Responses 和 Messages。请携带完整历史，不使用托管工具。",
          "Chat Completions, stateless Responses and Messages. Send full history without hosted tools."),
        image:tr("选择图片生成接口。用 prompt 描述画面，默认生成 1 张。",
          "Choose image generation. Describe the image in prompt. The default is one image."),
        video:tr("选择视频生成接口，用 duration 指定 1 至 15 秒。提交后通过 GET /videos/{id} 查询进度，完成后从 /videos/{id}/content 下载。",
          "Use the video endpoint with duration set to 1–15 seconds. Poll GET /videos/{id}, then download /videos/{id}/content."),
        speech:tr("选择语音合成接口，将要朗读的文字填入 input。","Choose speech synthesis. Put your text in input."),
        transcription:tr("选择转写接口，上传 WAV 音频。","Choose transcription and upload a WAV file.")
      };
      const picker = make("select","picker");
      picker.autocomplete = "off";
      const label = make("label", "choice", tr("可用模型","Available models") + " · " + models.length);
      // A saved choice in this panel always wins. The catalog may still flag the previous recommendation.
      const featured = models.find(m => m.capability === "chat" && m.id === "go-gpt-6.3-astra") ||
        models.find(m => m.capability === "chat" && m.recommended);
      const preferred = models.find(m => m.id === selected) || featured || models[0];
      const nameCounts = new Map();
      for (const m of models) nameCounts.set(m.display_name,(nameCounts.get(m.display_name) || 0) + 1);
      for (const [kind, title] of Object.entries(kinds)) {
        const group = make("optgroup");
        group.label = title;
        const options = models.filter(m => m.capability === kind);
        if (kind === "chat" && featured) options.sort((a,b) => Number(b === featured) - Number(a === featured));
        for (const m of options) {
          // Distinguish aliases that share a display name.
          const suffix = nameCounts.get(m.display_name) > 1 ? " · " + m.id : "";
          const recommended = kind === "chat" ? m === featured : m.recommended;
          const option = make("option","",m.display_name + suffix + (recommended ? tr(" · 推荐"," · Recommended") : ""));
          option.value = m.id;
          option.selected = m.id === preferred.id;
          group.append(option);
        }
        if (group.childElementCount) picker.append(group);
      }
      label.append(picker);
      const detail = make("div","settings");
      function showModel() {
        const model = models.find(m => m.id === picker.value);
        if (!model) { detail.replaceChildren(); return; }
        const url = base + paths.get(model.capability);
        detail.replaceChildren(make("p","protocol",tips[model.capability]),
          copyRow("Base URL",base).box,copyRow(tr("模型 ID","Model ID"),model.id).box,
          copyRow(tr("完整请求地址 · POST","Full endpoint · POST"),url).box);
        if (modern && model.capability === "chat") {
          const tested = capabilities.get(model.id);
          if (tested) detail.prepend(make("strong","protocol",tested === "vision" ?
            tr("文本 · 看图 · 工具调用","Text · Image input · Tools") : tr("文本 · 工具调用","Text · Tools")));
          detail.append(copyRow("Responses · POST",base + "/responses").box,
            copyRow("Messages · POST",base + "/messages").box);
        }
      }
      picker.addEventListener("change", () => {
        if (!actionable() || !picker.isConnected) return;
        selected = picker.value;
        showModel();
        if (!secret) message("");
      });
      showModel();
      area.append(label,detail);
      return area;
    }
    // Limit DOM work to one page while keeping every returned key searchable and revocable.
    function records() {
      const area = make("div","records");
      const rows = make("div","rows");
      const pager = make("div","pager");
      const count = make("span","page");
      count.setAttribute("role","status");
      const previous = button(tr("上一页","Previous"), () => {
        if (actionable() && area.isConnected && page > 0) { page--; draw(); }
      });
      const next = button(tr("下一页","Next"), () => {
        if (actionable() && area.isConnected) { page++; draw(); }
      });
      pager.append(previous,count,next);
      const pageSize = 10;
      const search = make("input","search");
      search.type = "search";
      search.placeholder = tr("按名称或末六位查找密钥","Find a key by name or last six characters");
      search.setAttribute("aria-label",search.placeholder);
      search.autocomplete = "off";
      search.spellcheck = false;
      search.value = filter;
      function draw() {
        const query = filter.trim().toLowerCase();
        const matches = query ? list.filter(item => item.name.toLowerCase().includes(query) || item.suffix.includes(query)) : list;
        const pages = Math.max(1,Math.ceil(matches.length/pageSize));
        page = Math.max(0,Math.min(page,pages-1));
        previous.disabled = !page;
        next.disabled = page + 1 >= pages;
        pager.hidden = pages === 1;
        count.textContent = (page+1) + " / " + pages;
        rows.replaceChildren(...matches.slice(page*pageSize,(page+1)*pageSize).map(record));
        if (!matches.length) rows.append(make("p","",query ? tr("没有匹配的密钥。","No matching keys.") : tr("暂无有效密钥。","No active keys.")));
      }
      search.addEventListener("input", () => {
        if (!actionable() || !area.isConnected) return;
        filter = search.value;
        page = 0;
        draw();
      });
      if (list.length > pageSize || filter) area.append(search);
      area.append(rows,pager);
      draw();
      return area;
    }
    function render(oneTime) {
      wipe();
      const canCreate = paid() && eligible;
      const frag = document.createDocumentFragment();
      frag.append(make("p", "intro", modern ?
        tr("可为每个工具单独创建密钥，数量不限。Codex Go 不另设并发上限。所有密钥与 App 共用余额，实际吞吐量取决于上游限制及服务负载。",
          "Create as many keys as you need. Codex Go adds no concurrency cap. All keys share the app balance. Throughput depends on provider limits and service load.") :
        tr("外部工具与 App 共用余额。当前服务返回单个型号，可在下方复制配置。",
          "External tools share your app balance. The service currently lists one model. Copy the settings below.")));
      if (oneTime) {
        const once = make("div", "once");
        const copy = copyRow(tr("新密钥", "New key"), oneTime);
        secret = copy.code;
        once.append(make("strong", "", tr("只显示这一次，请安全保存", "Shown once. Save it securely.")),
          make("p", "", tr("建议先存入密码管理器。离开本页或收起后无法再次查看。", "Save it in a password manager before closing this section or leaving the page.")),
          copy.box, button(tr("我已保存，隐藏密钥", "Saved, hide key"), () => {
            if (!actionable() || !once.isConnected) return;
            message("");
            render();
            summary.focus();
          }));
        frag.append(once);
      }
      frag.append(make("strong", "step", tr("1　创建密钥", "1　Create a key")));
      if (!canCreate) {
        frag.append(make("p", "", paid() ?
          tr("当前账号暂不能创建密钥。已有密钥仍可撤销。", "Key creation is unavailable. You can still revoke existing keys.") :
          tr("首次充值核账后即可创建密钥。已有密钥仍可撤销。", "Create keys after your first top-up is verified. Existing keys can still be revoked.")));
      }
      frag.append(make("p", "warning", tr("仅交给可信的客户端。任何拿到密钥的人都能消费你的余额。",
        "Use only trusted clients. Anyone with a key can spend your balance.")));
      if (canCreate && !oneTime) frag.append(createControls());
      frag.append(make("strong", "step", tr("2　连接外部工具", "2　Connect your tool")),
        connections(),
        make("strong", "step", tr("3　验证连接", "3　Check the connection")),
        make("p", "", tr("客户端可通过 GET /v1/models 查询可用型号。保存配置后可在客户端测试，模型调用按实际用量计费。",
          "Clients can list available models with GET /v1/models. Save your settings and test in your client. Model calls are billed by usage.")));
      const header = make("div", "head");
      header.append(make("strong", "", tr("有效密钥", "Active keys") + " · " + list.length));
      if (!oneTime) header.append(button(tr("刷新", "Refresh"), () => request()));
      frag.append(header,records());
      content.replaceChildren(frag);
      if (secret) secret.hidden = document.hidden;
    }
    function failure(code, action) {
      const notices = {
        401: tr("登录已失效，请从 App 重新打开模型服务。", "Session expired. Reopen model services from the app."),
        403: tr("当前账号无权执行此操作。请刷新权限。", "This action is unavailable for your account. Refresh access."),
        409: tr("密钥状态已变化，请刷新列表后核对。", "Key state changed. Refresh the list to verify it."),
        429: tr("请求过于频繁，请稍后刷新。", "Too many requests. Refresh in a moment."),
        503: tr("服务暂时不可用，请稍后刷新。", "Service unavailable. Refresh later.")
      };
      let note = notices[code] || tr("未能确认结果，请刷新列表。", "Result unknown. Refresh the list.");
      if (action && ![401,403,409,429].includes(code)) note += " " + (action === "create" ?
        tr("请勿重复创建。如出现未保存的新密钥，请先撤销。", "Do not create again. Revoke any new key you could not save.") :
        tr("请确认密钥是否已撤销。", "Check whether the key was revoked."));
      return note;
    }
    async function request(payload) {
      if (!actionable()) return;
      const action = payload?.action;
      const controller = new AbortController();
      pending = controller;
      const timeout = setTimeout(() => controller.abort(), 12000);
      const valid = () => current() && pending === controller;
      wipe();
      body.setAttribute("aria-busy", "true");
      for (const node of content.querySelectorAll("button,input,select")) node.disabled = true;
      message(tr("正在处理…", "Working…"));
      let code = 0;
      try {
        const headers = {Authorization:"Bearer " + auth.handle, Accept:"application/json", "Cache-Control":"no-store"};
        if (payload) headers["Content-Type"] = "application/json";
        else headers["X-Codex-Go-Keys"] = "2";
        const response = await fetch(endpoint, {
          method:payload ? "POST" : "GET", headers, body:payload ? JSON.stringify(payload) : undefined,
          mode:"same-origin", credentials:"omit", cache:"no-store", redirect:"error",
          referrerPolicy:"no-referrer", signal:controller.signal
        });
        if (!valid()) return;
        if (response.status !== (action === "create" ? 201 : 200)) {
          code = response.status;
          throw new Error();
        }
        if (response.redirected || !/^application\/json\b/i.test(response.headers.get("Content-Type") || "")) throw new Error();
        const result = await response.json();
        if (!valid()) return;
        if (controller.signal.aborted) throw new Error();
        if (!action) {
          if (result?.base_url !== base || typeof result.eligible !== "boolean" || !Array.isArray(result.keys) ||
              !result.keys.every(validRecord) || new Set(result.keys.map(k => k.id)).size !== result.keys.length) throw new Error();
          models = readModels(result);
          modern = result.limit === null;
          eligible = result.eligible;
          loaded = true;
          list = result.keys.map(metadata);
          message("");
          render();
        } else if (action === "create") {
          if (!validRecord(result) || result.name !== payload.name || typeof result.key !== "string" ||
              !/^sk-go-[0-9a-f]{64}$/.test(result.key) || !result.key.endsWith(result.suffix) ||
              list.some(k => k.id === result.id)) throw new Error();
          list.unshift(metadata(result));
          filter = "";
          page = 0;
          message(tr("创建成功", "Key created"));
          render(result.key);
          result.key = "";
        } else {
          if (result?.revoked !== true) throw new Error();
          list = list.filter(k => k.id !== payload.id);
          message(tr("密钥已撤销", "Key revoked"));
          render();
        }
      } catch {
        if (!valid()) return;
        wipe();
        eligible = loaded = false;
        list = [];
        denied = code === 401;
        if (denied) empty.hidden = true;
        message(failure(code, action));
        content.replaceChildren();
        // Never retry a mutation. The only recovery action reads current state.
        if (!denied) content.append(button(tr("刷新密钥列表", "Refresh keys"), () => request()));
      } finally {
        clearTimeout(timeout);
        if (pending === controller) {
          pending = null;
          body.removeAttribute("aria-busy");
        }
      }
    }

    function update(state) {
      empty.hidden = denied || !paid() || !state.empty;
      if (paidBefore !== paid()) {
        paidBefore = paid();
        caption.textContent = paidBefore ? tr("模型与密钥", "Models & keys") :
          tr("首次充值核账后可创建", "Create after verified top-up");
        if (loaded && !pending && !secret) render();
      }
      if (secret) secret.hidden = document.hidden;
    }
    function expire() {
      if (!auth) return;
      if (auth.until <= Date.now()) sync();
      else expiryTimer = setTimeout(expire, Math.min(auth.until - Date.now(), 2147483647));
    }
    // Toggle events may coalesce when the section closes and opens in one frame.
    const folds = new MutationObserver(changes => {
      if (changes.some(change => change.oldValue !== null)) clear();
    });
    folds.observe(shell, {attributes:true,attributeFilter:["open"],attributeOldValue:true});
    shell.addEventListener("toggle", () => {
      if (!shell.open) { clear(); return; }
      if (denied) { message(failure(401)); return; }
      if (!current()) return;
      // The SPA can change session storage in this tab without a storage event.
      clearInterval(watchTimer);
      watchTimer = setInterval(sync, 1000);
      request();
    });
    update(auth);
    anchor.after(shell);
    expiryTimer = setTimeout(expire, Math.max(0, Math.min(auth.until - Date.now(), 2147483647)));
    return {destroy, update, attached, same};
  }
  function reset() {
    view?.destroy();
    view = null;
  }
  function sync() {
    const anchor = document.getElementById("go-prices");
    const auth = !stopped && anchor && anchor.dataset.view === location.pathname && session();
    if (!auth || (owner && owner !== auth.id)) { reset(); return; }
    owner = auth.id;
    if (view && (!view.attached() || !view.same(auth))) reset();
    if (view) view.update(auth);
    else if (!document.hidden && !document.getElementById("go-external-keys")) view = mount(anchor, auth);
  }
  function start() {
    // Observe only lifecycle changes. Ordinary native table updates must not rebuild the panel.
    const observer = new MutationObserver(records => {
      if (!view || !view.attached() || records.some(r => r.type === "attributes")) sync();
    });
    observer.observe(document.body, {subtree:true, childList:true});
    observer.observe(root, {attributes:true, attributeFilter:["data-go-credit","lang"]});
    const details = document.getElementById("details");
    if (details) observer.observe(details, {attributes:true, attributeFilter:["hidden"]});
    addEventListener("storage", e => {
      if (e.key === null || ["auth_user","auth_token","token_expires_at"].includes(e.key)) sync();
    });
    addEventListener("pagehide", () => { stopped = true; reset(); });
    addEventListener("pageshow", () => { stopped = false; sync(); });
    document.addEventListener("visibilitychange", sync);
    addEventListener("focus", sync);
    addEventListener("popstate", sync);
    window.navigation?.addEventListener("currententrychange", sync);
    sync();
  }
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", start, {once:true});
  else start();
})();
