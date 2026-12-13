/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.assist

import ai.sol.next.SolNextApp
import ai.sol.next.vision.SolVisionEngine
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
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
    fun start(tag:String,offline:Boolean,onPartial:(String)->Unit,onResult:(String?,Int)->Unit) {
        close()
        val token=seq
        fun finish(text:String?,err:Int) {
            if(seq!=token)return
            close()
            onResult(text,err)
        }
        try {
            val r=if(offline && Build.VERSION.SDK_INT>=31) SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
                else SpeechRecognizer.createSpeechRecognizer(app)
            recognizer=r
            r.setRecognitionListener(object:RecognitionListener {
                override fun onReadyForSpeech(params:Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB:Float) {}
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
    private var tts:TextToSpeech?=null
    private var generation=0L
    fun close() {
        generation++
        runCatching { tts?.stop() };runCatching { tts?.shutdown() };tts=null
    }
    fun speak(text:String,locale:Locale,completed:(Boolean)->Unit) {
        close()
        val ticket=generation
        val main=android.os.Handler(android.os.Looper.getMainLooper())
        fun finish(ok:Boolean) { main.post { if(ticket==generation) { close();completed(ok) } } }
        try {
            tts=TextToSpeech(app) { status->
                main.post {
                    if(ticket!=generation)return@post
                    val client=tts
                    if(status!=TextToSpeech.SUCCESS || client==null) {finish(false);return@post}
                    runCatching {
                        val voice=client.voices?.asSequence()?.filter {
                            !it.isNetworkConnectionRequired && it.locale.language==locale.language &&
                                "notInstalled" !in it.features.orEmpty()
                        }?.maxByOrNull {it.quality + if(it.locale.country==locale.country)1000 else 0}
                        check(voice!=null && client.setVoice(voice)==TextToSpeech.SUCCESS)
                        val chunks=SpokenText.chunks(text,TextToSpeech.getMaxSpeechInputLength().coerceAtMost(2800))
                        val last="${ticket}-${chunks.lastIndex}"
                        client.setOnUtteranceProgressListener(object:UtteranceProgressListener(){
                            override fun onDone(id:String?) {if(id==last)finish(true)}
                            override fun onStart(id:String?) {}
                            @Deprecated("platform callback")
                            override fun onError(id:String?) {finish(false)}
                            override fun onError(id:String?,code:Int) {finish(false)}
                        })
                        chunks.forEachIndexed { i,part->
                            check(client.speak(part,TextToSpeech.QUEUE_ADD,null,"$ticket-$i")==TextToSpeech.SUCCESS)
                        }
                    }.onFailure {finish(false)}
                }
            }
        } catch(_:Exception){finish(false)}
    }
}
