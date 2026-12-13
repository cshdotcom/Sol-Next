package ai.sol.next.assist

import ai.sol.next.canvas.orbit.*
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

@Composable internal fun CreativeClean(t:CreativeSession) {
    val dir=remember {File(t.app.cacheDir,"clean_"+UUID.randomUUID())}
    var source by remember {mutableStateOf<Uri?>(null)}
    var name by remember {mutableStateOf("")}
    var strength by remember {mutableFloatStateOf(.85f)}
    var result by remember {mutableStateOf<CreativeAudioResult?>(null)}
    var active by remember {mutableStateOf<MediaPlayer?>(null)}
    var listening by remember {mutableStateOf("")}
    var position by remember {mutableIntStateOf(0)}
    var duration by remember {mutableIntStateOf(0)}
    var waveSaved by remember {mutableStateOf(false)}
    var videoSaved by remember {mutableStateOf(false)}
    fun clearPlayer() {
        val p=active
        active=null;listening="";duration=0;position=0
        runCatching {p?.release()}
    }
    fun reset() {
        clearPlayer()
        result?.wave?.delete();result=null;waveSaved=false;videoSaved=false
        t.clear()
    }
    DisposableEffect(Unit){onDispose {
        clearPlayer()
        dir.listFiles()?.forEach {it.delete()};dir.delete()
    }}
    LaunchedEffect(Unit) {
        t.app.session.appInForeground.collect { visible->if(!visible)clearPlayer() }
    }
    LaunchedEffect(active,duration) {
        val p=active ?: return@LaunchedEffect
        if(duration>0)while(isActive && p===active) {
            position=runCatching {p.currentPosition}.getOrDefault(0)
            delay(300)
        }
    }
    fun play(uri:Uri,clean:CreativeAudioResult?) {
        val key=if(clean!=null)"clean" else "raw"
        if(listening==key){clearPlayer();return}
        clearPlayer()
        val error=t("无法播放此格式，可尝试其他音频。","This format cannot be played. Try another audio file.",
            "Не удалось воспроизвести. Попробуйте другой файл.")
        try {
            val player=MediaPlayer()
            active=player;listening=key
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            player.setOnErrorListener {mp,_,_->if(mp===active){clearPlayer();t.notice=error};true}
            player.setOnCompletionListener {if(it===active)clearPlayer()}
            player.setOnPreparedListener {mp->
                if(mp===active && t.current()) {
                    try {duration=mp.duration;mp.start()}catch(_:Exception){clearPlayer();t.notice=error}
                }
            }
            if(clean==null)player.setDataSource(t.app,uri) else player.setDataSource(clean.wave.absolutePath)
            player.prepareAsync()
        } catch(_:Exception){clearPlayer();t.notice=error}
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        if(uri!=null && !t.busy && t.current()) {
            reset()
            source=uri;name=""
            t.scope.launch {
                val display=withContext(Dispatchers.IO) {
                    runCatching {t.app.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                        if(it.moveToFirst())it.getString(0).orEmpty().take(180) else ""
                    }}.getOrNull().orEmpty()
                }
                if(source==uri && t.current())name=display
            }
        }
    }
    WorkPanel(toned=true) {
        Text(t("用本机人声滤波降低风声、低频嗡声和停顿处的底噪。不会把音乐或重叠人声单独分离。",
            "Reduce rumble, wind and noise between phrases on this device. This does not separate music or overlapping voices.",
            "На устройстве уменьшается гул, шум ветра и фоновый шум в паузах. Музыка и голоса отдельно не разделяются."))
        Button(onClick={clearPlayer();picker.launch(arrayOf("audio/*","video/*"))},enabled=!t.busy,
            modifier=Modifier.testTag("creative-pick-audio")){Text(t("导入音频或视频","Choose audio or video","Выбрать аудио или видео"))}
        Text(t("处理第一条音轨，最长 15 分钟、解码后 120 MiB，支持单声道和双声道。原文件不变。",
            "First mono or stereo track, up to 15 minutes and 120 MiB decoded. The original is preserved.",
            "Первая моно- или стереодорожка, до 15 минут и 120 МиБ после декодирования. Оригинал не меняется."),
            style=MaterialTheme.typography.bodySmall)
    }
    val uri=source ?: return
    WorkSection(name.ifBlank {t("所选媒体","Selected media","Выбранный файл")})
    WorkPanel {
        Text(t("降噪混合强度","Noise reduction mix","Доля шумоподавления")+"  ${(strength*100).roundToInt()}%")
        Slider(value=strength,onValueChange={if(it!=strength){if(result!=null)reset();strength=it}},
            valueRange=.25f..1f,enabled=!t.busy)
        WorkActions {
            OutlinedButton(onClick={play(uri,null)},enabled=!t.busy){
                Text(if(listening=="raw")t("停止原声","Stop original","Стоп") else t("试听原声","Original","Оригинал"))
            }
            Button(enabled=!t.busy,onClick={
                reset()
                t.run(t("无法处理。请确认文件有音轨、格式和时长受支持，并留足存储空间。",
                    "Check for an audio track, a supported format, duration and enough free storage.",
                    "Проверьте наличие аудио, формат, длительность и свободное место.")) {
                    val clean=withContext(Dispatchers.IO) {
                        check(dir.isDirectory || dir.mkdirs())
                        checkNotNull(withTimeoutOrNull(240000L){CreativeAudioCodec.decode(t.app,uri,dir,strength)})
                    }
                    t.ready();result=clean
                }
            },modifier=Modifier.testTag("creative-clean")){Text(t("开始降噪","Clean audio","Уменьшить шум"))}
        }
        if(listening.isNotBlank() && duration>0) {
            LinearProgressIndicator(progress={position.toFloat()/duration},modifier=Modifier.fillMaxWidth())
            Text("${position/1000} / ${duration/1000} s",style=MaterialTheme.typography.labelSmall)
        }
    }
    val clean=result ?: return
    WorkSection(t("对比与导出","Compare and export","Сравнение и экспорт"))
    WorkPanel {
        Text("PCM 16-bit  ·  ${clean.rate} Hz  ·  ${clean.channels} ch  ·  ${clean.millis/1000.0} s")
        OutlinedButton(enabled=!t.busy,onClick={play(uri,clean)}){
            Text(if(listening=="clean")t("停止试听","Stop","Стоп") else t("试听降噪版","Play cleaned audio","Прослушать результат"))
        }
        fun save(video:Boolean) {
            clearPlayer()
            t.run(if(video)t("视频封装未成功，可单独保存 WAV 音轨。","MP4 export failed. You can still save WAV.",
                "Не удалось записать MP4. Можно сохранить WAV отдельно.") else t("保存失败，请检查可用空间。","Check free storage.","Проверьте свободное место.")) {
                val entry=withContext(Dispatchers.IO) {
                    val file=if(video)checkNotNull(withTimeoutOrNull(240000L){CreativeAudioCodec.video(t.app,uri,clean,dir)}) else clean.wave
                    try {
                        t.ready();ensureActive()
                        val entry=t.app.fileAssistant.importExistingFile(file,if(video)"videos" else "docs",
                            caption=t("本机音轨降噪","Local audio cleanup","Локальное шумоподавление"),autoSaveToGallery=false)
                        checkNotNull(entry).also {check(it.sizeBytes==file.length() && it.sizeBytes>44)}
                    } finally {if(video)file.delete()}
                }
                t.saved(entry)
                if(video)videoSaved=true else waveSaved=true
            }
        }
        Button(enabled=!t.busy && !waveSaved,onClick={save(false)}){Text(t("保存 WAV 音轨","Save WAV audio","Сохранить WAV"))}
        if(clean.video) {
            if(clean.videoCompatible) {
                OutlinedButton(enabled=!t.busy && !videoSaved,onClick={save(true)}) {
                    Text(t("保留画面并保存 MP4","Save MP4 with video","Сохранить MP4 с видео"))
                }
                Text(t("仅复制首条兼容视频轨，使用降噪后的 AAC 音轨，不含字幕及其他音轨。",
                    "Copies the first compatible video stream with cleaned AAC. Other tracks and subtitles are omitted.",
                    "Первая совместимая видеодорожка и очищенная AAC, без субтитров и других дорожек."),style=MaterialTheme.typography.bodySmall)
            } else Text(t("音频时间线不连续，请单独导出 WAV。","Audio timing is discontinuous. Save WAV instead.","Разрывы временной шкалы. Сохраните WAV отдельно."))
        }
    }
}
