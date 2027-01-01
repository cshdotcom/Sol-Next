// Codex Go account entry. The dashboard exchanges its own one-use launch code.
(() => {
  "use strict";
  const origin = "https://api.solnext.app";
  if (!isSecureContext || window.top !== window || location.origin !== origin ||
      location.pathname !== "/go/" || location.username || location.password) return;
  const $ = id => document.getElementById(id);
  const query = new URLSearchParams(location.search);
  const candidate = query.getAll("invite");
  const validCode = /^[A-Z0-9]{12}$/;
  let en = query.has("lang") ? query.get("lang") === "en" : !/^zh\b/i.test(navigator.language);
  if (location.search || location.hash) history.replaceState(null, "", "/go/");
  const strings = {
    headline:["模型 API 控制台","Model API console"],
    intro:["免安装，登录即可查看单价、用量和余额。首次充值核账后，可为不同工具创建 API 密钥。","Compare rates and monitor usage without the app. Create keys for your tools after your first verified top-up."],
    base:["API 基础地址","Base URL"],copy:["复制","Copy"],copied:["已复制","Copied"],manual:["请手动复制","Copy manually"],
    login:["登录 Codex Go","Sign in to Codex Go"],register:["创建 Codex Go 账号","Create a Codex Go account"],
    signIn:["登录","Sign in"],signUp:["注册账号","Create account"],noAccount:["还没有账号？","New here?"],existing:["已有账号？","Already registered?"],
    identifier:["账号","Account"],idHint:["邮箱、手机号或用户名","Email, phone or username"],
    password:["密码","Password"],passHint:["输入登录密码","Enter your password"],newHint:["至少 6 个字符","At least 6 characters"],
    confirm:["确认密码","Confirm password"],again:["再次输入密码","Re-enter your password"],
    show:["显示密码","Show password"],hide:["隐藏密码","Hide password"],
    invite:["邀请码（选填）","Invitation code (optional)"],codeHint:["12 位大写字母或数字","12 letters or digits"],
    agree:["我已阅读并同意","I have read and agree to the"],terms:["用户服务协议","Terms of Service"],and:["和","and"],privacy:["隐私政策","Privacy Policy"],
    session:["此页面不会保存登录凭据","This page does not store your credentials."],
    close:["关闭","Close"],logout:["退出登录","Sign out"],skip:["跳过，直接进入看板","Skip and open dashboard"],
    needAccount:["请输入账号。","Enter your account."],missing_password:["请输入密码。","Enter your password."],
    invalid_identifier:["请使用有效的邮箱、手机号或以字母开头的 3 至 24 位用户名。境外号码请包含国际区号。","Use an email, phone with country code, or a 3–24 character username starting with a letter."],
    invalid_credentials:["账号或密码不正确，请核对后重试。","Check your account and password."],
    weak_password:["密码至少需要 6 个字符。","Use at least 6 characters."],
    password_too_long:["密码过长，最多可用 128 字节。","Password exceeds 128 bytes."],
    mismatch:["两次输入的密码不一致。","Passwords do not match."],
    termsRequired:["请先阅读并同意用户服务协议和隐私政策。","Read and accept the terms and privacy policy first."],
    account_exists:["此账号已注册，请切换到登录。","This account exists. Switch to sign in."],
    rate:["请求过于频繁，请稍后重试。","Too many attempts. Please try again later."],
    expired:["登录已过期，请重新登录。","Session expired. Sign in again."],
    unavailable:["当前账号暂时无法使用模型服务，请稍后重试。","Model access is currently unavailable. Please try again later."],
    network:["暂时无法连接，请检查网络后重试。","Unable to connect. Check your connection and try again."],
    failed:["服务暂时不可用，请稍后再试。","Service unavailable. Please try again later."],
    invalidCode:["邀请码须为 12 位大写英文字母或数字。","Enter a 12-character invitation code using A–Z and 0–9."],
    invalid_or_ineligible:["邀请码无效，或该账号不符合绑定条件。可重新输入或跳过。","Code invalid or account ineligible. Try another code or skip."],
    status:["查看服务状态","Check service status"],retry:["刷新服务状态","Refresh status"],
    activate:["开通模型服务","Activate model access"],
    activation:["开通后，网页与应用共用当前账号余额。调用按实际用量计费，不会自动充值。请求内容会经计费网关和第三方中转发送给所选模型服务商。","The web console and app share your balance. Usage is billed as you go, with no automatic top-ups. Requests pass through the billing gateway and a third-party relay to your chosen provider."],
    activateAction:["同意并开通","Agree and activate"],uncertain:["开通结果尚未确认，请刷新状态。","Activation not confirmed. Refresh the status before trying again."],
    bind:["确认邀请码","Confirm invitation"],bindInfo:["确认后将邀请码绑定到当前账号。也可以跳过绑定，直接进入看板。","Confirm to link this code to your account, or skip to open the dashboard."],
    bindAction:["绑定并进入看板","Link and open dashboard"],portal:["进入看板","Open dashboard"],
    ready:["模型服务已开通","Model access is active"],readyInfo:["在看板中创建密钥、查看用量或管理余额。","Create keys, review usage or manage your balance on the dashboard."],
    pending:["正在处理…","Working…"],
    logoutError:["本页登录凭据已清除，服务器退出状态未确认。","Credentials cleared here. Server sign-out could not be confirmed."],
    rules:[
      ["账号与安全。请使用本人合法持有的手机号、邮箱或用户名注册或登录，妥善保管密码和 API 密钥。","Account security. Use your own phone number, email or username. Keep your password and API keys private."],
      ["模型与自动化。您可在应用的模型设置中接入自己的密钥、订阅或本地模型。跨应用操作、电话代接和定时任务需您主动指示或开启，敏感操作需确认。","Models and automation. You may configure your own keys, subscriptions or local models in the app. Cross-app actions, calls and scheduled tasks require your instruction or activation. Sensitive actions require confirmation."],
      ["合规使用。不得通过 Codex Go 从事违法活动、侵害隐私、恶意骚扰或破坏计算机信息系统。","Acceptable use. Do not use Codex Go for illegal activity, privacy violations, harassment or damage to computer systems."],
      ["账号管理。您可在应用账号中心修改昵称或密码、退出登录或永久注销账号。","Account controls. The app’s Account Center lets you edit your name or password, sign out or permanently delete your account."],
      ["模型服务另行确认开通。按实际用量计费，与应用共用余额。请在看板中查看当前价格。","Model access requires separate confirmation. Usage is billed against your shared balance. Check current rates in the dashboard."]
    ]
  };
  const t = key => strings[key][Number(en)];
  let phase="login", token="", name="", error="", controller=null, generation=0;
  const authPhase=()=>phase==="login" || phase==="register";
  const code=()=>$("code").value.trim().toUpperCase();
  if(candidate.length===1 && validCode.test(candidate[0].toUpperCase())){
    $("code").value=candidate[0].toUpperCase();
    $("invitation").open=true;
  }
  function render(){
    const login=phase==="login", auth=authPhase(), binding=phase==="bind";
    document.documentElement.lang=en?"en":"zh-CN";
    document.title=t("headline")+" · Codex Go";
    document.querySelectorAll("[data-t]").forEach(node=>node.textContent=t(node.dataset.t));
    $("language").lang=en?"zh-CN":"en";
    $("language").querySelector("span").textContent=en?"中文":"English";
    $("privacy").href="https://solnext.app/privacy.html?lang="+(en?"en":"zh");
    $("credentials").hidden=$("legal").hidden=$("switch").hidden=!auth;
    $("repeat").hidden=phase!=="register";
    $("account").hidden=$("logout").hidden=auth;
    $("account").textContent=name;
    $("skip").hidden=!binding;
    $("invitation").hidden=!(auth||binding);
    if(binding)$("invitation").open=true;
    $("switch").querySelector("span").textContent=t(login?"noAccount":"existing");
    $("toggle").textContent=t(login?"signUp":"signIn");
    $("identifier").placeholder=t("idHint");
    $("password").placeholder=t(login?"passHint":"newHint");
    $("password").autocomplete=login?"current-password":"new-password";
    $("confirm").placeholder=t("again");
    $("code").placeholder=t("codeHint");
    $("reveal").setAttribute("aria-label",t($("password").type==="password"?"show":"hide"));
    $("title").textContent=t(phase==="portal"?"ready":phase);
    const info={activate:"activation",bind:"bindInfo",portal:"readyInfo"}[phase];
    $("instructions").hidden=!info;
    $("instructions").textContent=info?t(info):"";
    $("fields").disabled=$("toggle").disabled=!!controller;
    $("submit").querySelector("span").textContent=t(controller?"pending":({
      login:"signIn",register:"signUp",status:"retry",activate:"activateAction",bind:"bindAction",portal:"portal"
    })[phase]);
    $("notice").hidden=!error;
    $("notice").textContent=error?t(error):"";
  }
  function clearPasswords(){
    $("password").type="password";
    $("reveal").setAttribute("aria-pressed","false");
    $("password").value=$("confirm").value="";
  }
  function reset(){
    token=name=error="";
    generation++;
    controller?.abort();
    controller=null;
    phase="login";
    $("entry").reset();
    $("invitation").open=false;
    clearPasswords();
  }
  function bad(key,id){
    error=key;render();
    if(id){ $(id).setAttribute("aria-invalid","true"); $(id).focus(); }
  }
  function credentials(){
    const identifier=$("identifier").value.trim(), password=$("password").value;
    if(!identifier)return bad("needAccount","identifier");
    if(!password)return bad("missing_password","password");
    if(phase==="register" && Array.from(password).length<6)return bad("weak_password","password");
    if(new TextEncoder().encode(password).length>128)return bad("password_too_long","password");
    if(phase==="register" && password!==$("confirm").value)return bad("mismatch","confirm");
    if(!$("agree").checked)return bad("termsRequired","agree");
    return {identifier,password,country_code:"+86"};
  }
  const endpoints={
    login:"/go/account/login",register:"/go/account/register",logout:"/go/account/logout",
    status:"/v1/models-service/status", activate:"/v1/models-service/activate",
    bind:"/go/referral/bind",portal:"/v1/models-service/portal"
  };
  class Failure extends Error {}
  async function call(action,body){
    const current=controller, headers={Accept:"application/json"};
    if(token)headers.Authorization="Bearer "+token;
    if(body)headers["Content-Type"]="application/json";
    const timeout=setTimeout(()=>current.abort(),30000);
    try{
      const response=await fetch(endpoints[action],{
        method:action==="status"?"GET":"POST",headers,body:body?JSON.stringify(body):undefined,
        signal:current.signal,cache:"no-store",redirect:"error",mode:"same-origin",
        credentials:"omit",referrerPolicy:"same-origin"
      });
      const data=await response.json().catch(()=>null);
      if(controller!==current || current.signal.aborted)throw new Failure("network");
      if(response.status===401)throw new Failure(token?"expired":"invalid_credentials");
      if(response.status===429)throw new Failure("rate");
      if(!response.ok || !data || data.ok===false){
        const known=["account_exists","invalid_identifier","invalid_credentials","weak_password","password_too_long","invalid_or_ineligible"];
        throw new Failure(known.includes(data?.error)?data.error:"failed");
      }
      return data;
    }finally{clearTimeout(timeout)}
  }
  async function openDashboard(){
    phase="portal";render();
    const data=await call("portal",{page:"dashboard"});
    if(typeof data.url!=="string" || !/^https:\/\/api\.solnext\.app\/go\/launch#[a-f0-9]{64}$/.test(data.url))
      throw new Failure("failed");
    location.replace(data.url);
  }
  async function advance(skip=false){
    if(controller)return;
    const login=authPhase();
    const body=login?credentials():null;
    if(login && !body)return;
    if(phase==="bind" && !skip && !validCode.test(code()))return bad("invalidCode","code");
    const epoch=generation;
    controller=new AbortController();error="";render();
    try{
      if(login){
        const user=await call(phase,body);
        if(user.ok!==true || typeof user.token!=="string" || !/^sol_sess_[a-f0-9]{48}$/.test(user.token))throw new Failure("failed");
        token=user.token;
        name=typeof user.display_name==="string"?user.display_name.slice(0,48):"";
        clearPasswords();
        $("identifier").value="";
        phase="status";render();
      }
      if(phase==="status" || phase==="activate"){
        const result=await call(phase);
        if(result.enabled!==true || typeof result.linked!=="boolean")throw new Failure("unavailable");
        if(!result.linked){phase="activate";return}
        if(code()){phase="bind";return}
      }else if(phase==="bind" && !skip){
        const result=await call("bind",{code:code()});
        if(result.ok!==true)throw new Failure("failed");
      }
      await openDashboard();
    }catch(e){
      if(generation!==epoch)return;
      error=e instanceof Failure?e.message:"network";
      if(error==="expired"){reset();error="expired"}
      else if(phase==="activate"){phase="status";error="uncertain"}
    }finally{
      if(generation===epoch){
        controller=null;render();
        if(!authPhase())$("title").focus();
      }else render();
    }
  }
  $("entry").addEventListener("submit",event=>{event.preventDefault();advance()});
  $("entry").addEventListener("input",event=>{
    event.target.removeAttribute("aria-invalid");
    if(error){error="";$("notice").hidden=true}
  });
  $("skip").onclick=()=>advance(true);
  $("logout").onclick=async()=>{
    if(controller)return;
    controller=new AbortController();render();
    let failed=false;
    try{await call("logout",{})}catch{failed=true}
    reset();if(failed)error="logoutError";
    render();$("identifier").focus();
  };
  $("toggle").onclick=()=>{
    if(controller||!authPhase())return;
    phase=phase==="login"?"register":"login";
    clearPasswords();error="";$("agree").checked=false;
    document.querySelectorAll("[aria-invalid]").forEach(node=>node.removeAttribute("aria-invalid"));
    render();$("identifier").focus();
  };
  $("language").onclick=()=>{en=!en;render()};
  $("reveal").onclick=()=>{
    const show=$("password").type==="password";
    $("password").type=show?"text":"password";
    $("reveal").setAttribute("aria-pressed",String(show));
    $("reveal").setAttribute("aria-label",t(show?"hide":"show"));
  };
  $("terms").onclick=()=>{
    $("termsCopy").replaceChildren(...strings.rules.map(pair=>{
      const p=document.createElement("p");p.textContent=pair[Number(en)];return p;
    }));
    $("policy").showModal();
  };
  $("close").onclick=()=>$("policy").close();
  $("copy").onclick=async()=>{
    let message="copied";
    try{await navigator.clipboard.writeText($("url").textContent)}
    catch{message="manual";window.getSelection()?.selectAllChildren($("url"))}
    const label=$("copy").querySelector("span");
    label.textContent=t(message);
    setTimeout(()=>{label.textContent=t("copy")},2000);
  };
  window.addEventListener("pagehide",()=>{reset();render()});
  window.addEventListener("pageshow",event=>{if(event.persisted){reset();render()}});
  render();
})();
