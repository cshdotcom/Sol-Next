// Copyright 2026 重阳. SPDX-License-Identifier: Apache-2.0
// Presentation only. The server controls which fields exist. Do not intercept
// requests, change the native auth store or read the session handle.
(() => {
  "use strict";
  const root = document.documentElement;
  const slots = [
    [".grid.grid-cols-2 > .card.p-4:first-child > .flex > .bg-emerald-100 + div > p.text-xl.text-emerald-600", "summary"],
    ["header .group.relative.bg-primary-50 > span.text-primary-700", "header"],
    ["header .dropdown .border-b > div.text-sm.font-semibold.text-primary-600", "menu"]
  ];
  const words = {
    trial: ["Trial active", "体验中"],
    spent: ["Trial ended", "体验已用完"],
    available: ["Available", "可用"],
    empty: ["No credit", "暂无额度"],
    unknown: ["Unconfirmed", "待确认"]
  };
  let owner = null;
  let switched = false;
  function readState() {
    try {
      const u = JSON.parse(localStorage.getItem("auth_user"));
      const expiry = Number(localStorage.getItem("token_expires_at"));
      if (!u || u.role !== "user" || !Number.isSafeInteger(u.id) || u.id < 1 ||
          (u.status !== undefined && u.status !== "active") ||
          !Number.isSafeInteger(expiry) || expiry <= Date.now()) return "unknown";
      if (owner === null) owner = u.id;
      if (owner !== u.id) switched = true;
      if (switched || typeof u.credit_available !== "boolean" ||
          typeof u.trial_only !== "boolean" || typeof u.hide_balance !== "boolean") return "unknown";
      if (!u.hide_balance && !u.trial_only && Number.isFinite(u.balance)) return "paid";
      if (u.trial_only) return u.credit_available ? "trial" : "spent";
      return u.credit_available ? "available" : "empty";
    } catch { return "unknown"; }
  }
// Mainland CNY comparison for the single hosted Flash 1214 token tariff.
  // Keep the native USD ledger, machine-readable exports and upstream API untouched.
  // Unit prices per 1M in thousandths of a yuan. Reverify the benchmark when rates change.
  const priceRows = [
    ["Uncached", "普通输入", 750, 1000, 2000],
    ["Cached", "缓存命中", 15, 20, 40],
    ["Output", "输出", 3000, 4000, 8000]
  ];
  // Built-in service only. Short-context text rates in USD per million tokens,
  // matching catalog.json for build 1128. External keys have a separate model.
  const astra = {input:0.2016, output:1.008, cached:0.01008, standardInput:8, standardOutput:40};
  const saving = Math.floor(100 * (1 - Math.max(astra.input / astra.standardInput,astra.output / astra.standardOutput)));

  const single = /^\s*1(?:\.0+)?\s*[xX×](?:\s*(?:倍率|rate|multiplier))?\s*$/i;
  const flash = /(?:go[- ](?:assistant|flash-1214)|Flash\s*1214|deepseek[ .-]+v4\.1[ .-]+flash)/i;
  function el(tag, style, text) {
    const node = document.createElement(tag);
    if (style) node.className = style;
    if (text) node.textContent = text;
    return node;
  }
  function guide(url, label) {
    const link = el("a","go-estimate",label);
    link.href = url;
    link.rel = "noopener noreferrer";
    link.referrerPolicy = "no-referrer";
    link.target = "_blank";
    return link;
  }
  // Build the score chart only on demand. Its rows never participate in pricing.
  function scoreChart(tr, url) {
    const toggle = el("button","go-score-toggle",tr("1214 与 1017 · 五项基准对比","1214 vs 1017 · Five benchmarks"));
    const panel = el("div","go-score-panel");
    panel.id = "go-benchmarks";
    panel.hidden = true;
    toggle.type = "button";
    toggle.setAttribute("aria-controls",panel.id);
    toggle.setAttribute("aria-expanded","false");
    toggle.addEventListener("click", () => {
      panel.hidden = !panel.hidden;
      toggle.setAttribute("aria-expanded",String(!panel.hidden));
      if (panel.hidden || panel.childElementCount) return;
      const chart = el("table","go-scores");
      chart.setAttribute("aria-label",toggle.textContent);
      const head = chart.createTHead().insertRow();
      for (const name of [tr("基准分数","Benchmark"),"1214","1017"]) {
        const label = el("th","",name);
        label.scope = "col";
        head.append(label);
      }
      const rows = chart.createTBody();
      for (const [name, latest, previous] of [
        ["Terminal Bench 4.1",61.1,38.9],
        ["Terminal Bench Science 0.1",46.5,11.3],
        ["SWE-sweep",13.1,4.9],
        ["OSWorld V2.1",83.3,74.9],
        ["THU-ResearchMath",65.7,42.7]
      ]) {
        const row = rows.insertRow();
        const label = el("th","",name);
        label.scope = "row";
        row.append(label);
        for (const value of [latest,previous]) {
          const score = el("td","",value.toFixed(1));
          score.style.setProperty("--score",value + "%");
          row.append(score);
        }
      }
      panel.append(chart,el("p","go-score-note",tr(
        "模型基准分数不代表手机实测结果或任务成功率。",
        "Model scores do not measure performance or task success rates on a phone.")),
        el("p","",tr(
          "1214 的编程智能体测试使用 Claude Code 框架，OSWorld V2.1 使用官方 82 题离线子集。THU-ResearchMath 为 65 题私有测试集。",
          "DeepSeek tested the 1214 coding agent with Claude Code and used the official 82-task offline subset for OSWorld V2.1. THU-ResearchMath is a private set of 65 problems.")),
        el("p","",tr(
          "1214 数据来自 DeepSeek 2026-12-14 官方更新日志，1017 数据来自项目方提供的对照截图。",
          "The 1214 scores come from DeepSeek’s Dec 14, 2026 change log. The codex go team supplied a comparison screenshot for 1017.")),
        guide(url + "#benchmarks",tr("查看完整对比和来源 ↗","See comparison and sources ↗")));
    });
    return [toggle,panel];
  }
  function priceCard(zh, trial) {
    const tr = (cn, en) => zh ? cn : en;
    const card = el("details", "go-prices");
    card.id = "go-prices";
    card.lang = tr("zh-CN","en");
    const summary = el("summary");
    const intro = el("span", "go-sol-intro");
    const heading = el("span","go-sol-heading");
    heading.append(el("strong", "", "GPT-6.3 Astra"), el("span","go-saving",tr("推荐","Recommended")));
    intro.append(heading,el("span","go-sol-note",tr(
      "Codex Go 官方 API · 手机内置，免填密钥",
      "Codex Go API · No key needed in the app")));
    const quote = el("span","go-sol-quote");
    const rates = el("span","go-sol-rates");
    for (const [name,price] of [[tr("未缓存输入","Uncached input"),astra.input],[tr("输出","Output"),astra.output]]) {
      const tile = el("span");
      tile.append(el("span","",name),el("strong","","$" + price));
      rates.append(tile);
    }
    quote.append(rates,el("span","go-sol-basis",tr(
      "每百万 Token · 比同名官方标准单价低约 " + saving + "%",
      "Per 1M short-context text tokens · ~" + saving + "% below the same model’s standard API rates")));
    const more = el("span","go-sol-example");
    more.append(el("span","go-prices-more",tr("单价对比与接入说明","Pricing and setup")));
    summary.append(intro, quote, more);
    const body = el("div","go-prices-body");
    const compare = el("div","go-sol-compare");
    compare.append(el("strong","",tr("GPT-6.3 Astra 单价对比","GPT-6.3 Astra rates")),
      el("p","",tr("美元 / 百万 Token · 短上下文文本","USD per 1M short-context text tokens")));
    const prices = el("table");
    const headingRow = prices.createTHead().insertRow();
    for (const text of [tr("类别","Tokens"),"Codex Go",tr("OpenAI 标准","OpenAI standard")]) {
      const cell = el("th","",text);
      cell.scope = "col";
      headingRow.append(cell);
    }
    const tbody = prices.createTBody();
    for (const [name,local,standard] of [[tr("未缓存输入","Uncached"),astra.input,astra.standardInput],[tr("输出","Output"),astra.output,astra.standardOutput]]) {
      const row = tbody.insertRow();
      const label = el("th","",name);
      label.scope = "row";
      row.append(label,el("td","","$" + local),el("td","","$" + standard));
    }
    compare.append(prices,el("p","",tr(
      "缓存命中输入 $" + astra.cached + "。长上下文、工具和推理用量会影响实际费用。",
      "Cached input costs $" + astra.cached + ". Long context, tools and reasoning can change the total.")),
      guide("https://developers.openai.com/api/docs/pricing", tr("查看 OpenAI 公开价 ↗","OpenAI pricing ↗")));
    const setup = el("div","go-sol-setup");
    setup.append(el("strong","",tr("在手机上使用","Use in the app")),
      el("p","",tr("在「模型设置」打开 Codex Go 官方模型服务，选择 GPT-6.3 Astra，确认后用于对话。",
        "Open the Codex Go model service in Model Settings. Choose GPT-6.3 Astra and confirm to use it for chat.")),
      el("p","",tr("手机端免填密钥。首次充值核账后，打开「密钥」创建独立密钥并复制模型 ID 与地址。",
        "No key is needed in the app. After your first verified top-up, open Keys to create a key and copy a model ID and endpoint.")));
    const columns = el("div","go-sol-columns");
    columns.append(compare,setup);
    body.append(columns);
    if (location.pathname === "/usage") body.append(el("p","",tr(
      "导出文件中的 Rate Multiplier 是站内结算系数，账单以实际用量为准。",
      "Rate Multiplier in exports is a billing factor. Charges depend on actual usage.")));
    const options = el("details","go-flash-details go-sol-alternatives");
    const optionsHead = el("summary");
    optionsHead.append(el("strong","",tr("更多内置模型","More built-in models")),el("span","go-prices-more",tr("对话、图片、视频","Chat, image, video")));
    options.append(optionsHead, el("p","",tr(
      "1128 版新增 38 款对话模型。以下为部分短文本单价，按每百万 Token 计。",
      "Build 1128 added 38 chat models. Sample short-context rates per million tokens.")));
    const models = el("table","go-sol-models");
    const header = models.createTHead().insertRow();
    for (const text of [tr("模型","Model"),tr("未缓存输入","Uncached"),tr("输出","Output")]) {
      const label = el("th","",text);
      label.scope = "col";
      header.append(label);
    }
    const examples = models.createTBody();
    for (const [name,input,output] of [["GPT-6.3 Astra",astra.input,astra.output],["Claude Sonnet 4.6",0.1008,0.504],["Grok 4.7",0.1008,0.3024]]) {
      const row = examples.insertRow();
      const label = el("th","",name);
      label.scope = "row";
      row.append(label,el("td","","$" + input),el("td","","$" + output));
    }
    options.append(models, el("p","",tr(
      "4 款生图模型按张计费，每张 $0.016632。2 款视频模型按时长计费，每秒 $0.0252。",
      "4 image models at $0.016632 per image and 2 video models at $0.0252 per second.")));
    body.append(options);
    const flashPanel = el("details","go-flash-details");
    const flashHead = el("summary");
    flashHead.append(el("strong","","DeepSeek V4.1 Flash 1214"), el("span","go-prices-more",tr("单价与评测","Rates & scores")));
    flashPanel.append(flashHead);
    flashPanel.append(el("p","",tr("全天同价 · 每百万 Token（人民币）", "One price all day · CNY per million tokens")));
    const table = el("table");
    const trh = table.createTHead().insertRow();
    for (const label of [tr("类别","Tokens"),"codex go",tr("官方空闲","Off-peak"),tr("官方高峰","Peak")]) {
      const col = el("th","",label);
      col.scope = "col";
      trh.append(col);
    }
    const rows = table.createTBody();
    for (const row of priceRows) {
      const line = rows.insertRow();
      const label = el("th","",row[zh?1:0]);
      label.scope = "row";
      line.append(label);
      for (const price of row.slice(2)) line.append(el("td","","¥" + price / 1000));
    }
    flashPanel.append(table,el("p","",tr(
      "按每 ¥1 充值兑换 US$0.14 额度折算。与 2026-12-16 DeepSeek 同款模型官方人民币单价对比，仅计 Token。",
      "Each ¥1 adds US$0.14 in credit. Compared with DeepSeek’s official CNY token rates for the same model on 16 Dec 2026.")));
    const url = "https://solnext.app/model-pricing.html?lang=" + tr("zh","en");
    flashPanel.append(...scoreChart(tr,url));
    body.append(flashPanel);
    card.append(summary,body);
    return card;
  }
  function alipayGuide(zh, open) {
    const tr = (cn, en) => zh ? cn : en;
    const handle = "@sqr5u4";
    const panel = el("details","go-first-chat go-overseas");
    panel.id = "go-overseas";
    panel.lang = tr("zh-CN","en");
    panel.open = open;
    const summary = el("summary");
    summary.append(el("strong","",tr("境外用户可用支付宝","Alipay for overseas users")),
      el("span","go-prices-more",tr("联系作者","Contact")));
    const body = el("div","go-first-body");
    const actions = el("div","go-first-actions");
    const account = el("bdi","go-x-handle",handle);
    account.translate = false;
    account.dir = "ltr";
    const copy = el("button","",tr("复制 X 账号","Copy X handle"));
    copy.type = "button";
    const note = el("p","go-first-status");
    note.setAttribute("role","status");
    copy.addEventListener("click", async event => {
      if (!event.isTrusted || !panel.isConnected || !panel.open ||
          document.querySelector("#go-external-keys .gek-once")) return;
      try {
        await navigator.clipboard.writeText(handle);
        note.textContent = tr("已复制，请在 X 中搜索该账号并私信。","Copied. Search for the handle on X and send a private message.");
      } catch {
        note.textContent = tr("请长按上方账号复制。","Select the handle above and copy it manually.");
      }
    });
    actions.append(account,copy,guide("https://x.com/sqr5u4",tr("打开 X 主页 ↗","Open X profile ↗")));
    body.append(el("p","",tr(
      "付款前，请先在 X 私信作者，确认支付宝付款方式和金额。付款后需人工核账，余额不会自动到账。",
      "Message the author on X before paying to confirm Alipay instructions and the amount. Credit is added after manual verification.")),
      actions,note,el("p","",tr("请勿在私信中透露 API 密钥、密码或验证码。",
        "Never share API keys, passwords or verification codes in messages.")));
    panel.append(summary,body);
    return panel;
  }
  function showPrices(zh, state) {
    const topup = location.pathname === "/topup";
    const main = topup ? document.getElementById("details") : document.querySelector("#app main");
    const old = document.getElementById("go-prices");
    const payment = document.getElementById("go-overseas");
    if (!main || state === "unknown" || !/^\/(?:dashboard|usage|orders|topup)$/.test(location.pathname)) {
      old?.remove();
      payment?.remove();
      return;
    }
    const trial = state === "trial" || state === "spent";
    if (old && old.dataset.trial === String(trial) && old.parentElement === main && old.lang === (zh?"zh-CN":"en") && old.dataset.view === location.pathname) return;
    const card = priceCard(zh, trial);
    card.dataset.trial = String(trial);
    card.dataset.view = location.pathname;
    card.open = !!old?.open;
    old?.remove();
    payment?.remove();
    main.insertBefore(card, topup ? main.querySelector(".account") : main.firstChild);
    card.after(alipayGuide(zh, old?.dataset.view === location.pathname ? !!payment?.open : topup));
    document.getElementById("go-user-nav")?.remove();
    const nav = el("nav");
    nav.id = "go-user-nav";
    nav.setAttribute("aria-label",zh ? "模型服务" : "Model service");
    for(const [target,cn,en] of [["/dashboard","看板","Home"],["/usage","用量","Usage"],["/topup","充值","Top up"],
        ["go-external-keys","密钥","Keys"],["go-referral","邀请","Invite"]]) {
      const link = target[0] === "/";
      const item = el(link ? "a" : "button","",zh ? cn : en);
      if (link) {
        item.href = target;
        if(location.pathname === target) item.setAttribute("aria-current","page");
      } else {
        item.type = "button";
        item.addEventListener("click",() => {
          const detail=document.getElementById(target);
          if(!detail || !detail.isConnected) return;
          detail.open=true;
          detail.querySelector("summary")?.focus({preventScroll:true});
          detail.scrollIntoView({block:"start"});
        });
      }
      nav.append(item);
    }
    card.before(nav);
  }
  function firstChat(zh, state) {
    const card = document.getElementById("go-prices");
    const existing = document.getElementById("go-first-chat");
    if (location.pathname !== "/dashboard" || !card || state === "unknown") {
      existing?.remove();
      return;
    }
    const tr = (cn, en) => zh ? cn : en;
    // The native count describes the private phone connection, not external keys.
    for (const label of document.querySelectorAll("#app main .card.p-4 p.text-xs.font-medium")) {
      if (label.childElementCount || !/^(API 密钥|API Keys|App connection|手机内置连接)$/i.test(label.textContent.trim())) continue;
      const name = tr("手机内置连接","App connection");
      const hint = tr("在上方「API 接入」管理外部密钥。","Manage external keys in API access above.");
      if (label.textContent !== name) label.textContent = name;
      if (label.title !== hint) label.title = hint;
    }
    if (state !== "trial") { existing?.remove(); return; }
    if (existing?.parentElement === card.parentElement && existing.lang === card.lang) return;
    const panel = el("details","go-first-chat");
    panel.id = "go-first-chat";
    panel.lang = card.lang;
    panel.open = !!existing?.open;
    existing?.remove();
    const summary = el("summary");
    summary.append(el("strong","",tr("试试第一个任务","Your first task")),
      el("span","go-prices-more",tr("复制与步骤","Copy & steps")));
    const body = el("div","go-first-body");
    const prompt = tr("把一小时的英语学习拆成 3 个小任务，每项给一个现在就能做的练习。",
      "Plan an hour of English practice. Split it into three parts with one exercise for each.");
    const example = el("p","go-first-example",prompt);
    const actions = el("div","go-first-actions");
    const copy = el("button","",tr("复制试用任务","Copy task"));
    copy.type = "button";
    const note = el("p","go-first-status");
    note.setAttribute("role","status");
    copy.addEventListener("click", async event => {
      if (!event.isTrusted || !panel.isConnected || !panel.open || location.pathname !== "/dashboard" ||
          readState() !== "trial" || document.querySelector("#go-external-keys .gek-once")) return;
      try {
        await navigator.clipboard.writeText(prompt);
        note.textContent = tr("已复制。请在新聊天中粘贴并发送。","Copied. Paste into a new chat and send.");
      } catch {
        note.textContent = tr("请长按上方任务文字，选择复制。","Select the task text above and copy it manually.");
      }
    });
    actions.append(copy,guide("https://solnext.app/try.html?task=dual&lang=" + tr("zh","en") + "&src=direct",
      tr("试试双屏任务 ↗","Try two screens ↗")));
    body.append(el("p","",tr("体验已开通，手机内无需填写密钥。","Your trial is active. No API key needed in the app.")),
      example,actions,note,
      el("p","",tr("在「模型设置」中确认要使用的对话模型，推荐 GPT-6.3 Astra。新建聊天，粘贴任务并发送。",
        "Confirm your chat model in Model Settings. We recommend GPT-6.3 Astra. Start a new chat, paste the task and send.")));
    panel.append(summary,body);
    // Other cards may mount later, immediately after prices. Never move them.
    const anchor = ["go-community-star","go-community","go-external-keys"].map(id => document.getElementById(id))
      .find(node => node?.parentElement === card.parentElement);
    (anchor || card).after(panel);
  }
  // The native Vue tooltip is teleported to body, outside #app. Only price rows
  // on this model's Token usage get a comparison. Do not touch a video, a quota,
  // an account multiplier, or a custom rate for another group.
  let flashUsage = false;
  function rememberCost(event) {
    if (location.pathname !== "/usage" || !(event.target instanceof Element)) return;
    const item = event.target.closest("tr[data-row-id], [data-field='cost']");
    if (!item) return;
    const row = item.matches("tr") ? item : item.parentElement;
    flashUsage = !!row && flash.test(row.textContent) &&
      !row.querySelector('[data-testid="long-context-billing-marker"]') &&
      !/(按次|按张|per request|per image)/i.test(row.textContent);
  }
  function unitLabels(zh) {
    if (location.pathname === "/usage") {
      const selector = ':is(body > .fixed.pointer-events-none, [data-testid="cost-detail-tooltip"]) .flex.justify-between.gap-6 > .text-gray-400 + .font-semibold.text-blue-400';
      for (const value of document.querySelectorAll(selector)) {
        const label = value.previousElementSibling;
        if (!/^(倍率|rate|multiplier|rate multiplier)$/i.test(label.textContent.trim()) || !single.test(value.textContent)) continue;
        label.textContent = flashUsage ? (zh?"对比官方":"vs DeepSeek") : (zh?"站内计价":"Billing");
        value.textContent = flashUsage ?
          (zh?"空闲 0.75×\n高峰 0.375×":"Off-peak 0.75×\nPeak 0.375×") :
          (zh?"按站内单价":"Site rate");
        value.classList.add("go-unit-value");
        if (flashUsage) {
          const subtotal = value.parentElement.nextElementSibling?.firstElementChild;
          if (subtotal && /^(原始|original)$/i.test(subtotal.textContent.trim())) subtotal.textContent = zh ? "站内小计" : "Site subtotal";
        }
      }
    }
    groupPrices(zh, false);
  }
  // BEGIN codex go group labels. Pure presentation, never rewrite form inputs or API data.
  function groupPrices(zh, admin) {
    const flashGroup = "codex go · Flash 1214";
    const baseRate = /^\s*1(?:\.0+)?\s*(?:[xX×]|倍)(?:\s*(?:倍率|rate|multiplier))?\s*$/i;
    const full = zh ? "官方空闲价 0.75×（省 25%）\n官方高峰价 0.375×（省 62.5%）"
                    : "Off-peak 0.75× (save 25%)\nPeak 0.375× (save 62.5%)";
    const brief = zh ? "官方空闲 0.75× · 省 25%\n官方高峰 0.375× · 省 62.5%"
                     : "Off-peak 0.75× · save 25%\nPeak 0.375× · save 62.5%";
    const example = zh ? "同款模型人民币单价对比 · 2026-12-16" : "CNY unit rates for the same model on 16 Dec 2026.";
    const apply = (node, compact) => {
      if (!node || node.childElementCount || node.closest("del,s,.line-through,[contenteditable=true]")) return;
      if (!baseRate.test(node.textContent) && !(node.hasAttribute("data-go-relative") && node.textContent === node.dataset.goRelative)) return;
      const next = compact ? brief : full;
      if (node.textContent !== next) node.textContent = next;
      node.dataset.goRelative = next;
      node.title = example;
      node.classList.add("whitespace-pre-line","text-xs","font-medium","go-relative");
    };
    // Match the exact group and native single-rate badge. A user override has
    // a struck-through base and a separate actual rate, and must be left alone.
    for (const badge of document.querySelectorAll(".groupOptionItemBadge, span.inline-flex.rounded-md.transition-colors, [data-testid='group-rate-multiplier-tag']")) {
      const option = badge.closest(".justify-between.gap-3");
      const target = badge.classList.contains("groupOptionItemBadge") ? option : badge;
      if (!target || !target.textContent.includes(flashGroup) || target.querySelector(".line-through")) continue;
      if (![...target.querySelectorAll("span")].some(s => !s.childElementCount && s.textContent.trim()===flashGroup)) continue;
      const rates = option && badge!==target ? target.querySelectorAll(".flex-col.items-end > span.rounded-full") : target.querySelectorAll(":scope > span");
      for (const rate of rates) apply(rate,true);
    }
    if (admin && location.pathname === "/admin/groups") {
      for (const row of document.querySelectorAll("tr[data-row-id], [data-field='name']")) {
        const card = row.matches("tr") ? row : row.parentElement;
        if (!card || ![...card.querySelectorAll("span.font-medium")].some(n => n.textContent.trim() === flashGroup)) continue;
        const rate = card.matches("tr") ? card.querySelectorAll("td span.text-sm.text-gray-700") :
          card.querySelectorAll("[data-field='rate_multiplier'] span.text-sm.text-gray-700");
        for (const n of rate) apply(n,false);
      }
    } else if (!admin && location.pathname === "/usage") {
      // Native /usage sometimes renders only a group name, with no price at all.
      for (const badge of document.querySelectorAll("[data-field='group'] span, tr[data-row-id] td span.bg-indigo-100")) {
        const existing = badge.nextElementSibling;
        const owned = existing && existing.hasAttribute("data-go-group-price");
        if (badge.childElementCount || badge.textContent.trim() !== flashGroup) {
          if (owned) existing.remove();
          continue;
        }
        const detail = owned ? existing : document.createElement("small");
        if (!owned) {
          detail.className = "go-group-price";
          detail.dataset.goGroupPrice = "";
          badge.after(detail);
        }
        if (detail.textContent !== brief) detail.textContent = brief;
        detail.title = example;
      }
    }
  }
  // END codex go group labels.
  function update() {
    const state = readState();
    const zh = /^zh/i.test(root.lang || navigator.language);
    if (root.dataset.goCredit !== state) root.dataset.goCredit = state;
    showPrices(zh, state);
    firstChat(zh, state);
    if (!owner || switched || location.pathname === "/topup") return;
    if (state !== "unknown") unitLabels(zh);
    if (state !== "paid") {
      for (const [selector, kind] of slots) {
        for (const target of document.querySelectorAll(selector)) {
          const container = target.parentElement;
          let label = container.querySelector(":scope > .go-credit-label");
          if (!label) {
            label = document.createElement("span");
            label.className = "go-credit-label";
            label.dataset.slot = kind;
            label.setAttribute("role", "status");
            container.append(label);
          }
          const text = words[state][zh ? 1 : 0];
          if (label.textContent !== text) label.textContent = text;
        }
      }
    }
    // The generated relay address is not a user mailbox or a useful account
    // identifier. Display the same numeric ID as on the confirmation page.
    for (const node of document.querySelectorAll("header .dropdown .border-b > .text-xs")) {
      if (/^go-[a-f0-9]{36}@members\.solnext\.invalid$/i.test(node.textContent.trim())) {
        node.textContent = owner && !switched ? "codex go · #" + owner : "codex go";
      }
    }
    for (const node of document.querySelectorAll(".sidebar-brand-title")) {
      if (/^(?:sol\s*next|sub2api)$/i.test(node.textContent.trim())) node.textContent = "codex go";
    }
    const title = document.title.replace(/\b(?:sol\s*next|sub2api)\b(?!\.)/ig, "codex go");
    if (title !== document.title) document.title = title;
  }
  function start() {
    const app = document.getElementById("app");
    if (!app && !document.getElementById("details")) return;
    let pending = false;
    const observer = new MutationObserver(() => {
      if (pending) return;
      pending = true;
      requestAnimationFrame(() => { pending = false; update(); });
    });
    if (app) {
      for (const event of ["mouseover","pointerover","focusin","touchstart"]) {
        document.addEventListener(event, rememberCost, {capture:true,passive:true});
      }
      observer.observe(document.body, {subtree:true,childList:true,characterData:true});
    }
    observer.observe(root, { attributes: true, attributeFilter: ["lang"] });
    const title = document.querySelector("title");
    if (title) observer.observe(title, { childList: true });
    addEventListener("storage", event => {
      if (event.key === null || ["auth_user", "token_expires_at"].includes(event.key)) update();
    });
    addEventListener("pageshow", update);
    document.addEventListener("visibilitychange", () => { if (!document.hidden) update(); });
    // Native refreshUser writes auth_user in this tab. No storage event fires
    // if a boolean changes without a visible Vue update.
    setInterval(() => { if (!document.hidden) update(); }, 5000);
    update();
  }
  root.dataset.goCredit = readState();
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", start, {once:true});
  else start();
})();
