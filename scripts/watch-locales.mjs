// The recorded exchange is in Chinese. Each translation describes the action on screen.
export const copy = {
  en: {
    label: 'English', locale: 'en_US', headline: 'New or used?', subject: 'An RTX 5090 on Taobao',
    title: 'New or used? An Android agent checks an RTX 5090 listing',
    intro: 'The listing says “new and sealed.” The seller mentions used cards. Watch codex go compare the two on a virtual Android screen and ask which card would ship.',
    steps: ['Open Taobao on a virtual screen and look up the RTX 5090.', 'The listing promises a sealed card and a three-year warranty.', 'The seller mentions cards removed from PCs. The agent asks which condition applies.', 'The seller says this one is new. The agent offers CNY 54,500. No sale is shown.'],
    replay: 'Follow the conversation', prompt: 'Try this with a listing',
    task: 'Compare the listing with the seller’s replies. Check condition, warranty and total price with shipping. Draft one question about any mismatch. Show me before sending or buying anything.',
    context: 'codex go runs Codex CLI on Android. With the required permissions, it can use apps on a virtual screen while you keep using your phone.',
    actions: ['Copy task', 'Copied', 'Share', 'Copy link', 'Download for Android', 'All demos', 'Language', 'Recording', 'Independent project. No affiliation with OpenAI.', 'Select and copy the text below.']
  },
  zh: {
    label: '简体中文', locale: 'zh_CN', headline: '全新，还是拆机？', subject: '淘宝上的一张 RTX 5090',
    title: '全新还是拆机？安卓智能体在淘宝核对 RTX 5090 成色',
    intro: '标题写着“全新未拆”，客服却提到了回收拆机卡。看 codex go 如何在安卓虚拟屏里对照商品页和聊天记录，追问实际发货的是哪一种。',
    steps: ['在虚拟屏打开淘宝，查找 RTX 5090。', '商品标题写着全新未拆，承诺三年质保。', '客服提到回收拆机卡，智能体追问这款到底是什么成色。', '客服答复这款是全新的。智能体还价 54,500 元，画面未显示成交。'],
    replay: '按时间看对话', prompt: '拿一件商品试试',
    task: '对照商品页和客服回复，核对成色、保修和含运费的到手价。找出说法不一致的地方，帮我拟一句追问。先给我看，不要发消息或下单。',
    context: 'codex go 把 Codex CLI 带到安卓手机上。开启所需权限后，智能体可以在虚拟屏里操作应用，主屏留给你继续用。',
    actions: ['复制任务', '已复制', '分享', '复制链接', '下载安卓版', '全部演示', '语言', '实机录屏', '独立开发，与 OpenAI 无隶属关系。', '请选中下方文字并复制。']
  },
  es: {
    label: 'Español', locale: 'es_ES', headline: '¿Nueva o usada?', subject: 'Una RTX 5090 en Taobao',
    title: '¿Nueva o usada? Un agente de Android revisa una RTX 5090',
    intro: 'El anuncio dice «nueva y precintada». El vendedor menciona tarjetas usadas. En una pantalla virtual de Android, codex go contrasta las dos versiones y pregunta qué tarjeta enviará.',
    steps: ['Abre Taobao en una pantalla virtual y busca la RTX 5090.', 'El anuncio promete una tarjeta precintada y tres años de garantía.', 'El vendedor menciona tarjetas extraídas de otros equipos. El agente pide una aclaración.', 'El vendedor dice que esta es nueva. El agente ofrece 54.500 yuanes. No se ve ninguna compra.'],
    replay: 'Sigue la conversación', prompt: 'Pruébalo con un anuncio',
    task: 'Compara el anuncio con las respuestas del vendedor. Revisa el estado, la garantía y el precio con envío. Si algo no cuadra, redacta una pregunta y enséñamela antes de enviar mensajes o comprar.',
    context: 'codex go ejecuta Codex CLI en Android. Con los permisos necesarios puede usar aplicaciones en una pantalla virtual mientras sigues usando el móvil.',
    actions: ['Copiar tarea', 'Copiado', 'Compartir', 'Copiar enlace', 'Descargar para Android', 'Todas las demos', 'Idioma', 'Grabación', 'Proyecto independiente sin afiliación con OpenAI.', 'Selecciona y copia el texto de abajo.']
  },
  ja: {
    label: '日本語', locale: 'ja_JP', headline: '新品？ それとも中古？', subject: '淘宝で見つけた RTX 5090',
    title: '新品か中古か。Android エージェントが淘宝で RTX 5090 を確認',
    intro: '商品名には「新品未開封」とあるのに、店員の返信には中古品の話が出てきます。codex go は Android の仮想画面で説明と返信を照らし合わせ、どちらが届くのかを尋ねます。',
    steps: ['仮想画面で淘宝を開き、RTX 5090 を探します。', '商品名には新品未開封、3 年保証と書かれています。', '店員が PC から取り外した中古品に言及。エージェントが商品の状態を確認します。', '店員はこの商品は新品と回答。54,500 元を提示したところで終わり、成約の場面はありません。'],
    replay: 'やり取りを追う', prompt: '気になる商品で試す',
    task: '商品説明と店員の返信を照らし合わせ、商品の状態、保証、送料込みの合計金額を確認して。食い違いがあれば質問を一つ下書きして、送信や購入はせずに私に見せて。',
    context: 'codex go は Android で Codex CLI を実行します。必要な権限を設定すると、スマホを使いながら、仮想画面で別のアプリの操作を任せられます。',
    actions: ['タスクをコピー', 'コピーしました', '共有', 'リンクをコピー', 'Android 版を入手', 'すべてのデモ', '言語', '実機録画', 'OpenAI とは提携していない独立プロジェクトです。', '下のテキストを選択してコピーしてください。']
  },
  ko: {
    label: '한국어', locale: 'ko_KR', headline: '새 제품일까, 중고일까?', subject: '타오바오에서 찾은 RTX 5090',
    title: '새 제품일까, 중고일까? 안드로이드 에이전트의 RTX 5090 확인 과정',
    intro: '상품명에는 미개봉 신품이라고 쓰여 있지만 판매자는 중고 제품을 언급합니다. codex go가 안드로이드 가상 화면에서 설명과 답변을 비교하고 어떤 제품을 보낼지 묻습니다.',
    steps: ['가상 화면에서 타오바오를 열고 RTX 5090을 찾습니다.', '상품명에 미개봉 신품과 3년 보증이 표시됩니다.', '판매자가 PC에서 분리한 그래픽 카드를 언급하자 에이전트가 제품 상태를 다시 묻습니다.', '판매자는 이 제품이 신품이라고 답합니다. 에이전트가 54,500위안을 제안하며 거래 성사 여부는 나오지 않습니다.'],
    replay: '대화 흐름 보기', prompt: '관심 있는 상품으로 해 보기',
    task: '상품 설명과 판매자 답변을 비교해서 상태, 보증, 배송비 포함 가격을 확인해 줘. 내용이 다르면 질문 하나를 작성해서 먼저 보여 줘. 메시지를 보내거나 구매하지 마.',
    context: 'codex go는 안드로이드에서 Codex CLI를 실행합니다. 필요한 권한을 설정하면 휴대폰을 계속 쓰면서 가상 화면에서 앱을 조작하도록 맡길 수 있습니다.',
    actions: ['작업 복사', '복사됨', '공유', '링크 복사', '안드로이드용 다운로드', '모든 데모', '언어', '실기기 녹화', 'OpenAI와 제휴 관계가 없는 독립 프로젝트입니다.', '아래 텍스트를 선택해 복사하세요.']
  },
  fr: {
    label: 'Français', locale: 'fr_FR', headline: 'Neuve ou d’occasion ?', subject: 'Une RTX 5090 sur Taobao',
    title: 'Neuve ou d’occasion ? Un agent Android vérifie une RTX 5090',
    intro: 'L’annonce indique « neuve sous scellés ». Le vendeur évoque des cartes d’occasion. Sur un écran virtuel Android, codex go compare les deux versions et demande quelle carte sera livrée.',
    steps: ['Sur un écran virtuel, l’agent ouvre Taobao et cherche une RTX 5090.', 'L’annonce promet une carte sous scellés et trois ans de garantie.', 'Le vendeur évoque des cartes retirées de PC. L’agent demande des précisions sur son état.', 'Le vendeur confirme que celle-ci est neuve. L’agent propose 54 500 yuans. La vidéo ne montre pas de vente.'],
    replay: 'Suivre la conversation', prompt: 'Essayez avec une annonce',
    task: 'Compare l’annonce et les réponses du vendeur. Vérifie l’état, la garantie et le prix livré. Si un détail ne colle pas, rédige une question et montre-la-moi avant tout envoi ou achat.',
    context: 'codex go exécute Codex CLI sur Android. Avec les autorisations nécessaires, il peut utiliser des applications sur un écran virtuel pendant que vous utilisez votre téléphone.',
    actions: ['Copier la tâche', 'Copié', 'Partager', 'Copier le lien', 'Télécharger pour Android', 'Toutes les démos', 'Langue', 'Enregistrement', 'Projet indépendant sans affiliation avec OpenAI.', 'Sélectionnez et copiez le texte ci-dessous.']
  },
  de: {
    label: 'Deutsch', locale: 'de_DE', headline: 'Neu oder gebraucht?', subject: 'Eine RTX 5090 auf Taobao',
    title: 'Neu oder gebraucht? Ein Android-Agent prüft eine RTX 5090',
    intro: 'Im Angebot steht „neu und versiegelt“. Der Händler erwähnt gebrauchte Karten. Auf einem virtuellen Android-Bildschirm vergleicht codex go die Angaben und fragt nach, welche Karte geliefert wird.',
    steps: ['Der Agent öffnet Taobao auf einem virtuellen Bildschirm und sucht die RTX 5090.', 'Das Angebot verspricht eine versiegelte Karte und drei Jahre Garantie.', 'Der Händler erwähnt Karten aus anderen PCs. Der Agent fragt nach dem Zustand dieser Karte.', 'Laut Händler ist sie neu. Der Agent bietet 54.500 Yuan. Ein Kauf ist nicht zu sehen.'],
    replay: 'Das Gespräch im Überblick', prompt: 'Mit einem Angebot ausprobieren',
    task: 'Vergleiche das Angebot mit den Antworten des Händlers. Prüfe Zustand, Garantie und Preis inklusive Versand. Formuliere bei Widersprüchen eine Rückfrage. Zeig mir den Entwurf, ohne etwas zu senden oder zu kaufen.',
    context: 'codex go führt Codex CLI unter Android aus. Mit den nötigen Berechtigungen bedient der Agent Apps auf einem virtuellen Bildschirm, während du dein Smartphone weiter nutzt.',
    actions: ['Aufgabe kopieren', 'Kopiert', 'Teilen', 'Link kopieren', 'Für Android herunterladen', 'Alle Demos', 'Sprache', 'Aufnahme', 'Unabhängiges Projekt ohne Verbindung zu OpenAI.', 'Wähle den Text unten aus und kopiere ihn.']
  },
  pt: {
    label: 'Português', locale: 'pt_BR', headline: 'Nova ou usada?', subject: 'Uma RTX 5090 no Taobao',
    title: 'Nova ou usada? Um agente Android confere uma RTX 5090',
    intro: 'O anúncio diz “nova e lacrada”. O vendedor fala em placas usadas. Veja como o codex go compara as versões em uma tela virtual do Android e pergunta qual placa será enviada.',
    steps: ['O agente abre o Taobao em uma tela virtual e procura a RTX 5090.', 'O anúncio promete uma placa lacrada com três anos de garantia.', 'O vendedor menciona placas retiradas de outros PCs. O agente pergunta sobre o estado desta placa.', 'O vendedor diz que ela é nova. O agente oferece 54.500 yuans. O vídeo não mostra uma compra.'],
    replay: 'Acompanhe a conversa', prompt: 'Teste com um anúncio',
    task: 'Compare o anúncio com as respostas do vendedor. Confira o estado, a garantia e o preço com frete. Se houver uma divergência, escreva uma pergunta e me mostre antes de enviar qualquer mensagem ou comprar.',
    context: 'O codex go roda o Codex CLI no Android. Com as permissões necessárias, ele pode usar aplicativos em uma tela virtual enquanto você continua usando o celular.',
    actions: ['Copiar tarefa', 'Copiado', 'Compartilhar', 'Copiar link', 'Baixar para Android', 'Todas as demos', 'Idioma', 'Gravação', 'Projeto independente sem vínculo com a OpenAI.', 'Selecione e copie o texto abaixo.']
  },
  ar: {
    label: 'العربية', locale: 'ar_SA', headline: 'جديدة أم مستعملة؟', subject: 'بطاقة RTX 5090 على تاوباو',
    title: 'جديدة أم مستعملة؟ وكيل أندرويد يتحقق من عرض لبطاقة RTX 5090',
    intro: 'يقول الإعلان إن البطاقة جديدة ومختومة، لكن البائع يتحدث عن بطاقات مستعملة. على شاشة أندرويد افتراضية يقارن codex go الإعلان بالرد ويسأل عن البطاقة التي سيشحنها البائع.',
    steps: ['يفتح الوكيل تاوباو على شاشة افتراضية ويبحث عن RTX 5090.', 'يذكر الإعلان أن البطاقة مختومة مع ضمان لثلاث سنوات.', 'يتحدث البائع عن بطاقات فُكّت من أجهزة أخرى، فيسأله الوكيل عن حالة هذه البطاقة.', 'يؤكد البائع أنها جديدة. يعرض الوكيل ٥٤٬٥٠٠ يوان، ولا يظهر إتمام صفقة في التسجيل.'],
    replay: 'تابع المحادثة', prompt: 'جرّب المهمة على إعلان',
    task: 'قارن الإعلان بردود البائع. تحقّق من حالة المنتج والضمان والسعر شاملًا الشحن. إذا وجدت تناقضًا، فاكتب سؤالًا واحدًا واعرضه عليّ قبل إرسال أي رسالة أو شراء أي شيء.',
    context: 'يشغّل codex go أداة Codex CLI على أندرويد. بعد منح الأذونات المطلوبة، يمكنه استخدام التطبيقات على شاشة افتراضية بينما تواصل استخدام هاتفك.',
    actions: ['نسخ المهمة', 'تم النسخ', 'مشاركة', 'نسخ الرابط', 'تنزيل لأندرويد', 'كل العروض', 'اللغة', 'تسجيل الشاشة', 'مشروع مستقل غير تابع لشركة OpenAI.', 'حدّد النص أدناه وانسخه.']
  }
}

// Short on-screen cues leave the seller chat visible on narrow phones.
export const cues = {
  en: ['Looking up an RTX 5090 on Taobao', 'Listed as new, with a 3-year warranty', 'Used cards? Which one will ship?', 'CNY 54,500 offered. No deal shown.'],
  zh: ['在淘宝找 RTX 5090', '标题写着全新未拆，三年质保', '怎么又说是拆机卡？追问发货成色', '还价 54,500 元，未显示成交'],
  ja: ['淘宝で RTX 5090 を検索', '新品未開封、3 年保証の記載', '中古品？ 届く商品の状態を確認', '54,500 元を提示。成約は不明'],
  ko: ['타오바오에서 RTX 5090 검색', '미개봉 신품, 3년 보증 표시', '중고 제품? 배송될 제품 상태 확인', '54,500위안 제안. 거래 여부는 미확인'],
  es: ['Busca una RTX 5090 en Taobao', 'Nueva con tres años de garantía', '¿Usada? ¿Cuál enviarán?', 'Oferta de 54.500 yuanes. Sin cierre.'],
  fr: ['Recherche d’une RTX 5090 sur Taobao', 'Neuve et garantie trois ans', 'D’occasion ? Laquelle sera livrée ?', 'Offre de 54 500 yuans. Vente non confirmée.'],
  de: ['RTX 5090 auf Taobao suchen', 'Neu mit drei Jahren Garantie', 'Gebraucht? Welche Karte kommt an?', '54.500 Yuan geboten. Kauf offen.'],
  pt: ['Procurando uma RTX 5090 no Taobao', 'Nova com três anos de garantia', 'Usada? Qual placa será enviada?', 'Oferta de 54.500 yuans. Sem confirmação.'],
  ar: ['البحث عن RTX 5090 على تاوباو', 'جديدة بضمان ثلاث سنوات', 'مستعملة؟ أي بطاقة سيشحن البائع؟', 'عرض ٥٤٬٥٠٠ يوان دون تأكيد البيع']
}
