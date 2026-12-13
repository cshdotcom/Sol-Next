@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.LocalSolLanguage
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay

@Composable internal fun DeskTools(app:SolNextApp,tool:String,navigate:(String)->Unit) {
    val user by app.auth.account.collectAsState()
    val thread by app.conversations.activeThreadId.collectAsState()
    val code=LocalSolLanguage.current.code
    key(tool,user?.uid,thread){
        val scope=rememberCoroutineScope()
        val desk=remember { DeskWorkspace(app,tool,DeskWords(code),scope,user?.uid,thread,AssistBridge.take().orEmpty()) }
        DisposableEffect(desk){onDispose {desk.dispose()}}
        LaunchedEffect(desk) { if(tool=="notes")desk.loadNotes() }
        DeskPage(desk,navigate)
    }
}

@Composable private fun Hint(value:String,modifier:Modifier=Modifier) {
    Text(value,modifier,color=MaterialTheme.colorScheme.onSurfaceVariant,fontSize=13.sp,lineHeight=19.sp)
}

@Composable private fun Actions(content:@Composable FlowRowScope.()->Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(6.dp),
        verticalArrangement=Arrangement.spacedBy(3.dp),content=content)
}

@Composable private fun Action(label:String,enabled:Boolean=true,primary:Boolean=false,tag:String="",onClick:()->Unit) {
    val focus=LocalFocusManager.current
    val invoke={focus.clearFocus();onClick()}
    val modifier=if(tag.isBlank())Modifier else Modifier.testTag("desk-$tag")
    val padding=PaddingValues(horizontal=13.dp,vertical=10.dp)
    if(primary)Button(invoke,modifier,enabled=enabled,shape=RoundedCornerShape(13.dp),contentPadding=padding) {
        Text(label,fontWeight=FontWeight.SemiBold)
    } else TextButton(invoke,modifier,enabled=enabled,contentPadding=padding){ Text(label) }
}

@Composable private fun Entry(label:String,value:String,enabled:Boolean,tag:String,min:Int=1,max:Int=1,
    placeholder:String="",change:(String)->Unit) {
    OutlinedTextField(value,change,Modifier.fillMaxWidth().testTag("desk-$tag"),readOnly=!enabled,
        shape=RoundedCornerShape(16.dp),label={Text(label)},placeholder={if(placeholder.isNotBlank())Text(placeholder)},
        minLines=min,maxLines=max,singleLine=max==1)
}

@Composable private fun DeskPage(d:DeskWorkspace,navigate:(String)->Unit) {
    val t=d.t
    val tool=d.tool
    val colors=MaterialTheme.colorScheme
    val scroll=rememberLazyListState()
    val view=LocalView.current
    val focus=LocalFocusManager.current
    val can=d.ready && d.text.isNotBlank()
    var mode by remember {mutableStateOf(DeskOperation.Post)}
    var noteList by remember {mutableStateOf(false)}
    var noteQuery by remember {mutableStateOf("")}
    var confirm by remember {mutableStateOf<(() -> Unit)?>(null)}
    var delete by remember {mutableStateOf(false)}
    val regions=remember(tool,d.text) {if(tool=="read")DeskRules.paragraphs(d.text) else emptyList()}
    val picker=rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if(uri!=null && d.current() && d.ready)d.capture(uri)
    }
    fun route(destination:String,value:String?=null){
        if(!d.current() || !d.ready)return
        val move={
            focus.clearFocus()
            if(value!=null)AssistBridge.put(value) else AssistBridge.clear()
            navigate(destination)
        }
        if(tool=="notes" && d.dirty)confirm=move else move()
    }
    fun choose(note:DeskNote?) {
        val select={d.openNote(note);noteList=false}
        if(d.dirty)confirm=select else select()
    }
    fun openLink(address:String) {
        val link=DeskRules.publicUrl(address) ?:return
        if(d.app.interactiveBrowser.state.value.agentRunning) {
            d.notice=t("浏览器任务正在执行","A browser task is running","Браузер занят");return
        }
        d.keepSearch()
        route("browser",link)
    }
    val hasResult=d.result.isNotBlank() || d.editingResult
    LaunchedEffect(hasResult,d.exchanges.size, d.sources.size) {
        if(hasResult || d.sources.isNotEmpty()) {
            // Keep the original editor above the preview. The new answer is always the next item.
            scroll.animateScrollToItem(1)
        }
    }
    Column(Modifier.fillMaxSize().testTag("desk-$tool")) {
        if(!d.ready || d.speaking || d.notice.isNotEmpty()) {
            Surface(color=colors.primaryContainer.copy(alpha=.42f),shape=RoundedCornerShape(14.dp),
                modifier=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=4.dp)) {
                Column {
                    if(!d.ready)LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(Modifier.padding(start=14.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text(if(!d.ready)d.busy else if(d.speaking)t("朗读中","Reading","Чтение")+" · ${d.readIndex+1}"
                            else d.notice,Modifier.weight(1f),fontSize=13.sp,lineHeight=18.sp)
                        Action(if(!d.ready)t("取消","Cancel","Отмена") else if(d.speaking)t("停止","Stop","Стоп")
                            else t("关闭","Close","Закрыть")) {
                            if(!d.ready)d.cancel() else if(d.speaking)d.stopReading() else d.notice=""
                        }
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(),state=scroll,
            contentPadding=PaddingValues(start=17.dp,top=8.dp,end=17.dp,bottom=36.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            item("editor") {
                Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    when(tool) {
                        "notes"->{
                            Actions {
                                Action(t("全部笔记","My notes","Заметки")+" · ${d.notes.size}",d.ready && d.loaded,tag="notes-list"){
                                    noteList=!noteList
                                }
                                Action(t("新建","New","Создать"),d.ready && d.loaded,tag="new"){choose(null)}
                                if(d.currentNote!=null)Action(t("删除","Delete","Удалить"),d.ready,tag="delete"){delete=true}
                                if(d.ready && !d.loaded)Action(t("重试","Retry","Повторить")){d.loadNotes()}
                            }
                            if(noteList)NoteList(d,noteQuery,{noteQuery=it},::choose)
                            Entry(t("标题","Title","Заголовок"),d.title,d.ready,"title"){d.title=it.take(100)}
                        }
                        "browse"->{
                            Entry(t("公开网页地址","Public web address","Адрес страницы"),d.url,d.ready,"url",placeholder="https://…"){
                                d.url=it.take(900)
                            }
                            Actions {
                                Action(t("读取网页","Get excerpt","Загрузить"),d.ready && d.url.isNotBlank(),true,"fetch"){d.page(false)}
                                Action(t("读取当前标签页","Read open tab","Текущая вкладка"),d.ready,tag="tab"){d.page(true)}
                                Action(t("内置浏览器","Browser","Браузер"),d.ready){
                                    val address=DeskRules.publicUrl(d.url)
                                    if(address!=null)openLink(address) else route("browser")
                                }
                            }
                        }
                        "ask"->{
                            if(d.subject.isNotBlank())Hint(t("当前检索","Current search","Текущий поиск")+" · "+d.subject.take(180))
                            Hint(t("搜索会提交当前问题。追问只使用本轮来源。","Search sends this question to search providers. Follow-ups use the current sources.",
                                "Поиск отправляет вопрос поисковой службе. Уточнения используют те же источники."))
                        }
                        "read"->{
                            Hint(t("读屏会短暂切回上个应用，只识别一次。点选下方段落可听读或解释。",
                                "Capture briefly returns to the previous app once. Tap a passage to listen or ask about it.",
                                "Для снимка откроется предыдущее приложение. Выберите абзац для чтения или пояснения."))
                            Actions {
                                Action(t("读取上一屏","Read previous screen","Считать экран"),d.ready,true,"screen"){d.capture()}
                                Action(t("图片识字","Read image","Текст с фото"),d.ready,tag="image"){
                                    picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                                }
                                Action(t("即圈即搜","Circle search","Поиск по области"),d.ready){route("circle")}
                            }
                        }
                        "clipboard"->{
                            Hint(t("仅在你点击时读取纯文本，清空编辑框不会清除系统剪贴板。",
                                "Only a tap reads plain text. Clearing this editor leaves the system clipboard intact.",
                                "Текст считывается по нажатию. Очистка редактора не меняет буфер."))
                            Actions {
                                Action(t("读取剪贴板","Read clipboard","Вставить из буфера"),d.ready,true,"paste"){d.paste(view)}
                                Action(t("清空编辑框","Clear editor","Очистить поле"),can){d.edit("");d.previous=null}
                            }
                        }
                        "social"->{
                            Actions {
                                listOf(DeskOperation.Post,DeskOperation.Video,DeskOperation.Review).forEach { option ->
                                    val name=when(option) {
                                        DeskOperation.Post->t("图文","Photo","Фото")
                                        DeskOperation.Video->t("视频","Video","Видео")
                                        else->t("体验评价","Review","Отзыв")
                                    }
                                    Action(name,d.ready,mode==option,"mode-${option.name}") {
                                        mode=option;d.reviewed=false;d.editingResult=false;d.result=""
                                    }
                                }
                            }
                            if(mode==DeskOperation.Review)Hint(t("仅依据你提供的使用经历起草，不代发。",
                                "Uses your own experience. The review stays a draft.",
                                "Используется ваш личный опыт. Отзыв остаётся черновиком."))
                            if(mode!=DeskOperation.Review){
                                Actions {
                                    Action(t("选择照片或视频","Pick photo or video","Выбрать фото или видео"),d.ready,tag="media"){
                                        picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageAndVideo))
                                    }
                                    Action(t("插画创作","Illustrate","Иллюстрация"),d.ready){route("creative",d.text)}
                                }
                                Hint(t("本机提取图片或视频三帧的文字与标签。生成时只提交下方文字，草稿由你决定是否发布。",
                                    "Extract labels and text locally from a photo or three video frames. Only text goes into the draft request. You decide what to post.",
                                    "Текст и метки фото или трёх кадров извлекаются на устройстве. В модель передаётся текст. Публикуете только вы."))
                                if(d.media.isNotEmpty())Entry(t("素材线索，核对后可改","Check media notes","Проверьте описание"),d.media,d.ready,"media-notes",2,5){
                                    d.media=it.take(1800);d.editingResult=false;d.result=""
                                }
                            }
                        }
                    }
                    val label=when(tool){
                        "write"->t("主题、原文或收到的消息","Topic, draft or incoming message","Тема, текст или сообщение")
                        "ask"->if(d.sources.isEmpty())t("想了解什么？","Your question","Ваш вопрос") else t("追问或搜索新问题","Follow-up or a new search","Уточнение или новый поиск")
                        "notes"->t("正文","Note","Текст заметки")
                        "browse"->t("网页摘录或粘贴正文","Excerpt or pasted article","Фрагмент страницы")
                        "social"->if(mode==DeskOperation.Review)t("商品与亲身使用的细节","Product and firsthand experience","Товар и ваш личный опыт") else t("内容主题和已知事实","Brief and facts","Тема и факты")
                        else->t("可编辑文字","Editable text","Текст")
                    }
                    Entry(label,d.text,d.ready,"input",if(tool=="ask")2 else if(tool=="notes")6 else 4,9){d.edit(it)}
                    if(d.previous!=null)Action(t("撤销替换","Undo replace","Отменить замену"),d.ready){
                        d.edit(d.previous.orEmpty());d.previous=null
                    }
                    if(tool=="notes"){
                        Actions {
                            Action(t("保存笔记","Save note","Сохранить"),can && d.loaded && d.dirty,true,"save"){d.saveNote()}
                            Action(t("录音转录","Transcribe","Расшифровка"),d.ready){route("transcript")}
                        }
                        Hint(if(d.dirty)t("尚未保存 · 离开前请保存","Unsaved · Save before leaving","Сохраните изменения перед выходом")
                            else t("笔记在本机按账号加密保存","Notes are encrypted per account on this device","Заметки зашифрованы на этом устройстве отдельно для каждого аккаунта"))
                    }
                    if(tool=="write" || (tool=="social" && mode!=DeskOperation.Review))
                        Entry(t("语气、受众或长度（可选）","Tone, audience or length (optional)","Тон, аудитория, объём"),d.details,d.ready,"style"){
                            d.details=it.take(500);d.editingResult=false;d.result=""
                        }
                    if(tool=="social" && mode==DeskOperation.Review) {
                        Row(Modifier.fillMaxWidth().clickable(enabled=d.ready){d.reviewed=!d.reviewed},
                            verticalAlignment=Alignment.CenterVertically){
                            Checkbox(d.reviewed,null)
                            Text(t("我实际使用过，以上是我的真实体验。","I used this product and described my own experience.",
                                "Я использовал товар и описал свой опыт."),fontSize=14.sp,lineHeight=19.sp)
                        }
                    }
                    if(tool=="ask"){
                        Actions {
                            if(d.sources.isNotEmpty())Action(t("继续追问","Follow up","Уточнить"),can,true,"follow"){d.ask(true)}
                            Action(DeskOperation.Ask.label(t),can,d.sources.isEmpty(),"search"){d.ask(false)}
                            if(d.subject.isNotEmpty())Action(t("清除本轮","Clear search","Очистить"),d.ready){
                                d.edit("");d.subject="";d.sources=emptyList();d.exchanges=emptyList();d.editingResult=false;d.result=""
                            }
                        }
                    } else {
                        Operations(d,mode,can,::route)
                    }
                }
            }
            item("preview"){
                if(hasResult)Preview(d,::route)
                else if(tool=="ask" && d.sources.isNotEmpty())Hint(t("可先查看以下来源","Explore the sources below","Источники доступны ниже"))
            }
            if(tool=="ask"){
                if(d.exchanges.isNotEmpty())item("history"){
                    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        DeskHistory(d)
                    }
                }
                items(d.sources,key={"source-${it.index}"}){row->
                    Surface(Modifier.fillMaxWidth().testTag("desk-source-${row.index}").clickable(enabled=d.ready){openLink(row.url)},
                        shape=RoundedCornerShape(16.dp),color=colors.surfaceVariant.copy(alpha=.36f)){
                        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Text("[${row.index}] ${row.title}",fontWeight=FontWeight.SemiBold)
                            if(row.snippet.isNotBlank())Hint(row.snippet)
                            Text(row.url,color=colors.primary,fontSize=12.sp,lineHeight=16.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if(tool=="read" && regions.isNotEmpty()){
                item("reader-controls"){
                    Actions {
                        Action(t("全文","All text","Весь текст"),d.ready,d.focus<0){d.focus=-1;d.editingResult=false;d.result="";d.stopReading()}
                        Action(if(d.large)t("标准字号","Regular","Обычный") else t("放大字号","Larger","Крупнее")){d.large=!d.large}
                    }
                }
                itemsIndexed(regions,key={i,_->"part-$i"}){ i,paragraph->
                    val selected=d.focus==i || d.readIndex==i
                    Column(Modifier.fillMaxWidth().background(if(selected)colors.primaryContainer.copy(alpha=.42f) else colors.surface,
                        RoundedCornerShape(14.dp)).clickable(enabled=d.ready){
                        d.focus=i;d.editingResult=false;d.result="";d.read(d.text,i,false)
                    }.padding(13.dp)) {
                        Text(paragraph,fontSize=if(d.large)23.sp else 17.sp,lineHeight=if(d.large)34.sp else 26.sp)
                        if(d.focus==i) Actions {
                            Action(t("从此处读","From here","Читать отсюда"),d.ready){d.read(d.text,i)}
                            Action(t("复制","Copy","Копировать")){d.copy(paragraph)}
                            Action(t("解释","Explain","Объяснить"),d.ready){
                                d.generate(DeskOperation.Explain)
                                d.scope.launch { scroll.animateScrollToItem(0) }
                            }
                        }
                    }
                }
            }
        }
    }
    if(confirm!=null || delete)AlertDialog(onDismissRequest={confirm=null;delete=false},
        title={Text(if(delete)t("删除这篇笔记？","Delete this note?","Удалить заметку?")
            else t("放弃未保存的改动？","Discard unsaved changes?","Отменить несохранённые изменения?"))},
        text={Text(d.title.ifBlank {d.text.take(88)},maxLines=3,overflow=TextOverflow.Ellipsis)},
        confirmButton={TextButton({if(delete)d.saveNote(true) else confirm?.invoke();confirm=null;delete=false}){
            Text(if(delete)t("删除","Delete","Удалить") else t("继续","Continue","Продолжить"),color=colors.error)
        }},dismissButton={TextButton({confirm=null;delete=false}){Text(t("取消","Cancel","Отмена"))}})
}

@Composable private fun Operations(d:DeskWorkspace,mode:DeskOperation,can:Boolean,route:(String,String?)->Unit) {
    val t=d.t
    val clip=d.tool=="clipboard"
    val isLink=clip && remember(d.text){DeskRules.publicUrl(d.text)!=null}
    val extra=if(mode==DeskOperation.Review)"" else d.media+"\n"+d.details
    val focused=if(d.tool=="read" && d.focus>=0)DeskRules.paragraphs(d.text).getOrNull(d.focus) else null
    val content=focused ?: d.text
    val privateText by produceState(false,content,extra){
        val snapshot=content
        delay(180)
        value=withContext(Dispatchers.Default){DeskRules.privateText(snapshot+"\n"+extra)}
    }
    val options=when(d.tool) {
        "write"->listOf(DeskOperation.Draft,DeskOperation.Polish,DeskOperation.Reply,DeskOperation.Shorten,DeskOperation.Correct)
        "notes"->listOf(DeskOperation.Outline,DeskOperation.Summary,DeskOperation.Correct,DeskOperation.Translate,DeskOperation.Actions)
        "browse"->listOf(DeskOperation.Summary,DeskOperation.Translate,DeskOperation.Explain)
        "read"->listOf(DeskOperation.Explain,DeskOperation.Translate,DeskOperation.Summary)
        "social"->listOf(mode)
        else->remember(d.text){DeskRules.suggestions(d.text)}
    }
    if(clip && d.text.isNotBlank()) {
        Hint(t("根据当前内容推荐","Suggested for this text","Рекомендуемые действия"))
        Actions {
            if(isLink)Action(t("转到网页摘录","Read webpage","Открыть в читалке"),can,true){route("browse",d.text)}
            if(privateText)Action(t("本机脱敏","Redact locally","Скрыть личные данные"),can,true,"redact"){
                val safe=DeskRules.redact(d.text)
                if(safe==d.text)d.notice=t("请手动删去敏感内容","Remove sensitive details manually","Удалите личные данные вручную")
                else d.replace(safe)
            }
            Action(t("整理空白","Clean spacing","Пробелы"),can){d.replace(DeskRules.clean(d.text))}
            if(d.text.contains('\n'))Action(t("去重行","Unique lines","Без повторов"),can){
                d.replace(DeskRules.clean(d.text).lines().distinct().joinToString("\n"))
            }
            Action(t("复制","Copy","Копировать"),can){d.copy(d.text)}
        }
    }
    if(DeskOperation.Translate in options && (!clip || d.text.isNotBlank())) {
        Entry(t("翻译目标语言","Translate into","Язык перевода"),d.target,d.ready,"language"){
            d.target=it.take(60)
        }
        if(d.text.isNotBlank())Actions {
            listOf("中文","English","Русский").forEach {lang->
                Action(lang,d.ready && d.target!=lang){d.target=lang}
            }
        }
    }
    if(!clip || d.text.isNotBlank()){
        if(focused!=null)Hint(t("当前段落","Selected passage","Выбранный абзац")+" · "+focused.take(66))
        Hint(if(privateText)t("可能包含敏感信息，请先移除再使用模型。","Remove sensitive details before using AI.","Сначала удалите личные данные.")
        else t("以下 AI 操作会将所选文字交给当前模型。","AI actions send the selected text to your current model.",
            "Для действий ИИ выбранный текст передаётся текущей модели."))
        Actions {
            options.forEachIndexed { index,op->
                Action(op.label(t),can && !privateText && (op!=DeskOperation.Review || d.reviewed),
                    index==0 && !isLink && !privateText,"op-${op.name}"){d.generate(op)}
            }
        }
    }
    if(d.text.isNotBlank()){
        if(d.tool in listOf("read","browse"))Hint(t("朗读使用已配置的语音服务","Reading uses your configured speech service","Озвучивание выбранным голосовым сервисом"))
        Actions {
            if(d.tool in listOf("read","browse"))
                Action(t("朗读原文","Read aloud","Озвучить"),can && !privateText,tag="speak"){d.read(d.text)}
            if(d.tool!="notes")Action(t("转到笔记","Open in notes","В заметки"),can,tag="notes"){route("notes",d.text)}
            if(d.tool !in listOf("write","notes","social"))Action(t("转到写作","Edit as draft","В редактор"),can){route("write",d.text)}
            if(d.tool=="write")Action(t("社交编辑","Social editor","Для соцсетей"),can){route("social",d.text)}
            if(d.tool=="notes")Action(t("复制正文","Copy text","Копировать"),can){d.copy(d.text)}
        }
    }
}

@Composable private fun Preview(d:DeskWorkspace,route:(String,String?)->Unit) {
    val t=d.t
    val colors=MaterialTheme.colorScheme
    val export=remember(d.result,d.exchanges,d.sources) {
        DeskRules.withSources(d.result,d.exchanges.lastOrNull()?.question.orEmpty(),d.sources)
    }
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(20.dp),color=colors.primaryContainer.copy(alpha=.24f)){
        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
            if(d.tool=="ask") {
                Hint(d.exchanges.lastOrNull()?.question.orEmpty())
                SelectionContainer {Text(d.result,fontSize=16.sp,lineHeight=25.sp)}
            } else Entry(t("建议稿，可继续编辑","Editable suggestion","Редактируемый вариант"),
                d.result,d.ready,"result",3,12){d.editingResult=true;d.result=it.take(100_000)}
            Actions {
                if(d.result.isBlank())Action(t("关闭建议","Close suggestion","Закрыть")){d.editingResult=false}
                else {
                if(d.tool in listOf("write","notes","clipboard"))
                    Action(t("替换原文","Use draft","Заменить текст"),d.ready,true,"replace"){d.replace(d.result)}
                Action(t("复制","Copy","Копировать"),tag="copy"){d.copy(export)}
                if(d.tool!="notes")Action(t("转到笔记","Open in notes","В заметки"),d.ready){route("notes",export)}
                Action(t("带入对话","Chat draft","В чат"),d.ready,tag="chat"){route("chat",export)}
                Action(t("朗读","Read aloud","Озвучить"),d.ready){d.read(d.result)}
                }
            }
        }
    }
}

@Composable private fun DeskHistory(d:DeskWorkspace){
    val t=d.t
    var show by remember {mutableStateOf(false)}
    if(d.exchanges.size<2)return
    Action(t("之前的问答","Previous answers","Предыдущие ответы")+" · ${d.exchanges.size-1}"){show=!show}
    if(show)for(turn in d.exchanges.dropLast(1).asReversed()) {
        Text(turn.question,fontWeight=FontWeight.SemiBold)
        SelectionContainer {Text(turn.answer,lineHeight=23.sp)}
        HorizontalDivider()
    }
}

@Composable private fun NoteList(d:DeskWorkspace,filter:String,search:(String)->Unit,choose:(DeskNote)->Unit) {
    val t=d.t
    var page by remember(filter,d.notes){mutableIntStateOf(0)}
    val rows=remember(d.notes,filter){d.notes.filter {it.title.contains(filter,true) || it.body.contains(filter,true)}}
    Entry(t("在笔记中查找","Search notes","Поиск заметок"),filter,d.ready,"find-note"){search(it.take(120))}
    if(rows.isEmpty())Hint(t("没有匹配的笔记","No matching notes","Заметки не найдены"))
    for(note in rows.drop(page*5).take(5)) {
        Row(Modifier.fillMaxWidth().clickable(enabled=d.ready){choose(note)}.padding(vertical=8.dp),
            horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically){
            Column(Modifier.weight(1f)) {
                Text(note.title,maxLines=1,overflow=TextOverflow.Ellipsis,fontWeight=FontWeight.Medium)
                Text(note.body.take(100),color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=12.sp)
            }
            Hint(DateFormat.getDateInstance(DateFormat.SHORT).format(Date(note.updated)))
        }
    }
    if(rows.size>5)Actions {
        Action(t("上一页","Previous","Назад"),page>0){page--}
        Action(t("下一页","Next","Далее"),rows.size>(page+1)*5){page++}
    }
}
