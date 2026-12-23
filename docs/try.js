// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
(() => {
  "use strict";
  const text = {
    en: {
      lang:"Language", title:"Try codex go on Android", download:"Download", headline:"Two apps.", accent:"One request.",
      lead:"codex go runs Codex CLI on your Android phone. Give each app its own virtual screen and follow both tasks as they happen.",
      choose:"Choose a task", labels:["Two screens","Compare prices","Local CLI"],
      dual:"Open Calculator and Clock on separate virtual screens. Calculate 86 × 24 in one and read the local time in the other. Report both results. Leave alarms and settings unchanged.",
      compare:"In a shopping app, compare two single 1 m USB-C to USB-C cables rated for 60 W. List the prices and flag any missing specs. Skip bundles. Do not sign in, message sellers, add to cart or buy.",
      cli:"Use only the local CLI on my phone. Add 128, 256 and 512. Show each number’s share of the total in a table, rounded to one decimal place. Do not read or change my files.",
      copy:"Copy task", share:"Share task", copied:"Copied. Open a new chat in codex go, paste and send.",
      installed:"Already installed? Open codex go, start a new chat, paste the task and send it.",
      manual:"Select the task above and copy it manually.", linkCopied:"Task link copied.", link:"Copy this link to share the task.",
      star:"Was this useful? Give codex go a Star on GitHub.", play:"Play clip", earlier:"Earlier Android recording",
      captions:["Taobao and JD side by side","Comparing graphics card prices on Taobao"],
      first:"First time here?",install:"Get the ARM64 APK",
      sign:"Install on Android 10 or later. Sign in or create an account. Follow the prompts to grant the permissions your task needs.",
      models:"In Models, choose Profiles. Add your own model or activate the hosted service and select Use for chat. Usage may incur fees.",
      price:"Model pricing",send:"Paste a task into a new chat. You can watch the virtual screens and take over at any time.",
      publisher:"Independently published by Chongyang. No affiliation with OpenAI. The public source covers earlier releases."
    },
    zh: {
      lang:"语言",title:"在安卓手机上试试 codex go",download:"下载",headline:"两个应用，",accent:"一句话安排。",
      lead:"codex go 在安卓手机上运行 Codex CLI。两个应用各用一块虚拟屏，进度一目了然。",
      choose:"选择要试的任务",labels:["双屏协作","商品比价","本机 CLI"],
      dual:"请在两块虚拟屏上分别打开计算器和时钟。一边算 86 × 24，一边查看本地时间。把两项结果一起告诉我，不改闹钟和系统设置。",
      compare:"在手机里的购物应用找两款 1 米长、60W、双头 USB-C 的充电线，比较单条价格。排除套装，规格不清楚就标明。不要登录、联系商家、加购物车或下单。",
      cli:"只用手机本机的 CLI 计算 128、256、512 的总和，列一张表说明每个数占总和的百分比，保留一位小数。不读取或修改我的文件。",
      copy:"复制任务",share:"分享任务",copied:"已复制。打开 codex go，新建聊天，粘贴并发送。",
      installed:"已经安装？打开 codex go，新建聊天，粘贴任务并发送。",
      manual:"请长按上面的任务文字，选中后手动复制。",linkCopied:"已复制这条任务的分享链接。",link:"复制下面的链接，就能分享这条任务。",
      star:"觉得有用？去 GitHub 给 codex go 点个 Star。",play:"播放演示",earlier:"早期安卓实录",
      captions:["淘宝和京东各开一屏","在淘宝对比显卡价格"],
      first:"第一次用？",install:"下载 ARM64 安装包",
      sign:"在 Android 10 或更高版本上安装。注册或登录后，按引导授权任务所需的权限。",
      models:"打开侧栏「模型设置」里的「模型配置」。可以添加自己的模型，也可以开通模型服务，选择「用于对话」并确认。使用模型可能产生费用。",
      price:"查看模型价格",send:"新建聊天并粘贴任务。用到虚拟屏时，你可以查看执行过程，随时接管。",
      publisher:"由 codex go 独立发行，与 OpenAI 无隶属关系。公开源码对应早期版本。"
    },
    ja: {
      lang:"言語",title:"Android で codex go を試す",download:"ダウンロード",headline:"2つのアプリに、",accent:"ひとことで。",
      lead:"codex go なら Android スマホで Codex CLI が動きます。アプリごとに仮想画面を開いて、両方の作業を見守れます。",
      choose:"タスクを選択",labels:["2画面","価格比較","端末の CLI"],
      dual:"別々の仮想画面で電卓と時計を開いてください。電卓で 86 × 24 を計算し、時計で現地時刻を確認して、両方の結果を教えてください。アラームと設定は変更しないでください。",
      compare:"ショッピングアプリで、長さ 1 m、60 W、両端 USB-C の充電ケーブルを2種類探し、1本の価格を比較してください。セット品を除き、不明な仕様は明記してください。ログイン、出品者への連絡、カート追加、購入はしないでください。",
      cli:"スマホ内の CLI だけを使って 128、256、512 の合計を求め、それぞれの割合を小数点以下1桁のパーセントで表にしてください。私のファイルの読み取りや変更はしないでください。",
      copy:"タスクをコピー",share:"共有",copied:"コピーしました。codex go の新しいチャットに貼り付けて送信してください。",
      installed:"インストール済みなら、codex go で新しいチャットを開き、貼り付けて送信してください。",
      manual:"上の文章を選択して手動でコピーしてください。",linkCopied:"共有リンクをコピーしました。",link:"このリンクをコピーして共有してください。",
      star:"役に立ったら GitHub で codex go に Star を。",play:"動画を再生",earlier:"初期版 Android の録画",
      captions:["淘宝と京東を別々の画面で","淘宝でグラフィックボードの価格を比較"],
      first:"初めての方へ",install:"ARM64 APK をダウンロード",
      sign:"Android 10 以降の端末にインストールします。登録またはログイン後、案内に沿って必要な権限を許可してください。",
      models:"モデル設定のプロファイルで、自分のモデルを追加するか、提供サービスを有効にしてチャット用に選択します。利用料がかかる場合があります。",
      price:"モデル料金（英語）",send:"新しいチャットにタスクを貼り付けます。仮想画面で作業を確認し、いつでも自分で操作できます。",
      publisher:"codex goによる独立配布で、OpenAI とは提携していません。公開ソースコードは初期版のものです。"
    },
    ko: {
      lang:"언어",title:"Android에서 codex go 사용해 보기",download:"다운로드",headline:"앱 두 개를",accent:"한마디로.",
      lead:"codex go는 안드로이드 휴대전화에서 Codex CLI를 실행합니다. 앱마다 가상 화면을 열고 두 작업의 진행 상황을 함께 확인하세요.",
      choose:"작업 선택",labels:["화면 두 개","가격 비교","기기 CLI"],
      dual:"가상 화면 두 개에 계산기와 시계를 각각 열어 줘. 계산기에서 86 × 24를 계산하고 시계에서 현지 시간을 확인한 뒤 두 결과를 함께 알려 줘. 알람이나 설정은 바꾸지 마.",
      compare:"쇼핑 앱에서 길이 1m, 60W, 양쪽 모두 USB-C인 충전 케이블 두 종류의 낱개 가격을 비교해 줘. 묶음 상품은 빼고 불명확한 사양은 표시해 줘. 로그인, 판매자 연락, 장바구니 담기, 구매는 하지 마.",
      cli:"휴대전화의 로컬 CLI만 사용해 128, 256, 512의 합계를 구해 줘. 각 숫자가 차지하는 비율을 소수점 첫째 자리까지 퍼센트로 표에 정리해 줘. 내 파일을 읽거나 수정하지 마.",
      copy:"작업 복사",share:"작업 공유",copied:"복사했어요. codex go에서 새 채팅을 열고 붙여넣어 보내세요.",
      installed:"이미 설치했나요? codex go에서 새 채팅을 열고 작업을 붙여넣어 보내세요.",
      manual:"위 작업을 선택한 다음 직접 복사하세요.",linkCopied:"작업 링크를 복사했어요.",link:"아래 링크를 복사해 작업을 공유하세요.",
      star:"유용했다면 GitHub에서 codex go에 Star를 남겨 주세요.",play:"영상 재생",earlier:"초기 Android 버전 녹화",
      captions:["타오바오와 징둥을 각 화면에","타오바오에서 그래픽 카드 가격 비교"],
      first:"처음 사용하시나요?",install:"ARM64 APK 다운로드",
      sign:"Android 10 이상에서 설치하세요. 가입하거나 로그인한 후 안내에 따라 필요한 권한을 허용하세요.",
      models:"모델 설정의 프로필에서 내 모델을 추가하거나 제공되는 모델 서비스를 활성화하고 채팅용으로 선택하세요. 사용료가 발생할 수 있습니다.",
      price:"모델 요금(영어)",send:"새 채팅에 작업을 붙여넣으세요. 가상 화면을 보면서 언제든 직접 제어할 수 있습니다.",
      publisher:"중양이 독립 배포하며 OpenAI와 제휴 관계가 없습니다. 공개 소스 코드는 초기 버전에 해당합니다."
    },
    es: {
      lang:"Idioma",title:"Prueba codex go en Android",download:"Descargar",headline:"Dos apps.",accent:"Una sola petición.",
      lead:"codex go ejecuta Codex CLI en tu teléfono Android. Abre una pantalla virtual para cada app y sigue las dos tareas a la vez.",
      choose:"Elige una tarea",labels:["Dos pantallas","Comparar precios","CLI local"],
      dual:"Abre la calculadora y el reloj en dos pantallas virtuales distintas. Calcula 86 × 24 en una y consulta la hora local en la otra. Dime ambos resultados sin cambiar alarmas ni ajustes.",
      compare:"En una app de compras, compara el precio por unidad de dos cables USB-C a USB-C de 1 m y 60 W. Descarta los paquetes e indica qué datos faltan. No inicies sesión, contactes a vendedores, añadas al carrito ni compres.",
      cli:"Usa solo la CLI local del teléfono para sumar 128, 256 y 512. Muestra en una tabla qué porcentaje del total representa cada número, con un decimal. No leas ni modifiques mis archivos.",
      copy:"Copiar tarea",share:"Compartir",copied:"Copiado. Abre un chat nuevo en codex go, pega la tarea y envíala.",
      installed:"¿Ya tienes codex go? Abre un chat nuevo, pega la tarea y envíala.",
      manual:"Selecciona la tarea de arriba y cópiala manualmente.",linkCopied:"Enlace de la tarea copiado.",link:"Copia este enlace para compartir la tarea.",
      star:"¿Te sirvió? Dale una estrella a codex go en GitHub.",play:"Reproducir",earlier:"Grabación de la app para Android en una versión anterior",
      captions:["Taobao y JD en dos pantallas","Comparativa de tarjetas gráficas en Taobao"],
      first:"¿Primera vez?",install:"Descarga el APK para ARM64",
      sign:"Instala la app en Android 10 o posterior. Inicia sesión o crea una cuenta y concede los permisos que necesite tu tarea.",
      models:"En Modelos, abre Perfiles. Añade tu propio modelo o activa el servicio y selecciona Usar en el chat. Pueden aplicarse cargos por uso.",
      price:"Precios de los modelos (en inglés)",send:"Pega la tarea en un chat nuevo. Puedes observar las pantallas virtuales y tomar el control cuando quieras.",
      publisher:"Chongyang publica codex go de forma independiente, sin afiliación con OpenAI. El código público corresponde a versiones anteriores."
    },
    pt: {
      lang:"Idioma",title:"Experimente o codex go no Android",download:"Baixar",headline:"Dois apps.",accent:"Um só pedido.",
      lead:"O codex go executa o Codex CLI no seu celular Android. Abra uma tela virtual para cada app e acompanhe as duas tarefas ao mesmo tempo.",
      choose:"Escolha uma tarefa",labels:["Duas telas","Comparar preços","CLI local"],
      dual:"Abra a calculadora e o relógio em telas virtuais separadas. Calcule 86 × 24 em uma e consulte a hora local na outra. Diga os dois resultados sem alterar alarmes nem configurações.",
      compare:"Em um app de compras, compare os preços unitários de dois cabos USB-C para USB-C de 1 m e 60 W. Ignore kits e indique dados ausentes. Não faça login, não contate vendedores, não adicione ao carrinho e não compre.",
      cli:"Use apenas a CLI local do celular para somar 128, 256 e 512. Mostre em uma tabela o percentual de cada número no total, com uma casa decimal. Não leia nem altere meus arquivos.",
      copy:"Copiar tarefa",share:"Compartilhar",copied:"Tarefa copiada. Abra um novo chat no codex go, cole e envie.",
      installed:"Já instalou o codex go? Abra um novo chat, cole a tarefa e envie.",
      manual:"Selecione o texto da tarefa acima e copie manualmente.",linkCopied:"Link da tarefa copiado.",link:"Copie este link para compartilhar a tarefa.",
      star:"Foi útil? Dê uma estrela ao codex go no GitHub.",play:"Reproduzir vídeo",earlier:"Gravação de uma versão anterior para Android",
      captions:["Taobao e JD em telas separadas","Comparação de placas de vídeo no Taobao"],
      first:"Primeira vez?",install:"Baixar o APK para ARM64",
      sign:"Instale o app no Android 10 ou superior. Entre na sua conta ou cadastre-se e autorize as permissões necessárias para a tarefa.",
      models:"Em Modelos, abra Perfis. Adicione o seu modelo ou ative o serviço e escolha Usar no chat. O uso pode gerar cobranças.",
      price:"Preços dos modelos (em inglês)",send:"Cole a tarefa em um novo chat. Você pode acompanhar as telas virtuais e assumir o controle a qualquer momento.",
      publisher:"Publicado de forma independente por Chongyang, sem vínculo com a OpenAI. O código público corresponde a versões anteriores."
    }
  };

  const id = v => document.getElementById(v);
  const params = new URLSearchParams(location.search);
  const tasks = ["dual","compare","cli"];
  const labels = {
    en:["Save task","Remove","Saved in this browser. This task will open first next time.","Removed from this browser.","This browser cannot save the task."],
    zh:["保存常用任务","移除常用任务","已保存到本机浏览器，下次打开体验页优先显示。","已移除常用任务。","当前浏览器无法保存，请检查本机存储设置。"],
    ja:["タスクを保存","保存を解除","このブラウザに保存しました。次回はこのタスクが最初に開きます。","保存したタスクを削除しました。","このブラウザでは保存できません。"],
    ko:["작업 저장","저장 취소","이 브라우저에 저장했어요. 다음에 이 작업이 먼저 열려요.","저장한 작업을 삭제했어요.","이 브라우저에 저장할 수 없어요."],
    es:["Guardar tarea","Quitar","Guardada en este navegador. Esta tarea se abrirá primero la próxima vez.","Tarea quitada de este navegador.","No se pudo guardar en este navegador."],
    pt:["Salvar tarefa","Remover","Salva neste navegador. A tarefa abrirá primeiro na próxima visita.","Tarefa removida deste navegador.","Não foi possível salvar neste navegador."]
  };
  const pref = "codex-go.try.favorite";
  function readSaved() {
    try {
      const saved = localStorage.getItem(pref);
      if (tasks.includes(saved)) return saved;
    } catch {}
    return "";
  }
  let toastTimer;
  function favorite() {
    const active = readSaved() === task;
    id("save").setAttribute("aria-pressed", String(active));
    id("save").querySelector("span").textContent=labels[lang][active ? 1 : 0];
  }
  id("save").addEventListener("click",()=>{
    const remove = readSaved() === task;
    let message;
    try {
      if (remove) localStorage.removeItem(pref);
      else localStorage.setItem(pref,task);
      message=labels[lang][remove ? 3 : 2];
    } catch { message=labels[lang][4]; }
    favorite();
    clearTimeout(toastTimer);
    id("notice").hidden=false;
    id("notice").textContent=message;
    toastTimer=setTimeout(()=>{id("notice").hidden=true;},3500);
  });
  addEventListener("storage",e=>{ if (e.key === pref || e.key === null) favorite(); });
  const language = value => (value || "").toLowerCase().split(/[-_]/)[0];
  const available = code => Object.prototype.hasOwnProperty.call(text,code);
  let lang = [params.get("lang"),...(navigator.languages || []),navigator.language].map(language).find(available) || "en";
  let task = tasks.includes(params.get("task")) ? params.get("task") : readSaved() || "dual";
  let revision = 0, clipIndex = 0;
  const buttons = [...document.querySelectorAll("[data-task]")];
  const video = document.querySelector("video");
  const figure = document.querySelector("figure");
  const report = name => { try { window.goAction?.(name); } catch {} };
  function finish() {
    figure.classList.remove("watching");
    id("play").hidden = false;
    video.controls = false;
  }
  function render(updateUrl) {
    revision++;
    id("notice").hidden=true;
    favorite();
    const t = text[lang];
    document.documentElement.lang = lang === "zh" ? "zh-CN" : lang;
    document.title = t.title;
    id("lang").value = lang;
    id("lang").setAttribute("aria-label", t.lang);
    id("choices").setAttribute("aria-label", t.choose);
    id("manual").setAttribute("aria-label",t.link);
    document.querySelectorAll("[data-t]").forEach(el => { el.textContent=t[el.dataset.t]; });
    buttons.forEach((b,i) => {
      b.setAttribute("aria-pressed",String(b.dataset.task===task));
      b.textContent = t.labels[i];
    });
    id("task").textContent = t[task];
    id("manual").hidden = true;
    id("manual").value = "";
    id("next").classList.remove("done");
    id("next").textContent = t.installed;
    id("privacy").textContent = {zh:"隐私说明",en:"Privacy",ja:"プライバシー",ko:"개인정보",es:"Privacidad",pt:"Privacidade"}[lang];
    id("privacy").href = "privacy.html?lang=" + (lang === "zh" ? "zh" : "en") + "#network";
    id("group").hidden = lang !== "zh";
    id("price").href = "model-pricing.html?lang=" + (lang==="zh" ? "zh" : "en");
    const clip = task==="compare" ? 1 : 0;
    if (clipIndex !== clip) {
      video.pause();
      clipIndex = clip;
      const prefix = "media/v030/demo-v030-" + (clip ? "taobao" : "multiscreen");
      video.poster = prefix+"-poster.png";
      video.src = id("clip").href = prefix+".mp4";
      id("clip").textContent = clip ? "MP4 · 0:28" : "MP4 · 0:10";
      finish();
    }
    id("caption").textContent = t.captions[clip];
    id("play").setAttribute("aria-label",t.play+" · "+t.captions[clip]);
    if (updateUrl) {
      const url = new URL(location.href);
      url.searchParams.set("task",task);
      url.searchParams.set("lang",lang);
      history.replaceState(null,"",url);
    }
  }
  const status = message => {
    id("next").classList.add("done");
    id("next").textContent=message;
  };
  async function clipboard(value) {
    try { await navigator.clipboard.writeText(value); return true; } catch { return false; }
  }
  id("lang").addEventListener("change", e => {lang=e.target.value;render(true);});
  buttons.forEach(b=>b.addEventListener("click",()=>{task=b.dataset.task;render(true);}));
  id("copy").addEventListener("click",async()=>{
    const ticket=revision, t=text[lang];
    const ok = await clipboard(t[task]);
    if (revision!==ticket) return;
    id("manual").hidden=true;
    if (ok) {
      status(t.copied);
      id("star").hidden=false;
      report("copy");
    } else {
      const range=document.createRange();
      range.selectNodeContents(id("task"));
      window.getSelection()?.removeAllRanges();
      window.getSelection()?.addRange(range);
      status(t.manual);
    }
  });
  id("share").addEventListener("click",async()=>{
    const ticket=revision, t=text[lang];
    const url = "https://solnext.app/try.html?"+new URLSearchParams({task,src:"share",lang});
    if (navigator.share) {
      try { await navigator.share({url,title:t.title}); report("share"); return; }
      catch(e) { if (e.name==="AbortError") return; }
    }
    if (ticket!==revision) return;
    const ok = await clipboard(url);
    if (ticket!==revision) return;
    if (ok) {status(t.linkCopied);report("share");}
    else {
      status(t.link);
      id("manual").hidden=false;
      id("manual").value=url;
      id("manual").select();
    }
  });
  id("play").addEventListener("click",async()=>{
    id("play").hidden=true;
    video.controls=true;
    figure.classList.add("watching");
    if (matchMedia("(max-width:850px)").matches) figure.scrollIntoView({block:"center"});
    try { await video.play(); } catch { video.controls=true; }
  });
  video.addEventListener("ended",finish);
  video.addEventListener("playing",()=>report("watch"),{once:true});
  id("clip").addEventListener("click",()=>report("watch"));
  document.querySelectorAll(".download,.get").forEach(a=>a.addEventListener("click",()=>{
    id("star").hidden=false;
    report("download");
  }));
  for (const key of ["group","price","star"]) id(key).addEventListener("click",()=>report(key));
  finish();
  render(false);
})();
