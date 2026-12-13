package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.core.frontier.SolDeepResearchEngine.WebSource
import ai.sol.next.core.net.LiveUsage
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.view.View
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import java.util.UUID

/** One tool view owns its jobs, transient material and results. No polling, listeners or automatic AI requests. */
internal class DeskWorkspace(
    val app:SolNextApp, val tool:String, val t:DeskWords, val scope:CoroutineScope,
    private val uid:String?,private val thread:String,initial:String
) {
    private val book=DeskNotebook(app.noBackupFilesDir,uid)
    private val initialUrl=if(tool=="browse") DeskRules.publicUrl(initial) else null
    var text by mutableStateOf(if(initialUrl!=null) "" else initial)
        private set
    var url by mutableStateOf(initialUrl.orEmpty())
    var title by mutableStateOf("")
    var details by mutableStateOf("")
    var target by mutableStateOf(t.language)
    var media by mutableStateOf("")
    var reviewed by mutableStateOf(false)
    var result by mutableStateOf("")
    var editingResult by mutableStateOf(false)
    var notice by mutableStateOf("")
    var busy by mutableStateOf("")
    var previous by mutableStateOf<String?>(null)
    var currentNote by mutableStateOf<DeskNote?>(null)
    var notes by mutableStateOf<List<DeskNote>>(emptyList())
    var loaded by mutableStateOf(false)
    var sources by mutableStateOf<List<WebSource>>(emptyList())
    var exchanges by mutableStateOf<List<DeskExchange>>(emptyList())
    var subject by mutableStateOf("")
    var focus by mutableIntStateOf(-1)
    var large by mutableStateOf(false)
    var speaking by mutableStateOf(false)
    var readIndex by mutableIntStateOf(-1)
    private var speech=0L
    private var job:Job?=null
    val dirty get()=text!=currentNote?.body.orEmpty() || title!=currentNote?.title.orEmpty()
    val ready get()=busy.isBlank()
    val modelMissing get()=t("请先配置可用模型。已取回的文字和来源仍可查看。",
        "Set up a model first. Retrieved text and sources remain available.",
        "Настройте модель. Полученный текст и источники останутся доступны.")

    fun current()=app.auth.account.value?.uid==uid && app.conversations.activeThreadId.value==thread
    init {
        if(tool=="ask") {
            val previousSearch=DeskSearchReturn.take(uid to thread,android.os.SystemClock.elapsedRealtime())
            if(initial.isBlank() && previousSearch!=null){
                subject=previousSearch.query
                text=previousSearch.draft
                sources=previousSearch.sources
                exchanges=previousSearch.history
                result=exchanges.lastOrNull()?.answer.orEmpty()
            }
        }
    }
    fun keepSearch() {
        if(tool=="ask" && current() && sources.isNotEmpty())
            DeskSearchReturn.put(uid to thread,subject,text,sources,exchanges,android.os.SystemClock.elapsedRealtime())
    }
    fun edit(next:String) {
        if(next.length>100_000){notice=t("内容过长，最多 10 万字符","Limit of 100,000 characters","До 100 000 символов");return}
        stopReading()
        previous=null
        text=next
        reviewed=false
        focus=-1
        if(tool!="ask"){editingResult=false;result=""}
        notice=""
    }
    fun replace(next:String) {
        val old=text
        edit(next)
        if(old!=text)previous=old
    }
    fun cancel() { job?.cancel() }
    fun dispose() { cancel();stopReading() }

    fun run(label:String,ms:Long=45_000L,block:suspend ()->Unit) {
        if(!ready || !current())return
        busy=label
        notice=""
        val task=scope.launch(LiveUsage.scope("desk_${UUID.randomUUID()}"), start=CoroutineStart.LAZY) {
            try {
                withTimeout(ms) { block() }
            } catch (_:TimeoutCancellationException) {
                notice=t("处理超时，已保留原文","Timed out. The original is intact.","Время истекло. Исходный текст сохранён.")
            } catch (cancel:CancellationException) {
                throw cancel
            } catch (_:Exception) {
                notice=if(tool=="notes")t("未能完成。请核对笔记版本、存储空间或模型设置，原文已保留。",
                    "Check note version, storage or model settings. Your text is intact.",
                    "Проверьте версию, память и настройки модели. Исходный текст сохранён.")
                else t("未能完成，请检查访问权限、网络或模型。原文已保留。",
                    "Check access, connection or model settings. Your text is intact.",
                    "Проверьте доступ, сеть или модель. Текст сохранён.")
            } finally {busy=""}
        }
        job=task
        task.invokeOnCompletion { scope.launch { if(job===task)busy="" } }
        task.start()
    }

    fun loadNotes()=run(t("载入笔记","Loading notes","Загрузка заметок")) {
        val rows=withContext(Dispatchers.IO){book.load()}
        if(current()){notes=rows;loaded=true}
    }
    fun openNote(row:DeskNote?) {
        currentNote=row
        title=row?.title.orEmpty()
        edit(row?.body.orEmpty())
        previous=null
    }
    fun saveNote(delete:Boolean=false) {
        val base=currentNote
        if(!loaded || (delete && base==null) || (!delete && text.isBlank()))return
        val body=if(delete)null else text
        val caption=title
        run(t("更新笔记","Saving notes","Сохранение")) {
            val rows=withContext(Dispatchers.IO){book.update(base,caption,body,::current)}
            if(current()){
                notes=rows
                openNote(if(delete)null else rows.first())
                notice=if(delete)t("已删除","Deleted","Удалено") else t("已加密保存在本机","Saved encrypted on this device","Сохранено на устройстве в зашифрованном виде")
            }
        }
    }

    fun paste(view:View) {
        if(!ready || !current() || !view.hasWindowFocus()){
            notice=t("请在当前窗口获得焦点后再读","Focus this window first","Сначала активируйте окно");return
        }
        // Read plain text on this tap only. Never dereference pasted URIs or invoke Intent coercion.
        val clip=runCatching {app.getSystemService(ClipboardManager::class.java)?.primaryClip}.getOrNull()
        val raw=clip?.takeIf { it.itemCount>0 }?.getItemAt(0)?.text?.toString()
        if(raw.isNullOrBlank())notice=t("没有可读的剪贴板文字","No clipboard text available","Нет доступного текста")
        else replace(raw)
    }
    fun copy(value:String) {
        if(value.isBlank() || !current())return
        notice=if(runCatching {
            checkNotNull(app.getSystemService(ClipboardManager::class.java)).setPrimaryClip(ClipData.newPlainText("Sol",value))
        }.isSuccess)t("已复制","Copied","Скопировано") else t("复制失败","Copy failed","Не удалось скопировать")
    }
    fun capture(uri:Uri?=null) {
        val social=tool=="social"
        run(t("本机识别中","Recognizing on device","Распознавание на устройстве"),18_000) {
            val value=if(uri==null)DeskMedia.screen(app) else DeskMedia.load(app,uri,social,t)
            if(!current())return@run
            if(value.isBlank())notice=t("没有识别出可用内容。读屏需要无障碍授权与可见的上一应用，也可选择图片。",
                "Nothing readable. Screen capture needs accessibility access and a visible previous app. You can also pick an image.",
                "Нет доступного текста. Для захвата нужен доступ к спецвозможностям и предыдущее приложение. Можно выбрать фото.")
            else if(social){media=value;editingResult=false;result=""} else replace(value)
        }
    }

    fun page(openTab:Boolean) {
        val link=DeskRules.publicUrl(url)
        if(!openTab && link==null){notice=t("请输入公开网页的网址","Enter a public web address","Укажите адрес общедоступной страницы");return}
        run(t("读取网页","Reading page","Чтение страницы"),10_000) {
            val article=if(openTab) {
                val browser=app.interactiveBrowser
                val original=browser.state.value.activeTabId
                val page=browser.captureComparisonPage()
                check(original==browser.state.value.activeTabId)
                url=browser.state.value.url
                page.text
            } else app.deepResearch.fetchPageExcerpt(checkNotNull(link))
            if(!current())return@run
            if(article.isBlank())notice=t("未提取到正文，请打开网页或粘贴文字","No excerpt available. Open the page or paste text.","Текст недоступен. Откройте страницу или вставьте текст.")
            else {replace(article);notice=t("已取得网页摘录，请核对原文","Page excerpt loaded. Check the original.","Получен фрагмент. Сверьте с оригиналом.")}
        }
    }

    fun ask(follow:Boolean) {
        val question=text.trim()
        if(question.isEmpty() || question.length>550 || DeskRules.privateText(question)){
            notice=t("请使用不含隐私的简短问题，最多 550 字符","Use a non-sensitive question up to 550 characters","Задайте вопрос без личных данных до 550 символов");return
        }
        if(follow && sources.isEmpty())return
        run(if(follow)t("核对来源","Reviewing sources","Проверка источников") else t("正在搜索","Searching","Поиск")) {
            if(!follow) {
                subject=question
                sources=emptyList()
                exchanges=emptyList()
                result=""
                val pages=withTimeout(8_000) {app.deepResearch.quickWebSearch(question,8)}
                if(!current())return@run
                sources=DeskRules.web(pages)
                if(sources.isEmpty()){
                    notice=t("没有可核对的来源，请换个关键词","No usable sources. Try different terms.","Источников нет. Измените запрос.")
                    return@run
                }
            }
            if(!app.hasConfiguredModelApi()){notice=modelMissing;return@run}
            val prompt=DeskRules.make(DeskOperation.Ask,question,t.language,sources=sources,history=exchanges)
            val answer=DeskRules.citedAnswer(app.mesh.quickChat(prompt.system,prompt.input),sources.size)
            check(answer.isNotEmpty())
            if(current()){
                exchanges=(exchanges+DeskExchange(question,answer)).takeLast(12)
                edit("")
                result=answer
            }
        }
    }

    fun generate(op:DeskOperation) {
        val input=if(tool=="read" && focus>=0)DeskRules.paragraphs(text).getOrNull(focus).orEmpty() else text
        val preferences=if(op==DeskOperation.Review)"" else details
        val visual=if(op in listOf(DeskOperation.Post,DeskOperation.Video))media else ""
        val language=if(op==DeskOperation.Translate)target else t.language
        if(input.isBlank() || input.length>DeskRules.MAX_INPUT ||
            DeskRules.privateText(listOf(input,preferences,visual,language).joinToString("\n"))){
            notice=t("请先移除敏感信息，并将正文控制在 24,000 字符以内。",
                "Remove sensitive details and limit text to 24,000 characters.",
                "Удалите личные данные и сократите текст до 24 000 символов.");return
        }
        if(op==DeskOperation.Translate && target.isBlank()){
            notice=t("请填写翻译目标语言","Enter the target language","Укажите язык перевода");return
        }
        if(op==DeskOperation.Review && !DeskRules.validReview(input,reviewed)){
            notice=t("请补充真实使用体验并确认","Describe and confirm your own experience","Опишите и подтвердите свой опыт");return
        }
        if(!app.hasConfiguredModelApi()){notice=modelMissing;return}
        val prompt=DeskRules.make(op,input,language,preferences,media=visual,confirmedExperience=reviewed)
        run(op.label(t)) {
            val answer=app.mesh.quickChat(prompt.system,prompt.input)
            check(answer.isNotBlank())
            if(current()){editingResult=false;result=answer}
        }
    }

    fun stopReading() {
        speech++
        if(speaking)app.voiceSpeaker.stop()
        speaking=false
        readIndex=-1
    }
    fun read(value:String,from:Int=0,continuous:Boolean=true) {
        if(!current() || value.isBlank())return
        val parts=DeskRules.paragraphs(value)
        stopReading()
        if(from !in parts.indices)return
        if(DeskRules.privateText(if(continuous)parts.drop(from).joinToString("\n") else parts[from])){
            notice=t("请先移除敏感内容再朗读","Remove sensitive details before reading aloud","Сначала удалите личные данные");return
        }
        val id=++speech
        fun speak(i:Int) {
            if(id!=speech || !current())return
            if(i !in parts.indices){speaking=false;readIndex=-1;return}
            speaking=true
            readIndex=i
            app.voiceSpeaker.speakAloud(parts[i]) {
                scope.launch {
                    if(id!=speech)return@launch
                    if(continuous)speak(i+1) else {speaking=false;readIndex=-1}
                }
            }
        }
        speak(from)
    }
}
