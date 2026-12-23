// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.solTr
import android.app.Activity
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Only preview text, never upload a URI, binary or persistent permission.
internal suspend fun dotReadAttachment(app:SolNextApp,uri:Uri,photo:Boolean):String=withContext(Dispatchers.IO) {
    require(uri.scheme=="content" && !uri.authority.isNullOrEmpty())
    val max=if(photo) 8 * 1024 * 1024 else 16_384
    val bytes=checkNotNull(app.contentResolver.openInputStream(uri)).use { input->
        val out=java.io.ByteArrayOutputStream()
        val buf=ByteArray(8192)
        while(true) {
            val n=input.read(buf)
            if(n<0)break
            require(n>0 && out.size()+n<=max)
            out.write(buf,0,n)
        }
        out.toByteArray()
    }
    if(!photo)return@withContext DotThread.text(bytes)
    val bmp=ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder,info,_->
        val w=info.size.width
        val h=info.size.height
        require(w>0 && h>0 && w.toLong()*h<=80_000_000L && !info.isAnimated)
        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
        val scale=(maxOf(w,h)/1536.0).coerceAtLeast(1.0)
        decoder.setTargetSize((w/scale).toInt().coerceAtLeast(1),(h/scale).toInt().coerceAtLeast(1))
    }
    try { runBitmapOcr(bmp).trim().also { require(it.isNotBlank() && it.length<=16_384) } }
    finally { bmp.recycle() }
}

@Composable
internal fun DotInputActions(
    app:SolNextApp, current:()->Boolean, append:(String)->Unit, error:(String?)->Unit,
    content:@Composable (busy:Boolean, text:()->Unit,photo:()->Unit,voice:()->Unit)->Unit,
) {
    val photoError = solTr("未能提取文字，请选用 8 MB 以内、文字清晰的静态图片。","Choose a still image with clear text under 8 MB.")
    val textError = solTr("请选择 16 KB 以内的 UTF-8 文本文件。","Choose a UTF-8 text file under 16 KB.")
    val speechError = solTr("没听清，请重试。","Please try dictating again.")
    val serviceError = solTr("手机没有可用的系统服务，请改用文字。","This system feature is unavailable. You can type instead.")
    val speechPrompt = solTr("只填入草稿，核对后发送","Review the draft before sending")
    var busy by remember{mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val owner=rememberUpdatedState(current)
    val put=rememberUpdatedState(append)
    val failure=rememberUpdatedState(error)
    fun accept(uri:Uri?,isPhoto:Boolean) {
        if(uri==null || !owner.value() || busy) return
        busy=true
        failure.value(null)
        scope.launch {
            try {
                val text=dotReadAttachment(app,uri,isPhoto)
                if(owner.value()) put.value(text)
            } catch(e:CancellationException) { throw e }
              catch(_:Exception) {
                if(owner.value()) failure.value(if(isPhoto)
                    photoError
                    else textError)
            } finally {busy=false}
        }
    }
    val doc=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){ accept(it,false) }
    val image=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){ accept(it,true) }
    val talk=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){result->
        if(result.resultCode==Activity.RESULT_OK && owner.value()){
            val message=runCatching {result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()}.getOrNull()
            if(!message.isNullOrEmpty())put.value(message)
            else failure.value(speechError)
        }
    }
    fun safe(what:()->Unit) {
        if (busy || !owner.value())return
        try { what() } catch(_:Exception) {
            failure.value(serviceError)
        }
    }
    content(busy,{safe {doc.launch(arrayOf("text/*","application/json"))}},
        {safe {image.launch(arrayOf("image/*"))}},
        {safe {talk.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT,speechPrompt))}})
}

@Composable
internal fun rememberDotExport(app:SolNextApp,current:()->Boolean): @Composable (DotItem, String, Boolean) -> Unit {
    // Keep the launcher registered while the document picker stops the Activity and the
    // secure dialog hides its contents. Never restore transcript bytes across logins.
    var selected by remember { mutableStateOf<String?>(null) }
    val scope=rememberCoroutineScope()
    val alive by rememberUpdatedState(current)
    var pending by remember{ mutableStateOf<String?>(null) }
    var saving by remember{mutableStateOf(false)}
    var result by remember{mutableStateOf<Boolean?>(null)}
    val user=solTr("我","Me")
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")){ uri ->
        val text=pending
        pending=null
        if(uri==null || text==null || !alive()) return@rememberLauncherForActivityResult
        if(uri.scheme!="content" || uri.authority.isNullOrBlank()) {
            result=false
            return@rememberLauncherForActivityResult
        }
        saving=true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    check(alive())
                    checkNotNull(app.contentResolver.openOutputStream(uri,"wt")).bufferedWriter(Charsets.UTF_8).use {
                        check(alive())
                        it.write(text)
                    }
                }
                if(alive()) result=true
            } catch(e:CancellationException){throw e}
              catch(_:Exception){if(alive()) result=false}
            finally { saving=false }
        }
    }
    return { item, name, enabled ->
        DotOption(solTr("导出这次对话","Export this exchange"),
            when(result.takeIf { selected == item.id }) {
                true -> solTr("已保存到你选的位置","Saved to your chosen location")
                false -> solTr("保存失败，点此重试","Couldn’t save. Tap to retry")
                null -> solTr("只保存这条提问和回复，文件为明文 TXT","Save just this request and reply as plain text")
            },enabled && !saving && pending==null) {
                if(alive() && !saving && pending == null) {
                    selected=item.id
                    pending=dotTranscript(item,name,user,java.time.ZoneId.systemDefault())
                    result=null
                    try {create.launch("Dot-"+item.createdMs+".txt")}
                    catch(_:Exception){pending=null;result=false}
                }
            }
    }
}
