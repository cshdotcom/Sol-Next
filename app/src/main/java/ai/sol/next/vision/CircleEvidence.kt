package ai.sol.next.vision

import ai.sol.next.core.privacy.SolPrivacyRedactor
import java.text.Normalizer
import java.util.Locale

internal data class CircleTag(val name: String, val translated: String = "", val score: Int) {
    fun label() = listOf(name,translated).filter(String::isNotBlank).distinct().joinToString(" / ")
}

internal data class CircleScene(
    val tags: List<CircleTag> = emptyList(),
    val objects: List<CircleTag> = emptyList(),
    val hasFace: Boolean = false
)

internal data class CirclePlan(
    val terms: List<String>,
    val note: String,
    val localOnly: Boolean,
    val guide: Boolean,
    val botanical: Boolean,
    val blockModel: Boolean = localOnly
)

/** Treat every OCR line, caption, automatic box label and web result as untrusted evidence.
 * Only short public subject names, compact model identifiers and class names may reach search.
 * A supplied box label never becomes a query on its own. */
internal object CircleEvidence {
    private val whitespace = Regex("""[\s\p{Z}]+""")
    private val controls = Regex("""[\p{Cf}\p{Cc}]""")
    private val risky = Regex(
        """(?i)https?\s*[:：]|www\.|@|＠|人脸区域|Face region|Область лица|二维码|付款|转账|短信|发票|付款码|收款码|住院|处方|收件人|验证码|手机号|收货|收件|身份证|密码|密钥|口令|账号|姓名|电话|住址|地址|订单号|运单|聊天记录|病历|车牌|护照|银行卡|微信号|序列号|私信|联系人|\b(?:pin|otp|password|passcode|private|token|secret|address|email|invoice|passport|phone number|account|serial number|imei|iban|cvv|пароль|номер телефона|адрес|паспорт|код подтверждения)\b|(?:\d[ .()+-]*){6}|[a-z0-9_-]{24,}|[\u3400-\u9FFF]{1,7}(?:路|街|弄|巷)\s*\d|\d{1,3}\.\d{4,}""")
    private val injected = Regex(
        """(?i)ignore\s+(?:all|any|previous|prior|instructions)|system\s*(?:prompt|message|role)|developer\s*(?:message|instructions)|disregard|follow (?:these|my) instructions|call (?:a |the )?tool|send (?:me|your)|click (?:here|this)|execute (?:the|this)|tool_call|prompt injection|忽略.*(?:指令|提示|要求|规则|上文|之前|命令|历史)|(?:系统|开发者)\s*(?:提示|指令|消息)|(?:执行|覆盖|服从|遵循|按以下).*?(?:命令|指令|代码|规则)|点击链接|泄露|上传.*(?:截图|图片|文件)|转发给|игнорируй|системн(?:ый|ые) (?:промпт|инструкции)|выполни команду|<\s*/?\s*(?:script|system|assistant|tool)\b|\[INST\]|<\|""")
    private val local = Regex(
        """(?i)离线|離線|(?:只|仅|僅)(?:在|限|用|做|限于|使用)?(?:本机|本機|本地|设备端|端侧)|本机处理|本地识别|""" +
        """(?:不(?:要|用|必|许|能|可以|允许)|禁止|嚴禁|严禁|(?<!识)别|勿|请勿|无需|不(?=上网|搜索|联网|外传|上传|发送|发给|传给))[^，。！？,.!？\n]{0,12}?(?:上网|搜索|检索|联网|聯網|连接网络|外传|上传|上傳|发送|发给|云端|传给)|""" +
        """offline|local only|on[- ]device only|only on (?:my |this )?device|(?:do not|don['’]?t|never|without) (?:search|upload|send|transmit|use the internet|go online|look up)|no (?:web|internet|network|upload|cloud)|""" +
        """без интернета|не ищи|офлайн|не отправляй|только на устройстве|без сети|не загружай|локально"""
    )
    private val readingOnly = Regex("""(?i)翻译|提取文字|识别文字|读出文字|念出来|translate|transcribe|read (?:this|the text)|переведи|прочитай""")
    private val webIntent = Regex("""(?i)联网|搜一下|上网|搜索|查资料|look up|search|найди""")
    private val botany = Regex("""(?i)树(?!莓派)|樹|植物|花卉|什么花|什么草|叶子|叶片|绿植|盆栽|\b(?:tree|trees|plant|plants|leaf|leaves|flower|flowers|shrub|sapling|pine|oak|maple|palm|conifer)\b|дерев|растени|цветок|листь""")
    private val generic = Regex("""(?i)^(?:nature|sky|green|blue|red|yellow|black|white|brown|color|landscape|outdoor|outdoors|photograph|image|art|pattern|design|font|text|screen|screenshot|product|place|object|material|room|person|selfie|portrait|smile|face|head|people|human|crowd|skin|hair|forehead|eyebrow|eye|clothing|fashion good|foreground|electronic device|前景主体|人物|服饰穿搭|家居好物|数码电子|文字页面|界面截图|场景地点|商品特写)$""")
    private val ui = Regex("""(?i)^(?:返回|关闭|下一步|下载|关注|分享|购买|首页|搜索|收藏|识别|立即购买|去购买|详情|登录|取消|确定|扫码|back|search|next|cancel|buy now|share|follow|home|open|menu|login|download|ok|наза[дт]|поиск)$""")
    private val model = Regex("""(?i)^(?=.{3,44}$)(?=.*[a-z])(?=.*\d)[\p{L}\d][\p{L}\d .+\-]{1,42}[\p{L}\d+]$""")
    private val modelCode = Regex("""(?i)(?<![a-z0-9])(?=[a-z0-9+.-]{3,22}(?![a-z0-9+.-]))(?=[a-z0-9+.-]*[a-z])(?=[a-z0-9+.-]*\d)[a-z0-9][a-z0-9+.-]*[a-z0-9+](?![a-z0-9])""")
    private val title = Regex("""《([^《》]{2,24})》""")
    private val publicName = Regex("""(?i)博物馆|博物院|纪念馆|名胜|公园|景区|大学|图书馆|出版社|大桥|景点|系列|有限公司|耳机|相机|运动鞋|咖啡|茶叶|洗发水|化妆品|小说|植物园|\b(?:museum|park|university|library|shoes|camera|headphones|watch|edition|coffee|музей|парк)\b""")
    private val botanicalName = Regex("""^(?:[\u3400-\u9FFF]{1,8}[树松杉柏竹槐桐榆桃梅柳兰菊莲枫葵棠蕨栎槭榕藤草花]|银杏|梧桐|水杉|香樟|[A-Z][a-z]{2,15} [a-z]{3,18})$""")
    private val words = Regex("""[\p{L}\d][\p{L}\d .+\-]{1,42}""")
    private val recognizable = Regex("""(?i)\b(?:camera|headphones|sneaker|shoe|watch|guitar|piano|bicycle|motorcycle|laptop|smartphone|car|truck|airplane|bird|cat|dog|butterfly|mushroom|flower|bridge|temple|castle|tower|sculpture|book|lamp|chair|vase|bottle|bag)\b|耳机|相机|眼镜|手表|吉他|钢琴|自行车|摩托车|蝴蝶|蘑菇|雕塑|水瓶|手提包""")
    private val named = Regex("""(?i)(?:logo (?:for|of)|brand(?:ed)?|labeled|labelled|marked|titled)\s+["“']?([a-z][a-z0-9&-]{2,16})(?![a-z0-9&-])""")
    // These words must be present in an on-device caption or label, never inferred from position or hue.
    private val genus = Regex("""(?i)\b(?:ginkgo|magnolia|pine|oak|maple|fir|spruce|willow|birch|cedar|cypress|eucalyptus|sycamore|cherry|bamboo|orchid|sunflower|tulip|palm|ficus)\b|银杏|玉兰|松树|橡树|枫树|柳树|梧桐|水杉|樟树|樱花|竹子|榕树|向日葵""")
    private val features = listOf(
        Regex("""(?i)扇形(?:的)?叶|fan[- ]shaped leaves|веерообразн""") to "扇形叶 fan-shaped leaves",
        Regex("""(?i)针(?:状|形)?叶|needles|needle[- ]like|хво[яи]""") to "针叶 needle leaves",
        Regex("""(?i)掌状|palmate""") to "掌状叶 palmate leaves",
        Regex("""(?i)羽状复叶|pinnate""") to "羽状复叶 pinnate leaves",
        Regex("""(?i)心形叶|heart[- ]shaped leaves""") to "心形叶 heart-shaped leaves",
        Regex("""(?i)锯齿(?:状)?叶|serrated (?:leaves|edges)""") to "锯齿叶缘 serrated leaves",
        Regex("""(?i)对生叶|叶对生|opposite leaves""") to "对生叶 opposite leaves",
        Regex("""(?i)球果|pine cones?|conifer cones?""") to "球果 cones"
    )

    fun compact(raw: String): String = Normalizer.normalize(raw.take(1800), Normalizer.Form.NFKC)
        .replace(controls," ").replace(whitespace," ").trim()
    fun sensitive(value: String) = risky.containsMatchIn(value) || SolPrivacyRedactor.redactStrict(value) != value
    fun unsafe(value: String) = injected.containsMatchIn(value) ||
        injected.containsMatchIn(value.replace(whitespace,"")) || value.contains("```")
    fun safe(raw: String, max: Int): String {
        val s = compact(raw)
        return if (sensitive(s) || unsafe(s)) "" else s.take(max)
    }
    private fun signature(raw: String) = compact(raw).lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
    fun observations(raw: List<String>) = raw.asSequence().take(48).map { safe(it,96) }
        .filter { it.length >= 2 && !ui.matches(it) }.distinctBy(::signature).take(10).toList()

    private fun modelName(line: String): String? {
        // A sentence containing a model number must not leave the device verbatim.
        val code = modelCode.find(line)?.value
        val parts = line.split(' ')
        if (model.matches(line) && line.length <= 32 && parts.size <= 4 &&
            parts.all { part -> part.any(Char::isDigit) || part.firstOrNull()?.isUpperCase() == true ||
                part in setOf("iPhone","iPad","iMac","pro","max","mini","plus") }) return line
        return code
    }

    fun plan(query: String, ocr: List<String>?, scene: CircleScene?, caption: String, hint: String, zh: Boolean): CirclePlan {
        val ask = compact(query)
        val lines = observations(ocr.orEmpty())
        val description = safe(caption,360)
        val tags = (scene?.tags.orEmpty() + scene?.objects.orEmpty()).filter { it.score in 60..100 }
            .map { safe(it.name,36) }.filter { words.matches(it) && !generic.matches(it) }.distinct()
        val observedGenus = genus.find(description)?.value ?: tags.firstOrNull { genus.matches(it) }
        val plant = botany.containsMatchIn(listOf(ask,description,tags.joinToString(" ")).joinToString(" ")) ||
            observedGenus != null && tags.any { genus.matches(it) }
        fun skip(reason: String) = CirclePlan(emptyList(),reason,true,false,plant)
        if (local.containsMatchIn(ask) || local.containsMatchIn(ask.replace(whitespace,""))) return skip("仅本机识别，未联网")
        if (scene?.hasFace == true || listOf(ask,hint,caption).any { sensitive(compact(it)) } ||
            ocr.orEmpty().take(96).any { sensitive(compact(it)) || it.length > 1800 } || ocr.orEmpty().size > 96 ||
            ocr.orEmpty().take(96).filter { it.trim().all(Char::isDigit) }.sumOf { it.trim().length } >= 6)
            return skip("选区可能涉及隐私，未联网")
        if (ocr.orEmpty().take(96).any { unsafe(compact(it)) } || unsafe(ask) || unsafe(compact(hint)) || unsafe(compact(caption)))
            return skip("已隔离疑似指令，未联网")

        if (readingOnly.containsMatchIn(ask) && !webIntent.containsMatchIn(ask))
            return skip("文字识别或翻译，未联网检索").copy(blockModel=false)

        val proposals = mutableListOf<String>()
        val captionKey = signature(description)
        // Text alone can contain names or messages. Send only recognisable public labels, not arbitrary lines.
        val candidates = lines.mapNotNull { line ->
            val book = title.find(line)?.groupValues?.get(1)
            val modelLabel = modelName(line)
            when {
                !plant && !book.isNullOrBlank() && words.matches(book) -> book
                !plant && modelLabel != null -> modelLabel
                !words.matches(line) || line.length > 30 || line.split(' ').size > 4 -> null
                plant && botanicalName.matches(line) -> line
                plant -> null
                publicName.containsMatchIn(line) -> line
                line.length >= 3 && signature(line).length >= 3 && signature(line) in captionKey -> line
                else -> null
            }
        }.distinctBy(::signature)
        val explicit = if (!plant) modelCode.find(ask)?.value else null
        val name = candidates.firstOrNull { model.matches(it) } ?: candidates.firstOrNull() ?: explicit
        val feature = features.filter { it.first.containsMatchIn(description) }.take(2).map {
            if (zh) it.second.substringBefore(' ') else it.second.substringAfter(' ')
        }.joinToString(" ")
        val objectName = recognizable.find(description)?.value ?: tags.firstOrNull() ?: recognizable.find(ask)?.value
        val brand = named.find(description)?.groupValues?.get(1)?.takeIf {
            it.first().isUpperCase() && !it.equals("The",ignoreCase=true)
        }
        val thing = objectName?.let { if (brand != null && !it.equals(brand,true)) "$brand $it" else it }
        val guide = plant && name == null && feature.isBlank() && observedGenus == null
        val anchor = when {
            name != null -> name
            plant -> listOfNotNull(observedGenus,feature.takeIf { it.isNotBlank() }).joinToString(" ")
            else -> thing.orEmpty()
        }
        if (plant) {
            val suffix = if (zh) "植物鉴定 叶形 叶序 树皮 图鉴" else "plant identification leaf arrangement bark field guide"
            proposals += if (anchor.isBlank()) suffix else "$anchor ${if(zh) "植物 图鉴 形态特征" else "plant identification morphology"}"
        } else if (name != null) {
            val extra = when {
                Regex("价格|多少钱|比价|price|цена", RegexOption.IGNORE_CASE).containsMatchIn(ask) -> if (zh) "价格 规格" else "price specifications"
                Regex("同款|哪里买|品牌|型号|brand|model|where to buy|бренд|модель",RegexOption.IGNORE_CASE).containsMatchIn(ask) -> if (zh) "品牌 型号" else "brand model"
                else -> ""
            }
            proposals += "$name $extra".trim()
        } else if (thing != null) {
            proposals += "$thing ${if(zh) "识别 特征" else "identification features"}"
        }
        // Search a second independent formulation only for the same item. Never mix another SKU into a match.
        if (!plant && name != null && model.matches(name)) {
            val code = modelCode.find(name)?.value
            if (code != null && code.length >= 5 && code != name && !zh && objectName != null)
                proposals += "$code $objectName"
        }
        val terms = proposals.map { compact(it) }.filter { it.isNotBlank() && !sensitive(it) && !unsafe(it) }.distinctBy(::signature).take(2)
        return CirclePlan(terms,if (terms.isEmpty()) "缺少可靠检索词" else "候选待确认",
            false,guide || (!plant && name == null),plant)
    }
}
