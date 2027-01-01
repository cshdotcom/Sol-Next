// Copyright 2026 重阳. SPDX-License-Identifier: Apache-2.0
// Only the portal's existing temporary session authenticates referral calls.
// No session writes, third-party assets, credential parameters or background API calls.
(() => {
  "use strict";
  const allowed = () => window.isSecureContext && window.top === window &&
    location.origin === "https://api.solnext.app" && !location.username && !location.password &&
    /^\/(dashboard|usage|orders|topup)$/.test(location.pathname);
  if (!allowed()) return;
  const root = document.documentElement;
  const endpoint = "/go/referral";
  const codePattern = /^[A-Z0-9]{12}$/;
  const make = (tag, cls, text) => {
    const node = document.createElement(tag);
    if (cls) node.className = "grf-" + cls;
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
      return {id:user.id, until, handle};
    } catch { return null; }
  }

  let owner, view, stopped = false;
  function mount(anchor, auth) {
    const path = location.pathname;
    const lang = anchor.lang;
    const tr = (cn, en) => lang.startsWith("zh") ? cn : en;
    const shell = make("details");
    shell.id = "go-referral";
    shell.lang = lang;
    const summary = make("summary");
    const heading = make("div", "heading");
    heading.append(make("strong", "", tr("邀请好友", "Invite friends")),
      make("span", "subtitle", tr("直接邀请与奖励明细", "Direct invites and history")));
    summary.append(heading, make("span", "caption", tr("10% 余额奖励", "10% in credit")));
    const body = make("div", "body");
    const status = make("p", "status");
    status.setAttribute("role", "status");
    const content = make("div", "content");
    body.append(make("p", "intro", tr(
      "好友首次充值前只能绑定一次。你直接邀请的好友充值经核实到账后，实付本金的 10% 会计入你的模型余额。退款时相应扣回。奖励仅用于模型调用，不能提现。",
      "Friends can link one inviter before their first top-up. You earn 10% of the verified amount paid by direct invitees as model credit. Refunds reverse the corresponding credit. Rewards cannot be withdrawn as cash.")),
      status, content);
    shell.append(summary, body);
    let pending, expiry, watch, denied = false;
    const same = s => auth && s && s.id === auth.id && s.until === auth.until && s.handle === auth.handle;
    const attached = () => !stopped && shell.isConnected && anchor.isConnected &&
      shell.parentElement === anchor.parentElement && location.pathname === path && anchor.lang === lang;
    const current = () => attached() && shell.open && !denied && same(session());
    const actionable = event => event.isTrusted && event.currentTarget?.isConnected &&
      !pending && !document.hidden && current();
    const refresh = () => button(tr("刷新", "Refresh"), e => { if (actionable(e)) request(); });
    const message = text => { status.textContent = text; };
    function clear() {
      pending?.abort();
      pending = null;
      clearInterval(watch);
      body.removeAttribute("aria-busy");
      message("");
      content.replaceChildren();
    }
    function destroy() {
      folds.disconnect();
      clearTimeout(expiry);
      clear();
      auth = null;
      shell.remove();
    }
    function share(code) {
      const val = "https://api.solnext.app/go/?invite=" + code;
      const box = make("div", "copy");
      const field = make("div", "field");
      const value = make("code", "", val);
      value.dir = "ltr";
      value.translate = false;
      field.append(make("span", "", tr("我的邀请链接", "My invitation link")), value);
      const copy = button(tr("复制链接", "Copy link"), async e => {
        if (!actionable(e)) return;
        if (anchor.querySelector(".gek-once")) {
          message(tr("请先保存新密钥，再复制邀请链接。", "Save your new API key before copying this link."));
          return;
        }
        let ok = false;
        try { await navigator.clipboard.writeText(val); ok = true; } catch {}
        if (!current() || !value.isConnected) return;
        message(ok ? tr("邀请链接已复制。", "Invitation link copied.") :
          tr("请选中邀请链接手动复制。", "Select and copy the link manually."));
      }, "primary");
      box.append(field, copy);
      return box;
    }
    function binding(data) {
      if (data.bound || !data.can_bind) return make("p", "linked", data.bound ?
        tr("已绑定邀请人，不能更改。", "Your inviter is linked and cannot be changed.") :
        tr("此账号当前不能绑定邀请人。", "This account cannot link an inviter."));
      const section = make("div", "binding");
      const row = make("div", "create");
      const label = make("label", "", tr("朋友的邀请码", "A friend’s invitation code"));
      const input = make("input");
      input.type = "text";
      input.autocomplete = "off";
      input.autocapitalize = "characters";
      input.spellcheck = false;
      input.maxLength = 12;
      input.placeholder = tr("12 位字母或数字", "12 letters or digits");
      label.append(input);
      const confirm = make("div", "confirm");
      confirm.hidden = true;
      const review = button(tr("绑定邀请人", "Link inviter"), e => {
        if (!actionable(e)) return;
        const code = input.value.trim().toUpperCase();
        if (!codePattern.test(code) || code === data.code) {
          message(tr("请输入他人的 12 位邀请码。", "Enter someone else’s 12-character code."));
          input.focus();
          return;
        }
        message("");
        const yes = button(tr("确认绑定", "Confirm link"), click => {
          if (actionable(click) && !confirm.hidden) request(code);
        }, "primary");
        const cancel = button(tr("取消", "Cancel"), click => {
          if (!actionable(click)) return;
          confirm.hidden = true;
          confirm.replaceChildren();
          row.hidden = false;
          input.focus();
        });
        confirm.replaceChildren(make("p", "intro", tr("确认绑定 " + code + "？绑定后不能更改。",
          "Link " + code + "? You cannot change this later.")), yes, cancel);
        row.hidden = true;
        confirm.hidden = false;
        cancel.focus();
      });
      row.append(label, review);
      section.append(row, confirm);
      return section;
    }
    // Decimal strings retain the smallest rewards without floating point rounding.
    function usd(value, signed = false) {
      const parts = typeof value === "string" && /^([+-]?)\$?(\d{1,18})(?:\.(\d{1,12}))?$/.exec(value);
      if (!parts) throw new Error();
      const cents = (parts[3] || "").replace(/0+$/, "").padEnd(2, "0");
      return (parts[1] || (signed ? "+" : "")) + "$" + parts[2] + "." + cents;
    }
    function localDate(value) {
      if (typeof value !== "string" || !/^\d{4}-\d\d-\d\d[T ]\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:\d\d)?$/.test(value)) throw new Error();
      const date = new Date(value);
      if (!Number.isFinite(date.getTime())) throw new Error();
      return date.toLocaleString(lang, {year:"numeric",month:"short",day:"numeric",hour:"2-digit",minute:"2-digit",hour12:false});
    }
    function render(data) {
      if (typeof data.code !== "string" || !codePattern.test(data.code) || typeof data.bound !== "boolean" ||
          typeof data.can_bind !== "boolean" || !Number.isSafeInteger(data.count) || data.count < 0 ||
          !Array.isArray(data.history)) throw new Error();
      const stats = make("div", "stats");
      for (const [label, value] of [[tr("直接邀请", "Direct invites"), String(data.count)],
          [tr("累计奖励", "Net rewards"), usd(data.total)]]) {
        const group = make("div");
        group.append(make("span", "", label), make("strong", "", value));
        stats.append(group);
      }
      const header = make("div", "head");
      header.append(make("strong", "", tr("奖励明细", "Reward history")), refresh());
      const history = make("div", "history");
      for (const row of data.history) {
        if (typeof row.refund !== "boolean") throw new Error();
        const item = make("div", "item");
        const info = make("div", "field");
        info.append(make("strong", "", row.refund ? tr("退款冲回", "Refund reversal") : tr("充值奖励", "Top-up reward")),
          make("span", "", localDate(row.at)));
        item.append(info, make("strong", row.refund ? "refund" : "reward", usd(row.amount, true)));
        history.append(item);
      }
      if (!history.childElementCount) history.append(make("p", "", tr("暂无奖励记录。", "No rewards yet.")));
      content.replaceChildren(stats, share(data.code), binding(data), header, history);
    }
    async function request(code) {
      if (!current() || pending || document.hidden) return;
      const controller = new AbortController();
      pending = controller;
      const valid = () => pending === controller && current();
      const timer = setTimeout(() => controller.abort(), 15000);
      const headers = {Authorization:"Bearer " + auth.handle, Accept:"application/json", "Cache-Control":"no-store"};
      const options = {mode:"same-origin", credentials:"omit", cache:"no-store", redirect:"error",
        referrerPolicy:"same-origin", signal:controller.signal};
      let linked = false;
      message(tr("正在处理…", "Working…"));
      content.replaceChildren();
      body.setAttribute("aria-busy", "true");
      async function send(bind) {
        const response = await fetch(endpoint + (bind ? "/bind" : ""), {
          ...options, headers:bind ? {...headers, "Content-Type":"application/json"} : headers,
          method:bind ? "POST" : "GET", body:bind ? JSON.stringify({code}) : undefined
        });
        if (response.status !== 200) throw response.status;
        if (response.redirected || !/^application\/json\b/i.test(response.headers.get("Content-Type") || "")) throw new Error();
        const result = await response.json();
        if (result?.ok !== true || controller.signal.aborted) throw new Error();
        return result;
      }
      try {
        if (code) {
          await send(true);
          if (!valid()) return;
          linked = true;
        }
        const data = await send(false);
        if (!valid()) return;
        render(data);
        message(linked ? tr("邀请人已绑定。", "Inviter linked.") : "");
      } catch (statusCode) {
        if (!valid()) return;
        denied = statusCode === 401 || statusCode === 403;
        if (denied) message(tr("当前会话已失效，请重新登录。", "Session unavailable. Sign in again."));
        else {
          message(statusCode === 409 ? tr("邀请码无效或不符合绑定条件。请刷新后核对。", "Invalid code or account ineligible. Refresh to check.") :
            linked ? tr("已绑定，请刷新查看。", "Linked. Refresh for updated details.") :
            tr("暂时无法确认结果，请刷新核对。", "Result unknown. Refresh to check."));
          // After an uncertain write, only a fresh read can enable another explicit confirmation.
          content.append(refresh());
        }
      } finally {
        clearTimeout(timer);
        if (pending === controller) {
          pending = null;
          body.removeAttribute("aria-busy");
        }
      }
    }
    function expire() {
      if (!auth) return;
      if (auth.until <= Date.now()) sync();
      else expiry = setTimeout(expire, Math.min(auth.until - Date.now(), 2147483647));
    }
    const folds = new MutationObserver(changes => {
      if (changes.some(change => change.oldValue !== null)) clear();
    });
    folds.observe(shell, {attributes:true,attributeFilter:["open"],attributeOldValue:true});
    shell.addEventListener("toggle", () => {
      clear();
      if (!shell.open || !attached()) return;
      if (denied) { message(tr("请重新登录。", "Sign in again.")); return; }
      watch = setInterval(sync, 1000);
      request();
    });
    anchor.after(shell);
    expire();
    return {destroy, attached, same};
  }
  function reset() {
    view?.destroy();
    view = null;
  }
  function sync() {
    const anchor = document.getElementById("go-external-keys");
    const auth = !stopped && anchor && anchor.previousElementSibling?.dataset.view === location.pathname && session();
    if (!auth || (owner && owner !== auth.id)) { reset(); return; }
    owner = auth.id;
    if (view && (!view.attached() || !view.same(auth))) reset();
    if (!view && !document.hidden && !document.getElementById("go-referral")) view = mount(anchor, auth);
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
