package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.calls.CallPhase
import ai.sol.next.canvas.orbit.*
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SenseVoiceModelStatus
import android.Manifest
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean

private class SpokenCopy(private val code:String) {
    operator fun invoke(zh:String,en:String,ru:String)=when(code.substringBefore('-')) {
        "zh"->zh
        "ru"->ru
        else->en
    }
}

@Composable
private fun LanguageChip(selected:SolLanguage,enabled:Boolean,modifier:Modifier,set:(SolLanguage)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton({expanded=true},Modifier.fillMaxWidth(),enabled=enabled,contentPadding=PaddingValues(6.dp)) {
            Text(selected.nativeName+" ▾")
        }
        DropdownMenu(expanded && enabled,{expanded=false}) {
            SolLanguage.entries.forEach { lang->
                DropdownMenuItem({Text(lang.nativeName)},onClick={expanded=false;set(lang)})
            }
        }
    }
}

@Composable
internal fun SpokenTools(app:SolNextApp,tool:String,navigate:(String)->Unit) {
    val account by app.auth.account.collectAsState()
    key(account?.uid,tool) { SpokenPage(app,tool,navigate) }
}

@Composable
private fun SpokenPage(app:SolNextApp,tool:String,navigate:(String)->Unit) {
    val ui=LocalSolLanguage.current
    val t=remember(ui){SpokenCopy(ui.code)}
    val call=tool=="call"
    val slides=tool=="meeting" || tool=="travel"
    val files=tool=="meeting" || tool=="transcript" || call
    val scope=rememberCoroutineScope()
    var from by remember { mutableStateOf(ui) }
    var to by remember { mutableStateOf(if(ui==SolLanguage.EN)SolLanguage.ZH_CN else SolLanguage.EN) }
    var draft by remember { mutableStateOf("") }
    var partial by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf<Pair<String,String>?>(null) }
    var capture by remember { mutableStateOf<Job?>(null) }
    var systemMic by remember { mutableStateOf(false) }
    var localMic by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val recognizer=remember { SpokenRecognizer(app) }
    val reader=remember { SpokenReader(app) }
    val stop=remember {AtomicBoolean(false)}
    val busy=capture!=null || systemMic
    val model by SolSenseVoiceModelManager.status.collectAsState()
    var installed by remember { mutableStateOf(false) }
    LaunchedEffect(model) { installed=withContext(Dispatchers.IO){SolSenseVoiceModelManager.isReady(app)} }
    val supported=SpokenText.canUseLocalAsr(from.code)
    val local=installed && supported
    val noSpeech=t("未识别到语音，请检查语言或麦克风","No speech detected. Check language and microphone.","Речь не распознана. Проверьте язык и микрофон.")
    val failed=t("处理失败，已保留完成的内容。请检查语言包、权限或文件格式。","Processing failed. Partial results kept. Check language packs, permissions and format.","Ошибка. Готовые фрагменты сохранены. Проверьте язык, доступ и формат.")
    fun append(s:String) { if(s.isNotBlank()) draft=if(draft.isBlank())s else draft+"\n"+s }
    fun quiet() {reader.close();reading=false}
    fun stopLive() {
        stop.set(true)
        if(systemMic){recognizer.close();systemMic=false;partial=""}
        quiet()
    }
    val ctx=LocalContext.current
    DisposableEffect(ctx) {
        val lifecycle=generateSequence(ctx){(it as? ContextWrapper)?.baseContext}.filterIsInstance<LifecycleOwner>().firstOrNull()?.lifecycle
        val observer=LifecycleEventObserver { _,event->if(event==Lifecycle.Event.ON_STOP)stopLive() }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer);stopLive();capture?.cancel();recognizer.close() }
    }
    fun runCapture(label:String,block:suspend ()->Unit) {
        if(capture!=null || systemMic)return
        quiet()
        message=label
        capture=scope.launch(start=CoroutineStart.LAZY) {
            try {block()} catch(e:CancellationException){ message=t("已停止，保留完成的内容","Stopped. Partial results kept.","Остановлено. Готовые фрагменты сохранены.");throw e }
            catch(_:SpokenAudio.NoTrack){message=t("未找到可解码音轨","No decodable audio track","Нет доступной звуковой дорожки")}
            catch(_:SpokenAudio.Overrun){message=t("识别速度跟不上，请改用导入录音","Recognition fell behind. Import a recording instead.","Распознавание не успевает. Импортируйте запись.")}
            catch(_:Exception){message=failed}
            finally {capture=null;localMic=false;partial=""}
        }
        capture?.start()
    }
    fun startMic(allowSystem:Boolean=false) {
        if(app.liveVoice.state.value.active || app.calls.state.value.activeCallId!=null) {
            message=t("通话或实时语音正在使用麦克风","A call or voice session is active","Сейчас идёт звонок или голосовой сеанс");return
        }
        val prompt=t("正在听…","Listening…","Слушаю…")
        if(local) {
            stop.set(false);localMic=true
            runCapture(prompt) {
                val before=draft.length
                SpokenAudio.listen(app,from.code,stop){append(it)}
                message=if(draft.length==before)noSpeech else ""
            }
        } else {
            val offline=recognizer.localAvailable()
            if(!offline && !allowSystem){confirm=true;return}
            quiet();systemMic=true;message=prompt
            recognizer.start(from.speechLocaleTag,offline,{partial=it}) { text,code->
                partial="";systemMic=false
                if(text.isNullOrBlank()) message="$noSpeech · $code" else {append(text);message=""}
            }
        }
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if(it)startMic() else message=t("需要麦克风权限，仍可输入文字","Microphone permission denied. You can type instead.","Нет доступа к микрофону. Введите текст.")
    }
    val audioPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null && local)runCapture(t("正在本机转写…","Transcribing locally…","Локальное распознавание…")) {
            var missed=0
            val n=SpokenAudio.read(app,uri,from.code){seconds,line->
                val stamp=SpokenText.stamp(seconds)
                if(line.isBlank())missed++ else append("[$stamp] $line")
                message=t("已处理至","Processed through","Обработано до")+" $stamp"
            }
            message=SpokenText.stamp(n/16000)+" · "+t("无识别结果的分段","Unrecognized segments","Без текста")+" $missed"
        }
    }
    fun picture(load:suspend ()->Bitmap) {
        runCapture(t("正在识别图片文字…","Reading text…","Распознавание текста…")) {
            val bitmap=load()
            val text=try {withContext(Dispatchers.Default){ SpokenServices.ocr(bitmap,from.code) }} finally {bitmap.recycle()}
            append(text)
            message=if(text.isBlank())t("未读到文字，请选择清晰原图","No readable text. Select a clearer image.","Текст не найден. Выберите более чёткое фото.") else ""
        }
    }
    val photoPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){ uri->
        if(uri!=null)picture { SpokenServices.picture(app,uri) }
    }
    val camera=rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()){bitmap->
        if(bitmap!=null)picture {bitmap}
    }
    var translateLive by remember {mutableStateOf(!files)}
    var request by remember {mutableIntStateOf(0)}
    var download by remember {mutableStateOf(false)}
    var translation by remember {mutableStateOf("")}
    var translationStatus by remember {mutableStateOf("")}
    var needsPack by remember {mutableStateOf(false)}
    var translating by remember {mutableStateOf(false)}
    val id=SpokenText.translationKey(draft,from.code,to.code)
    var translatedFor by remember { mutableStateOf<Triple<String,String,String>?>(null) }
    val result=translation.takeIf{translatedFor==id}.orEmpty()
    var requestedFor by remember {mutableStateOf<Triple<String,String,String>?>(null)}
    LaunchedEffect(id,translateLive,request) {
        translationStatus="";needsPack=false;translating=false
        val explicit=requestedFor==id
        requestedFor=null
        val prepare=download && explicit
        download=false
        if(draft.isBlank() || (!translateLive && !explicit))return@LaunchedEffect
        val a=SpokenServices.translationCode(id.second)
        val b=SpokenServices.translationCode(id.third)
        if(a==null || b==null || a==b) {
            translationStatus=t("请选择两种不同且受支持的语言","Choose two different supported languages.","Выберите два разных поддерживаемых языка.");return@LaunchedEffect
        }
        if(!explicit)delay(380)
        translating=true
        try {
            val value=SpokenServices.translate(id.first,id.second,id.third,prepare)
            ensureActive();translatedFor=id;translation=value
        } catch(e:CancellationException){throw e}
        catch(_:SpokenServices.NoTranslationModel){needsPack=true}
        catch(_:Exception){translationStatus=t("翻译失败，请检查语言包和可用空间","Translation failed. Check packs and free space.","Ошибка перевода. Проверьте языковые пакеты и память.")}
        finally {translating=false}
    }
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text(t("使用系统语音识别？","Use system recognition?","Системное распознавание?"))},
        text={Text(t("本机识别暂不可用。系统服务可能联网传输本次语音。","Offline recognition unavailable. The system service may send this speech online.","Локальное распознавание недоступно. Сервис может передать речь через интернет."))},
        confirmButton={TextButton({confirm=false;startMic(true)}){Text(t("仅本次","Once","Один раз"))}},
        dismissButton={TextButton({confirm=false}){Text(t("取消","Cancel","Отмена"))}})
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal=18.dp,vertical=14.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            LanguageChip(from,!busy,Modifier.weight(1f)){from=it}
            TextButton({val prev=to;to=from;from=prev},enabled=!busy){Text("⇄")}
            LanguageChip(to,!busy,Modifier.weight(1f)){to=it}
        }
        if(call)CallControls(app,t,navigate,busy){text->append(text);translateLive=true}
        WorkPanel(toned=true) {
            if(!call) {
                Text(if(local)t("本机持续听写","Continuous offline dictation","Непрерывная диктовка")
                    else t("系统单句听写","System dictation · one phrase","Системная диктовка · одна фраза"))
            }
            WorkActions {
                if(!call && !busy)Button({
                    if(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)startMic()
                    else permission.launch(Manifest.permission.RECORD_AUDIO)
                }){Text(t("开始听写","Dictate","Начать диктовку"))}
                if(busy)Button({
                    when {localMic->stop.set(true);systemMic->recognizer.stop();else->capture?.cancel()}
                }){Text(t("停止","Stop","Остановить"))}
                if(files)OutlinedButton({runCatching {audioPicker.launch(arrayOf("audio/*","video/*"))}.onFailure {message=failed}},enabled=!busy && local){
                    Text(t("导入音视频","Import audio / video","Импорт записи"))}
                if(slides)OutlinedButton({runCatching{photoPicker.launch(arrayOf("image/*"))}.onFailure{message=failed}},enabled=!busy){
                    Text(if(tool=="meeting")t("演示文稿截图","Slide image","Снимок слайда") else t("图片取词","Read image","Фото"))}
                if(slides)OutlinedButton({runCatching{camera.launch(null)}.onFailure{message=t("系统相机不可用","Camera unavailable","Камера недоступна")}},enabled=!busy){
                    Text(t("拍照取词","Scan with camera","Камера"))}
            }
            if(!supported && files)Text(t("音视频导入支持中文、英文、日文和韩文。","File transcription supports Chinese, English, Japanese and Korean.","Для записи выберите китайский, английский, японский или корейский."))
            if(!installed && supported) {
                val info=model
                if(info is SenseVoiceModelStatus.DOWNLOADING)Text("SenseVoice · "+info.downloadedMb.toInt()+" MB / "+info.totalMb.toInt()+" MB")
                else TextButton({runCapture(t("下载中…","Downloading…","Загрузка…")){
                    installed=SolSenseVoiceModelManager.downloadModel(app);message=if(installed)"" else failed
                }},enabled=!busy){Text(t("下载离线听写包 · 约 239 MB","Download offline dictation · ~239 MB","Скачать диктовку · ~239 МБ"))}
            }
            if(message.isNotBlank())Text(message)
            if(partial.isNotBlank())Text(partial,color=MaterialTheme.colorScheme.primary)
        }
        OutlinedTextField(draft,{draft=it},Modifier.fillMaxWidth(),minLines=4,maxLines=10,readOnly=busy,
            label={Text(t("原文 · 可校对","Review original","Исходный текст"))})
        WorkActions {
            Button({requestedFor=id;download=needsPack;request++},enabled=draft.isNotBlank() && !translating){
                Text(if(needsPack)t("下载语言包并翻译","Download packs & translate","Скачать пакет и перевести") else t("翻译","Translate","Перевести"))}
            FilterChip(translateLive,{translateLive=!translateLive},{Text(t("自动翻译","Auto-translate","Автоперевод"))})
        }
        if(translating)LinearProgressIndicator(Modifier.fillMaxWidth())
        if(translationStatus.isNotEmpty())Text(translationStatus)
        if(result.isNotEmpty())WorkPanel {
            SelectionContainer {Text(result,style=MaterialTheme.typography.titleMedium)}
        }
        WorkActions {
            if(draft.isNotBlank())OutlinedButton({
                if(reading)quiet() else {
                    reading=true
                    reader.speak(result.ifBlank{draft},(if(result.isBlank())from else to).toSpeechLocale()){
                        reading=false
                        if(!it)message=t("系统缺少可用的离线语音","Offline voice unavailable","Нет локального голоса")
                    }
                }
            },enabled=!busy){Text(if(reading)t("停止朗读","Stop reading","Остановить чтение") else if(result.isBlank())t("朗读原文","Read original","Читать оригинал") else t("朗读译文","Read translation","Читать перевод"))}
            if(files && draft.isNotBlank())OutlinedButton({
                val input=draft
                runCapture(t("正在提取要点…","Extracting…","Обработка…")){
                    val r=withContext(Dispatchers.Default){SpokenText.recap(input)}
                    summary=input to listOf(t("原文摘要","Extractive summary","Выдержки") to r.summary,
                        t("涉及决定","Decision mentions","Решения") to r.decisions,t("可能的待办","Possible actions","Возможные задачи") to r.actions)
                        .filter{it.second.isNotEmpty()}.joinToString("\n\n"){it.first+"\n"+it.second.joinToString("\n")}
                    message=""
                }
            },enabled=!busy){Text(t("提取摘要","Summarize","Выделить главное"))}
        }
        val recap=summary?.takeIf{it.first==draft}?.second.orEmpty()
        if(recap.isNotEmpty())WorkPanel {SelectionContainer {Text(recap)}}
        WorkActions {
            if(draft.isNotBlank())Button({
                val note=listOf(recap,draft,result).filter{it.isNotBlank()}.joinToString("\n\n")
                if(note.length>100000)message=t("内容超过十万字符，请分段转交","Over 100,000 characters. Transfer in parts.","Более 100 000 знаков. Переносите частями.")
                else {AssistBridge.put(note);navigate("notes")}
            },enabled=!busy){Text(t("送到笔记","To notes","В заметки"))}
            if(tool=="travel")TextButton({navigate("circle")},enabled=!busy){Text(t("圈搜","Circle search","Поиск по фото"))}
            if(tool=="speech" || tool=="travel")TextButton({navigate("voice")},enabled=!busy){Text(t("实时语音","Live voice","Голосовой чат"))}
        }
        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun CallControls(app:SolNextApp,t:SpokenCopy,navigate:(String)->Unit,busy:Boolean,append:(String)->Unit) {
    val state by app.calls.state.collectAsState()
    val id=state.activeCallId
    val lines=state.liveTranscript.filter{it.role=="caller" && it.text.isNotBlank()}
    var answer by remember(id){mutableStateOf("")}
    var follow by remember(id){mutableStateOf(false)}
    var consumed by remember(id){mutableStateOf(emptyList<ai.sol.next.calls.CallTranscriptLine>())}
    LaunchedEffect(lines,follow,busy) {
        if(follow && !busy && id!=null && lines.isNotEmpty()) {
            val overlap=(minOf(consumed.size,lines.size) downTo 0).first {consumed.takeLast(it)==lines.take(it)}
            val text=lines.drop(overlap).joinToString("\n"){it.text}
            if(text.isNotBlank())append(text)
            consumed=lines
        }
    }
    WorkPanel {
        Text(when {
            !state.phonePermissionsGranted || !state.telecomReady->t("请在 AI 电话配置权限和接听服务","Set up permissions and call handling in AI phone.","Настройте доступ и приём в разделе звонков.")
            id==null->t("当前没有通话","No current call","Сейчас нет звонка")
            lines.isNotEmpty()->t("已收到对方转写","Caller transcript available","Есть речь собеседника")
            !state.audioProbe.ready->t("未确认通话音轨可用，可导入已有录音。","Call audio unconfirmed. You can import a recording.","Аудиоканал не подтверждён. Можно импортировать запись.")
            else->t("尚未收到对方转写","No caller transcript yet","Пока нет речи собеседника")
        })
        WorkActions {
            if(id!=null && state.phase==CallPhase.RINGING)Button({answer=app.calls.answerIncomingCall(id)}){Text(t("接听","Answer","Ответить"))}
            if(id!=null)FilterChip(follow,{follow=!follow},{Text(t("跟随对方转写","Follow caller transcript","Перевод собеседника"))})
            OutlinedButton({navigate("calls")},enabled=!busy){Text(t("AI 电话","AI phone","ИИ-звонки"))}
            TextButton({app.calls.refreshReadiness(probeShellAudio=true)}){Text(t("检测音轨","Check audio","Проверка звука"))}
        }
        if(answer.isNotBlank())Text(answer)
    }
}
