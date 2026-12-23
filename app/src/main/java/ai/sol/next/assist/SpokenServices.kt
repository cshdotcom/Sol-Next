/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.vision.SolVisionEngine
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.*
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal object SpokenServices {
    class NoTranslationModel:Exception()
    fun translationCode(code:String) = TranslateLanguage.fromLanguageTag(when(code) {
        "nb" -> "no"; "tl" -> "tl"; else -> code.substringBefore('-')
    })

    suspend fun translate(text:String,source:String,target:String,prepare:Boolean=false):String=withContext(Dispatchers.IO) {
        val from=translationCode(source) ?: throw NoTranslationModel()
        val to=translationCode(target) ?: throw NoTranslationModel()
        if(from==to)return@withContext text
        val translator=Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
        try {
            if(prepare) {
                Tasks.await(translator.downloadModelIfNeeded(DownloadConditions.Builder().build()))
            } else {
                val models=RemoteModelManager.getInstance()
                for(code in listOf(from,to).filterNot {it=="en"}) {
                    if(!Tasks.await(models.isModelDownloaded(TranslateRemoteModel.Builder(code).build())))throw NoTranslationModel()
                }
            }
            val output=StringBuilder()
            for(chunk in SpokenText.chunks(text)){
                ensureActive()
                if(chunk.isBlank())output.append(chunk)
                else {
                    val translated=Tasks.await(translator.translate(chunk))
                    check(translated.isNotBlank())
                    if(output.isNotEmpty() && !output.last().isWhitespace())output.append('\n')
                    output.append(translated)
                }
            }
            output.toString()
        } finally { translator.close() }
    }

    suspend fun picture(app:SolNextApp,uri:Uri):Bitmap=withContext(Dispatchers.IO) {
        require(uri.scheme=="content")
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(app.contentResolver,uri)) { decoder,info,_->
            decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
            val w=info.size.width;val h=info.size.height
            val ratio=minOf(1.0,1800.0/maxOf(w,h))
            decoder.setTargetSize((w*ratio).roundToInt().coerceAtLeast(1),(h*ratio).roundToInt().coerceAtLeast(1))
        }
    }
    suspend fun ocr(bitmap:Bitmap,language:String):String {
        val boxes=SolVisionEngine.analyzeOcrBoxes(bitmap,maxSide=1664,highRecall=true,
            enableCjkExtraScripts=language in setOf("ja","ko")).first
        return boxes.sortedWith(compareBy({it.topNorm/12},{it.leftNorm})).map {it.text.trim()}.filter {it.isNotEmpty()}.joinToString("\n")
    }
}

/** One user-initiated system recognition. No repeated automatic listening or audio retention. */
internal class SpokenRecognizer(private val app:SolNextApp) {
    private var recognizer:SpeechRecognizer?=null
    private var seq=0
    fun localAvailable()=Build.VERSION.SDK_INT>=31 && runCatching {
        SpeechRecognizer.isOnDeviceRecognitionAvailable(app)
    }.getOrDefault(false)

    /**
     * Resolves an actually enabled Android [RecognitionService] component.
     * On China-ROM Samsung/Xiaomi/Huawei/OPPO/vivo phones, `SpeechRecognizer.isRecognitionAvailable`
     * can return true even when `voice_recognition_service` is empty or the only listed service
     * is disabled — which would otherwise fail in a loop with `no selected voice recognition service`.
     */
    fun resolveEnabledSystemService(): ComponentName? = runCatching {
        val pm = app.packageManager
        fun isServiceEnabled(cn: ComponentName): Boolean {
            val info = runCatching { pm.getServiceInfo(cn, 0) }.getOrNull() ?: return false
            val state = runCatching { pm.getComponentEnabledSetting(cn) }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            val compEnabled = when (state) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED,
                -> false
                else -> info.enabled
            }
            return compEnabled && info.applicationInfo.enabled
        }
        val selected = runCatching {
            Settings.Secure.getString(app.contentResolver, "voice_recognition_service")
        }.getOrNull().orEmpty().trim()
        if (selected.isNotEmpty()) {
            val cn = ComponentName.unflattenFromString(selected)
            if (cn != null && isServiceEnabled(cn)) return@runCatching cn
        }
        val services = pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0).orEmpty()
        for (ri in services) {
            val si = ri.serviceInfo ?: continue
            val cn = ComponentName(si.packageName, si.name)
            if (isServiceEnabled(cn)) return@runCatching cn
        }
        null
    }.getOrNull()

    fun hasUsableSystemService(): Boolean = localAvailable() || resolveEnabledSystemService() != null

    fun start(tag:String,offline:Boolean,onPartial:(String)->Unit,onResult:(String?,Int)->Unit) =
        start(tag,offline,onPartial,onResult,{},{})
    fun start(
        tag:String,
        offline:Boolean,
        onPartial:(String)->Unit,
        onResult:(String?,Int)->Unit,
        onSpeech:()->Unit,
        onRms:(Float)->Unit = {},
    ) {
        close()
        val token=seq
        fun finish(text:String?,err:Int) {
            if(seq!=token)return
            close()
            onResult(text,err)
        }
        try {
            val r=when {
                offline && Build.VERSION.SDK_INT>=31 -> SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
                else -> {
                    val explicit = resolveEnabledSystemService()
                    val selected = runCatching {
                        Settings.Secure.getString(app.contentResolver, "voice_recognition_service")
                    }.getOrNull().orEmpty().trim()
                    when {
                        selected.isNotEmpty() -> SpeechRecognizer.createSpeechRecognizer(app)
                        explicit != null -> SpeechRecognizer.createSpeechRecognizer(app, explicit)
                        else -> return finish(null, SpeechRecognizer.ERROR_CLIENT)
                    }
                }
            }
            recognizer=r
            r.setRecognitionListener(object:RecognitionListener {
                override fun onReadyForSpeech(params:Bundle?) {}
                override fun onBeginningOfSpeech() { if(seq==token)onSpeech() }
                override fun onRmsChanged(rmsdB:Float) { if(seq==token)onRms(rmsdB) }
                override fun onBufferReceived(buffer:ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error:Int)=finish(null,error)
                override fun onResults(results:Bundle?)=finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull(),0)
                override fun onPartialResults(partialResults:Bundle?) {
                    val t=partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if(seq==token && !t.isNullOrBlank())onPartial(t)
                }
                override fun onEvent(eventType:Int,params:Bundle?) {}
            })
            r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE,tag)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS,true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,offline))
        }catch(_:Exception){finish(null,SpeechRecognizer.ERROR_CLIENT)}
    }
    fun stop(){runCatching { recognizer?.stopListening() }}
    fun close() {
        seq++
        val r=recognizer;recognizer=null
        runCatching { r?.cancel() };runCatching {r?.destroy()}
    }
}

internal class SpokenReader(private val app:SolNextApp) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    @Volatile private var closed = false
    private var generation = 0L
    private var configuredLangKey = ""
    private var activeTicket = -1L
    private var activeLastId = ""
    private var activeCompleted: ((Boolean) -> Unit)? = null
    private var pendingSpeak: Triple<String, Locale, (Boolean) -> Unit>? = null

    /** Pre-warms Android TTS service & voice selection once so live replies start in <15ms (no 700ms cold-bind). */
    fun warmUp(locale: Locale = Locale.getDefault()) {
        main.post {
            if (closed) return@post
            ensureEngine(locale)
        }
    }

    /** Stops current utterance immediately without tearing down the warm TextToSpeech Binder engine. */
    fun stop() {
        main.post {
            generation++
            pendingSpeak = null
            activeCompleted = null
            activeTicket = -1L
            activeLastId = ""
            runCatching { tts?.stop() }
        }
    }

    fun close() {
        closed = true
        main.post {
            generation++
            pendingSpeak = null
            activeCompleted = null
            activeTicket = -1L
            activeLastId = ""
            ready = false
            configuredLangKey = ""
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
        }
    }

    private fun ensureEngine(preferredLocale: Locale) {
        if (tts != null || closed) return
        runCatching {
            tts = TextToSpeech(app) { status ->
                main.post {
                    val client = tts
                    if (closed || status != TextToSpeech.SUCCESS || client == null) {
                        ready = false
                        val pending = pendingSpeak
                        pendingSpeak = null
                        pending?.third?.invoke(false)
                        return@post
                    }
                    ready = true
                    client.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onDone(id: String?) {
                            main.post {
                                if (id != null && id == activeLastId && activeTicket == generation) {
                                    val cb = activeCompleted
                                    activeCompleted = null
                                    activeLastId = ""
                                    cb?.invoke(true)
                                }
                            }
                        }
                        override fun onStart(id: String?) {}
                        @Deprecated("platform callback")
                        override fun onError(id: String?) {
                            main.post {
                                if (activeTicket == generation) {
                                    val cb = activeCompleted
                                    activeCompleted = null
                                    activeLastId = ""
                                    cb?.invoke(false)
                                }
                            }
                        }
                        override fun onError(id: String?, code: Int) {
                            main.post {
                                if (activeTicket == generation) {
                                    val cb = activeCompleted
                                    activeCompleted = null
                                    activeLastId = ""
                                    cb?.invoke(false)
                                }
                            }
                        }
                    })
                    selectVoiceIfNeeded(client, preferredLocale)
                    val queued = pendingSpeak
                    pendingSpeak = null
                    if (queued != null && !closed) {
                        speakInternal(client, queued.first, queued.second, queued.third)
                    }
                }
            }
        }.onFailure {
            val pending = pendingSpeak
            pendingSpeak = null
            pending?.third?.invoke(false)
        }
    }

    private fun selectVoiceIfNeeded(client: TextToSpeech, locale: Locale) {
        val key = "${locale.language}_${locale.country}"
        if (configuredLangKey == key) return
        val voice = runCatching {
            client.voices?.asSequence()?.filter {
                !it.isNetworkConnectionRequired && it.locale.language == locale.language &&
                    "notInstalled" !in it.features.orEmpty()
            }?.maxByOrNull { it.quality + if (it.locale.country == locale.country) 1000 else 0 }
        }.getOrNull()
        val ok = if (voice != null) {
            client.setVoice(voice) == TextToSpeech.SUCCESS
        } else {
            val res = client.setLanguage(locale)
            res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
        }
        if (ok) configuredLangKey = key
    }

    private fun speakInternal(client: TextToSpeech, text: String, locale: Locale, completed: (Boolean) -> Unit) {
        val ticket = ++generation
        activeTicket = ticket
        activeCompleted = completed
        runCatching {
            selectVoiceIfNeeded(client, locale)
            val chunks = SpokenText.chunks(text, TextToSpeech.getMaxSpeechInputLength().coerceAtMost(2800))
            if (chunks.isEmpty()) {
                activeCompleted = null
                completed(true)
                return
            }
            activeLastId = "$ticket-${chunks.lastIndex}"
            chunks.forEachIndexed { i, part ->
                val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                check(client.speak(part, mode, null, "$ticket-$i") == TextToSpeech.SUCCESS)
            }
        }.onFailure {
            if (activeTicket == ticket) {
                activeCompleted = null
                activeLastId = ""
                completed(false)
            }
        }
    }

    fun speak(text: String, locale: Locale, completed: (Boolean) -> Unit) {
        main.post {
            if (closed) {
                completed(false)
                return@post
            }
            val client = tts
            if (client != null && ready) {
                speakInternal(client, text, locale, completed)
            } else {
                pendingSpeak?.third?.invoke(false)
                pendingSpeak = Triple(text, locale, completed)
                ensureEngine(locale)
            }
        }
    }
}
