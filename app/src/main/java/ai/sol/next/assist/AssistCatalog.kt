package ai.sol.next.assist

import java.util.Locale

internal data class AssistLabel(val cn:String,val en:String,val ru:String,val tw:String=cn) {
    fun inLanguage(code:String):String = when {
        code.startsWith("zh",true) && listOf("hant","hk","tw","mo").any{code.contains(it,true)} ->tw
        code.startsWith("zh",true) ->cn
        code.startsWith("ru",true) ->ru
        else->en
    }
}

internal data class AssistSpec(
    val id:String, val group:Int,val title:AssistLabel,val hint:AssistLabel,
    val aliases:List<String> =emptyList()
)
internal object AssistCatalog {
    val groups=listOf(
        AssistLabel("通话与翻译","Conversations","Разговоры","通話與翻譯"),
        AssistLabel("表达与整理","Write and organise","Тексты и заметки","表達與整理"),
        AssistLabel("阅读与发现","Read and discover","Чтение и поиск","閱讀與探索"),
        AssistLabel("影像与声音","Images and sound","Изображения и звук","影像與聲音"))
    val all=listOf(
        AssistSpec("brief",-1,AssistLabel("今日简报","Daily brief","Сводка дня","今日簡報"),
            AssistLabel("接下来和待跟进的事","Up next and waiting","Ближайшие дела и ответы","接下來與待跟進事項"),listOf("now brief","每日简报","今天的简报","我的简报")),
        AssistSpec("call",0,AssistLabel("通话助手","Call assistant","Звонки","通話助手"),
            AssistLabel("接听与通话翻译","Answer and translate","Приём и перевод","接聽與通話翻譯"),listOf("通话翻译","来电助理","通話助理")),
        AssistSpec("speech",0,AssistLabel("语音翻译","Interpreter","Устный перевод","語音翻譯"),
            AssistLabel("听译和朗读","Listen and speak","Слушать и говорить","聽譯與朗讀"),listOf("实时翻译","同声传译","口语翻译","voice translator")),
        AssistSpec("meeting",0,AssistLabel("会议助手","Meeting assistant","Встречи","會議助手"),
            AssistLabel("发言与演示","Speech and slides","Речь и слайды","發言與簡報"),listOf("会议翻译","会中翻译")),
        AssistSpec("travel",0,AssistLabel("旅行助手","Travel assistant","В поездке","旅行助手"),
            AssistLabel("文字、语音和拍照","Text, speech, camera","Текст, речь и фото","文字、語音與拍照"),listOf("拍照翻译","旅行翻译","图片翻译","旅遊助手")),
        AssistSpec("write",1,AssistLabel("写作助手","Writing assistant","Редактор","寫作助手"),
            AssistLabel("润色与建议回复","Refine and reply","Правки и ответы","潤色與建議回覆"),listOf("改写","润色","校对","改寫","潤色","建议回复")),
        AssistSpec("notes",1,AssistLabel("笔记助手","Notes","Заметки","筆記助手"),
            AssistLabel("排版、校正与摘要","Format and summarise","Оформление и итоги","排版、校正與摘要"),listOf("记笔记","整理笔记","新建笔记")),
        AssistSpec("transcript",1,AssistLabel("转录助手","Transcription","Расшифровка","轉錄助手"),
            AssistLabel("录音转文字","Recordings to text","Из записи в текст","錄音轉文字"),listOf("录音转文字","语音转文字","錄音轉文字","音频转写")),
        AssistSpec("social",1,AssistLabel("社交编辑器","Social editor","Публикации","社交編輯器"),
            AssistLabel("贴文和体验评价","Posts and reviews","Посты и отзывы","貼文與評價"),listOf("写贴文","写评价","创建贴文")),
        AssistSpec("browse",2,AssistLabel("浏览助手","Web reader","Веб-страницы","瀏覽助手"),
            AssistLabel("网页摘要与听读","Summaries and audio","Итоги и озвучка","網頁摘要與聽讀"),listOf("朗读网页","网页摘要","总结网页")),
        AssistSpec("ask",2,AssistLabel("询问 AI","Ask AI","Спросить ИИ","詢問 AI"),
            AssistLabel("搜索、来源与追问","Search and follow up","Поиск и уточнения","搜尋與追問"),listOf("搜索并追问","联网问答","全网搜索","询问ai","詢問ai")),
        AssistSpec("read",2,AssistLabel("触控助手","Touch reader","Чтение с экрана","觸控助手"),
            AssistLabel("屏幕取词和点读","Read your screen","Выбрать и прочитать","螢幕取詞與點讀"),listOf("触控阅读","屏幕点读","屏幕阅读")),
        AssistSpec("clipboard",2,AssistLabel("智能剪贴板","Clipboard","Буфер обмена","智能剪貼板"),
            AssistLabel("按内容推荐操作","Suggested actions","Советы по тексту","建議操作"),listOf("智慧剪贴板","处理剪贴板","剪贴板助手")),
        AssistSpec("photo",3,AssistLabel("相片助手","Photo assistant","Фото","相片助手"),
            AssistLabel("局部处理与风格","Retouch and style","Ретушь и стиль","局部處理與風格"),listOf("照片助手","照片编辑","相册助手")),
        AssistSpec("creative",3,AssistLabel("创意工作室","Creative studio","Студия","創意工作室"),
            AssistLabel("草图与文字创作","Sketches and prompts","Наброски и текст","草圖與文字創作"),listOf("草图创作","草图转绘")),
        AssistSpec("clean",3,AssistLabel("音频消除器","Audio cleanup","Очистка звука","音訊消除器"),
            AssistLabel("录音与视频降噪","Reduce background noise","Шумоподавление","錄音與影片降噪"),listOf("音讯消除器","音频降噪","视频降噪","声音消除器","录音降噪")),
        AssistSpec("wallpaper",3,AssistLabel("生成式壁纸","Wallpaper","Обои","生成式螢幕牆紙"),
            AssistLabel("创作手机背景","Create a background","Создать фон","創作手機背景"),listOf("生成式屏幕墙纸","生成壁纸","做壁纸","生成式墙纸"))
    )
    val byId=all.associateBy {it.id}
    private val aliases=buildMap<String,String> {
        for(t in all) for(alias in listOf(t.title.cn,t.title.tw,t.title.en,t.title.ru,"/"+t.id)+t.aliases)
            put(alias.lowercase(Locale.ROOT),t.id)
        for(cmd in listOf("个人助理","個人助理","助理中心","助理工具","助手中心","/assist","assistant tools","помощники"))put(cmd,"assist")
    }
    data class Request(val id:String,val text:String)
    fun match(raw:String):Request? {
        if(raw.isBlank()||raw.length>100_000)return null
        val text=raw.trim()
        val sep=text.indexOfAny(charArrayOf('：',':','\n')).takeIf{it in 1..44}
            ?: if(text.startsWith("/"))text.indexOf(' ').takeIf{it in 1..24} else null
        if(sep==null && text.length>42)return null
        val start=(if(sep!=null)text.substring(0,sep) else text).trim().lowercase(Locale.ROOT)
        val cmd=listOf("请帮我打开","帮我打开","请打开","打开","打開","open ","открой ").firstOrNull {start.startsWith(it)}
        val id=aliases[start.removePrefix(cmd.orEmpty()).trim()] ?:return null
        val body=sep?.let{text.substring(it+1).trim()}.orEmpty()
        if(body.isNotEmpty() && id !in setOf("notes","write","ask","browse","creative","social","wallpaper","travel"))return null
        return Request(id,body)
    }
}
