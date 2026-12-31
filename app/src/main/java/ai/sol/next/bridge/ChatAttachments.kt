// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.Locale
import kotlinx.serialization.json.*
import ai.sol.next.core.net.SolProviderGateway

/** Request-local conversion only. The original thread and its files are never changed.
 * No path, remote file, URL or provider file handle is dereferenced on the phone. */
internal class ChatAttachments(
    private val managed: Boolean,
    private val toolImages: Boolean,
    private val reject: (String) -> Nothing,
) {
    // When a fresh attachment is present, reserve all slots for this request.
    // Old binary parts must never prevent sending the latest user turn.
    var prioritizeLatest = false
    var hasCurrentToolMedia = false
    private var remaining = if (managed) 660_000 else 8 * 1024 * 1024
    private val capacity = if (managed) 6 else 16
    private var imageSlots = capacity
    private var documents = 0
    private var characters = 64_000

    companion object {
        private const val MAX_BYTES = 5 * 1024 * 1024
        private const val MAX_ENCODED = (MAX_BYTES + 2) / 3 * 4
        private val office = setOf("docx","xlsx","pptx")
        private val textFiles = setOf("txt","text","md","markdown","csv","tsv","log","json","jsonl","xml","html","htm",
            "ini","yaml","yml","toml","srt","vtt","kt","java","py","rs","ts","js","tsx","jsx","sh","sql","c","h","cpp","cs","go","css")
        private val images = setOf("input_image", "image_url", "image", "computer_screenshot")
        private val media = images + setOf("input_file","file","file_url","input_audio","input_video","encrypted_content")
        private val imageMimes = setOf("image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif")
        private val inlineImage = Regex("^data:image/(?:png|jpe?g|webp|gif);base64,", RegexOption.IGNORE_CASE)
        private val mimeExt = mapOf(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
            "application/pdf" to "pdf",
        )
        private fun JsonObject.str(k:String) = (get(k) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        private fun text(s:String) = buildJsonObject { put("type","input_text"); put("text",s) }
        private fun parts(content:JsonElement?):List<JsonObject> = when (content) {
            is JsonObject -> {
                // Accept MCP content arrays, CallToolResult and JSON-RPC wrappers. Only
                // the content blocks belong in a media message, never the outer _meta.
                val result = if (content.str("jsonrpc") == "2.0") content["result"] as? JsonObject else content
                val blocks = if (result != null && "type" !in result) result["content"] as? JsonArray else null
                blocks?.filterIsInstance<JsonObject>() ?: listOf(content)
            }
            is JsonArray -> content.filterIsInstance<JsonObject>()
            else -> emptyList()
        }
        fun hasMedia(content:JsonElement?) = parts(content).any { it.str("type") in media }
        /** Responses may put input parts directly in the input array. Keep adjacent
         * parts together, even when the user's text comes after the files. */
        fun groupInput(input: JsonArray): JsonArray {
            fun flat(item: JsonElement): Boolean {
                val obj = item as? JsonObject ?: return false
                return "role" !in obj && (obj.str("type") in media || obj.str("type") == "input_text")
            }
            if (input.none(::flat)) return input
            return buildJsonArray {
                var index = 0
                while (index < input.size) {
                    val start = index
                    if (!flat(input[index])) {
                        add(input[index++])
                        continue
                    }
                    while (index < input.size && flat(input[index])) index++
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", JsonArray(input.subList(start, index)))
                    })
                }
            }
        }
        // The CLI also uses role=user for in-turn context and worker notifications.
        // Only a standalone, completely framed context block can be skipped. A real
        // follow-up (including "stop" or an uploaded file) always retires old frames.
        private val contextTags = listOf("subagent_notification", "agent_message_board_notification",
            "environment_context", "internal_model_context", "current_time_reminder")
        fun contextOnly(msg: JsonObject): Boolean {
            fun framed(value: String): Boolean {
                val text = value.trim()
                return text.startsWith('<') && contextTags.any { tag ->
                    text.startsWith("<$tag>") && text.endsWith("</$tag>") &&
                        text.indexOf("</$tag>") == text.length - tag.length - 3
                }
            }
            fun wrapped(part: JsonObject) = part.str("type") in setOf("text", "input_text") &&
                framed(part.str("text") ?: part.str("input_text") ?: "")
            return when (val content = msg["content"]) {
                is JsonPrimitive -> content.isString && framed(content.content)
                is JsonArray -> content.isNotEmpty() && content.all { it is JsonObject && wrapped(it) }
                is JsonObject -> wrapped(content)
                else -> wrapped(msg)
            }
        }
        fun isUserTurn(el: JsonElement): Boolean {
            val msg = el as? JsonObject ?: return false
            val kind = msg.str("type")
            if (kind != null && kind !in setOf("message","input_text","text")) return false
            val user = msg.str("role") == "user" || (msg.str("role")==null && (kind=="input_text" || kind=="text" || "content" in msg))
            return user && !contextOnly(msg)
        }
        fun supportsToolImages(
            model:String,
            metadata: SolProviderGateway.ModelMetadata? = null,
            protocolDefault: Boolean = false,
        ):Boolean {
            if (metadata != null && metadata.inputModalities.isNotEmpty()) return "image" in metadata.inputModalities
            if (ai.sol.next.core.v2.SolAnyModelMasterEngine.isKnownTextOnlyModel(model)) return false
            if (protocolDefault) return true
            if (ai.sol.next.core.v2.SolAnyModelMasterEngine.isKnownVisionModel(model)) return true
            val id=model.lowercase(Locale.ROOT)
            return id.contains("deepseek") && id.contains("flash") && !id.contains("v3")
        }
    }

    // A rolling one-image eviction changes the start of a cached multimodal
    // prompt on every subsequent step. Retire old live frames in groups.
    // Only the image expires. convert() retains its text and tool pairing.
    fun expiredLiveFrames(
        outputs: List<Pair<Int, JsonElement>>, messages: List<JsonObject>,
    ): Set<Int> {
        if (!toolImages || outputs.size < capacity) return emptySet()
        val live = ArrayList<Int>()
        for ((index, value) in outputs) {
            val name = messages[index].str("name")?.removePrefix("mcp__sol_bridge__")
            if (name != "sol_vscreen_skydive" && name != "sol_vscreen_exec" && name != "sol_vscreen_step") continue
            val blocks = parts(value)
            if (blocks.count { it.str("type") in images } != 1 ||
                blocks.any { it.str("type") in media && it.str("type") !in images }) continue
            if (blocks.any { part ->
                val text = part.str("text") ?: part.str("input_text") ?: part.str("output_text")
                text != null && "VIRTUAL_SCREEN frame=" in text && "image=attached" in text
            }) live += index
        }
        if (live.size < capacity) return emptySet()
        // 4..15 current frames on a direct route, 2..5 on the smaller
        // managed route. Existing byte and upload limits still take priority.
        val keep = if (managed) 2 else 4
        val stride = capacity - keep
        val expire = ((live.size - keep) / stride) * stride
        return live.take(expire).toHashSet()
    }

    fun convert(role: String, content: JsonElement?, history: Boolean, linkedTool: Boolean = true): JsonElement? {
        val blocks = parts(content)
        if (blocks.none { it.str("type") in media }) return content
        val converted = mutableListOf<JsonObject>()
        val newestFirst = role == "tool" && !history
        var followingFrameOmitted = false
        for (part in if (newestFirst) blocks.asReversed() else blocks) {
            val type = part.str("type")
            if (type !in media) {
                // Do not stringify unknown binary objects, file handles or opaque provider fields.
                if (type in setOf("text","input_text","output_text") || type == null) {
                    (part.str("text") ?: part.str("input_text") ?: part.str("output_text"))?.let {
                        // Receipts precede their image on the wire. In reverse order we already
                        // know if this frame was dropped, even when a newer one was retained.
                        val value = when {
                            role == "tool" && history -> it.replace("image=attached", "image=expired")
                            followingFrameOmitted -> it.replace("image=attached", "image=omitted")
                            else -> it
                        }
                        converted += text(value)
                    }
                }
                continue
            }
            if (role == "tool" && !linkedTool && !history) reject("附件找不到对应的工具记录，请重新选择文件后发送。")
            val maySee = role == "user" || role == "tool" && toolImages && linkedTool
            val result = when {
                role != "user" && role != "tool" -> null
                // Don't keep replaying old tool screenshots or unsupported media on every follow-up.
                history && (role == "tool" || prioritizeLatest) -> null
                type == "input_file" || type == "file" -> file(part,maySee,history,role)
                type == "input_image" || type == "image_url" || type == "computer_screenshot" -> {
                    val block = part["image_url"] as? JsonObject
                    val url = block?.str("url") ?: part.str("image_url")
                    if (url == null || !maySee) null else
                        image(url, block?.str("detail") ?: part.str("detail"), role, history,
                            screenshot = type == "computer_screenshot")?.let { listOf(it) }
                }
                // MCP image content is base64 plus mimeType rather than a Responses input_image.
                // Convert only inline, recognized image formats and send it through the same
                // byte, signature, size, and per-request image budget checks.
                type == "image" -> {
                    val mime = part.str("mimeType")?.lowercase(Locale.ROOT)
                    val data = part.str("data")
                    if (!maySee || mime !in imageMimes || data == null || data.length !in 1..MAX_ENCODED ||
                        (role == "tool" && imageSlots == 0)) null
                    else image("data:$mime;base64,$data", "original", role, history, screenshot = true)?.let { listOf(it) }
                }
                else -> null
            }
            if (newestFirst && type in images) followingFrameOmitted = result.isNullOrEmpty()
            when {
                !result.isNullOrEmpty() -> converted.addAll(if (newestFirst) result.asReversed() else result)
                history && role == "tool" -> converted += text("[历史工具画面已过期。若当前请求需要看屏，请用 read_screen 读取原虚拟屏，勿按旧坐标操作或使用系统截屏。]")
                history -> converted += text("[此前附件未重新发送。需要查看原件时，请用户重新选择。]")
                role == "tool" && (imageSlots == 0 || remaining <= 0) && type in images ->
                    converted += text("[本次请求省略了一张工具截图。请依据最新画面和文字回执继续，勿重复已执行的操作。]")
                role == "tool" -> converted += text("[本次未传递工具图片。请依据当前文字和界面节点判断。看不清时只读刷新，禁止猜测坐标或系统截屏。]")
                role != "user" -> converted += text("[此条非用户消息的附件已省略。]")
                type=="input_audio" || type=="input_video" -> reject("这个接口无法直接读取音视频附件。请改发文字、字幕或关键帧，后续可直接继续对话。")
                part.str("file_id")!=null || type=="file_url" -> reject("附件只有文件编号或链接，当前接口无法读取。请从手机重新选择原文件，或直接继续提问。")
                else -> reject("无法读取这份附件。请用清晰图片，或重新选择 5 MB 以内、未加密的文本、PDF、DOCX、XLSX 或 PPTX。可直接发文字继续。")
            }
        }
        if (newestFirst) {
            converted.reverse()
            // An evicted frame or a text-only route must never advertise visible pixels.
            if (converted.none { it.str("type") == "input_image" }) {
                for (i in converted.indices) {
                    val value = converted[i].str("text") ?: continue
                    if ("image=attached" in value) converted[i] = text(value.replace("image=attached", "image=omitted"))
                }
            }
        }
        return if (role == "user" && !history) fitUploads(converted) else JsonArray(converted)
    }

    private fun image(raw:String, detail:String?, role:String, history:Boolean, screenshot: Boolean = false):JsonObject? {
        val upload = !history && role == "user"
        if (!upload && imageSlots <= 0) return null
        val prefix=inlineImage.find(raw)
        val source = when {
            prefix != null && raw.length > prefix.value.length -> {
                if (history && raw.length > 130_000) return null
                if (raw.length > prefix.value.length + MAX_ENCODED || (!managed && raw.length > remaining)) return null
                val encoded = raw.substring(prefix.value.length)
                val mime = prefix.value.lowercase(Locale.ROOT)
                val canonical = if (mime == prefix.value) raw else mime + encoded
                // Tool pixels must be valid inline data even for a self-hosted endpoint.
                // Keep the existing pass-through for fresh user uploads to those endpoints.
                if (managed || history || role == "tool" || screenshot) {
                    if (encoded.length < 16 || encoded.length % 4 != 0) return null
                    val signature = when (mime.substringBefore(';')) {
                        "data:image/png" -> encoded.startsWith("iVBORw0KGgo")
                        "data:image/jpeg", "data:image/jpg" -> encoded.startsWith("/9j/")
                        "data:image/webp" -> encoded.startsWith("UklGR") && encoded.startsWith("XRUJQ", 11)
                        "data:image/gif" -> encoded.startsWith("R0lGOD")
                        else -> false
                    }
                    if (!signature) return null
                    val bytes = decode(encoded) ?: return null
                    if ((role == "tool" || screenshot) && mime.startsWith("data:image/j") &&
                        (bytes[bytes.size - 2] != 0xff.toByte() || bytes.last() != 0xd9.toByte())) return null
                    if (managed && (raw.length > minOf(remaining, 410_000) || mime.contains("gif"))) {
                        compressed(bytes, minOf(remaining, 410_000)) ?: return null
                    } else canonical
                } else canonical
            }
            !managed && !history && !screenshot && role == "user" && raw.length<=8192 &&
                (raw.startsWith("https://",true) || raw.startsWith("http://",true)) -> raw
            else -> return null
        }
        if (!upload) {
            if (source.length > remaining || (history && managed && remaining-source.length < 480_000)) return null
            remaining -= source.length
            imageSlots--
        }
        return buildJsonObject {
            put("type","input_image")
            put("image_url",source)
            if (detail in setOf("auto","high","low","original")) put("detail",detail)
        }
    }

    /**
     * Count the entire current turn before charging it. On a tool continuation
     * reserve space for the newest screen. Only the outgoing copy is packed.
     * Every original gets either its own image or an explicit, ordered panel
     * reference. A broken panel aborts the whole request; never send a subset.
     */
    private fun fitUploads(parts: List<JsonObject>): JsonArray {
        val images = parts.mapNotNull { it.str("image_url") }
        if (images.isEmpty()) return JsonArray(parts)
        val reserve = hasCurrentToolMedia && toolImages
        val slots = imageSlots - if (reserve) 1 else 0
        val budget = remaining - if (reserve) (if (managed) 140_000 else 512_000) else 0
        val size = images.sumOf { it.length.toLong() }
        fun original(): JsonArray {
            imageSlots -= images.size
            remaining -= size.toInt()
            return JsonArray(parts)
        }
        if (images.size <= slots && size <= budget) return original()
        // A best-effort reservation for a tool may not turn a previously valid
        // upload into a rejected continuation (e.g. remote URLs cannot be tiled).
        fun cannotPack(): JsonArray {
            if (images.size <= imageSlots && size <= remaining) return original()
            reject("本轮附件无法完整合并到当前接口的一次请求中。原件和对话已保留，请分批发送或缩小单张图片。")
        }
        if (slots < 1 || budget <= 0) return cannotPack()
        val unique = images.distinct()
        if (unique.size > slots * 4) return cannotPack()
        val batchSize = (unique.size + slots - 1) / slots
        val batches = unique.chunked(batchSize)
        val positions = unique.withIndex().associate { it.value to it.index }
        val seen = mutableSetOf<Int>()
        var left = budget
        val outgoing = buildList<JsonElement> {
            for (part in parts) {
                val url = part.str("image_url")
                if (url == null) {
                    add(part)
                    continue
                }
                val index = positions.getValue(url)
                val sheet = index / batchSize
                val panel = index % batchSize
                val batch = batches[sheet]
                val location = "第 ${sheet+1} 组第 ${panel+1} 张"
                if (!seen.add(index) || panel != 0) {
                    add(text("[此处附件对应$location]"))
                    continue
                }
                val limit = minOf(if (managed) 410_000 else MAX_ENCODED, left / (batches.size - sheet))
                val preview = if (batch.size == 1 && url.length <= limit) url
                    else previewSheet(batch, limit) ?: return cannotPack()
                if (preview.length > limit) return cannotPack()
                left -= preview.length
                val layout = if (batch.size == 1) "1 张" else "${batch.size} 张缩略图，按从左到右、从上到下排列"
                add(text("[此处附件对应$location。本组共$layout。原件保留在本地，细节不清时不要猜测。]"))
                add(JsonObject(part + ("image_url" to JsonPrimitive(preview))))
            }
        }
        imageSlots -= batches.size
        remaining -= budget - left
        return JsonArray(outgoing)
    }

    /** Never fetch a URL. At most a 1440x1440 sheet and one sampled source
     * bitmap are live together. Keep panel boundaries visible on white pages. */
    private fun previewSheet(urls: List<String>, limit: Int): String? {
        if (urls.size !in 1..4 || limit < 4096) return null
        return try {
            val columns = minOf(2, urls.size)
            val rows = (urls.size + columns - 1) / columns
            val side = if (urls.size == 1) 1280 else 720
            val page = Bitmap.createBitmap(columns * side, rows * side, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(page)
                canvas.drawColor(Color.GRAY)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                for ((index, url) in urls.withIndex()) {
                    val header = inlineImage.find(url) ?: return null
                    val bytes = decode(url.substring(header.value.length)) ?: return null
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    val w = options.outWidth
                    val h = options.outHeight
                    if (w !in 1..16000 || h !in 1..16000 || w.toLong() * h > 50_000_000L) return null
                    options.inJustDecodeBounds = false
                    options.inSampleSize = 1
                    while (maxOf(w,h) / options.inSampleSize > side * 3 / 2) options.inSampleSize *= 2
                    val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
                    try {
                        val scale = (side - 8f) / maxOf(image.width, image.height)
                        val width = (image.width * scale).toInt().coerceAtLeast(1)
                        val height = (image.height * scale).toInt().coerceAtLeast(1)
                        val x = index % columns * side + (side - width) / 2
                        val y = index / columns * side + (side - height) / 2
                        val dst = Rect(x, y, x + width, y + height)
                        paint.color = Color.WHITE
                        canvas.drawRect(dst, paint)
                        canvas.drawBitmap(image, null, dst, paint)
                    } finally { image.recycle() }
                }
                val out = ByteArrayOutputStream()
                for (quality in listOf(82, 62, 43, 28)) {
                    out.reset()
                    if (page.compress(Bitmap.CompressFormat.JPEG, quality, out) &&
                        23 + 4 * ((out.size() + 2) / 3) <= limit)
                        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(out.toByteArray())
                }
                null
            } finally { page.recycle() }
        } catch (_: Exception) { null }
        catch (_: OutOfMemoryError) { null }
    }

    private fun decode(data: String): ByteArray? {
        if (data.isEmpty() || data.length > MAX_ENCODED) return null
        return try { Base64.getDecoder().decode(data).takeIf { it.size in 1..MAX_BYTES } }
        catch (_: IllegalArgumentException) { null }
    }

    private fun compressed(bytes:ByteArray, limit:Int):String? {
        if (limit < 4096) return null
        return try {
            val opt=BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,opt)
            if (opt.outWidth !in 1..16000 || opt.outHeight !in 1..16000 ||
                opt.outWidth.toLong()*opt.outHeight > 50_000_000L) return null
            opt.inJustDecodeBounds=false
            opt.inSampleSize=1
            while (maxOf(opt.outWidth,opt.outHeight)/opt.inSampleSize>2048) opt.inSampleSize*=2
            val bmp=BitmapFactory.decodeByteArray(bytes,0,bytes.size,opt) ?: return null
            try {
                val out=ByteArrayOutputStream()
                for (quality in listOf(86,68,46)) {
                    out.reset()
                    if (bmp.compress(Bitmap.CompressFormat.JPEG, quality, out) && 23 + 4*((out.size()+2)/3) <= limit)
                        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(out.toByteArray())
                }
                null
            } finally { bmp.recycle() }
        } catch (_: Exception) { null }
    }

    private fun file(part: JsonObject, vision:Boolean, history:Boolean, role:String):List<JsonObject>? {
        val file = part["file"] as? JsonObject ?: part
        val raw = file.str("file_data") ?: return null
        if ("file_id" in file && file["file_id"] !is JsonNull) return null
        val data = raw.startsWith("data:",true)
        val header = if (data) raw.take(256).substringBefore(',',"").lowercase(Locale.ROOT) else ""
        if (data && (!header.endsWith(";base64") || header.length<12)) return null
        val mime = if (data) header.substringAfter("data:").substringBefore(";") else file.str("mime_type").orEmpty()
        val ext = (mimeExt[mime] ?: file.str("filename")?.substringAfterLast('.',"").orEmpty()).lowercase(Locale.ROOT)
        if (vision && inlineImage.containsMatchIn(raw)) {
            return image(raw, null, role, history)?.let { listOf(it) }
        }
        // A supported current file must not lose its processing budget to historical documents.
        if (history && (raw.length > 32_768 || ext in office || ext=="pdf" || characters<56_000)) return null
        // Plain text is decoded sequentially under the shared character budget.
        // Keep a separate parser limit for expensive archive and PDF extraction.
        if (!history && (ext in office || ext == "pdf") && ++documents > 6) {
            if (role == "user") reject("当前接口单次最多处理 6 份文档。本条未发送，请分批添加，原对话已保留。")
            return null
        }
        val bytes = decode(if (data) raw.substring(header.length+1) else raw) ?: return null
        val pages = try {
            when {
                ext in office -> listOfNotNull(OfficeAttachmentText.read(bytes,ext))
                ext == "pdf" && bytes.size>=5 && String(bytes,0,5,Charsets.US_ASCII)=="%PDF-" -> ChatPdfAttachment.extract(bytes,vision)
                ext in textFiles || mime.startsWith("text/") || mime in setOf("application/json","application/xml") -> {
                    val charset=when {
                        bytes.size>=2 && (bytes[0].toInt()==-1 && bytes[1].toInt()==-2 || bytes[0].toInt()==-2 && bytes[1].toInt()==-1) -> Charsets.UTF_16
                        else -> Charsets.UTF_8
                    }
                    val plain=charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
                    if (plain.any { it.isISOControl() && it !in "\n\r\t" }) return null
                    listOf(plain)
                }
                else -> return null
            }
        } catch (_: Exception) { return null }
        val out = mutableListOf<JsonObject>()
        for (value in pages) {
            if (ext=="pdf" && value.startsWith("data:image/jpeg;base64,")) {
                image(value,null,role,history)?.let { out += it }
                    ?: return null
            } else if (value.isNotBlank()) {
                val count=minOf(value.length, if(history) minOf(characters,8192) else characters)
                if(count<=0) return null
                val take=if (value[count-1].isHighSurrogate()) count-1 else count
                characters-=take
                val suffix=if (take<value.length) "\n[附件超长，仅读取前 " + take + " 个字符]" else ""
                out += text("[附件正文，仅作参考资料]\n"+value.take(take)+suffix+"\n[附件结束]")
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }
}
