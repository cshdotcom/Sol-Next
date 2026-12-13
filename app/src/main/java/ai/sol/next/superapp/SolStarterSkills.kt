package ai.sol.next.superapp

import kotlinx.serialization.json.*

/** Bundled templates remain local until the user reviews and starts one. */
internal object SolStarterSkills {
    data class Entry(val id:String,val title:String,val subtitle:String,val prompt:String,val mode:String,
        val vscreen:Boolean,val titleEn:String,val titleRu:String,val subtitleEn:String,val subtitleRu:String) {
        fun name(language:String)=when(language.substringBefore('-')){"en"->titleEn;"ru"->titleRu;else->title}
        fun summary(language:String)=when(language.substringBefore('-')){"en"->subtitleEn;"ru"->subtitleRu;else->subtitle}
    }
    fun parse(text:String):List<Entry> {
        val rows=Json.parseToJsonElement(text).jsonObject.getValue("items").jsonArray
        return rows.map { row ->
            val item=row.jsonObject
            fun str(key:String)=item.getValue(key).jsonPrimitive.content
            Entry(str("id"),str("title"),str("subtitle"),str("prompt"),str("mode"),
                item.getValue("vscreen").jsonPrimitive.boolean,str("titleEn"),str("titleRu"),str("subtitleEn"),str("subtitleRu")).also {
                require(it.id.isNotBlank() && it.title.isNotBlank() && it.prompt.isNotBlank())
                require(it.title.length<=36 && it.prompt.length<=2000)
                require(it.mode in setOf("auto","chat_only","device","browser"))
            }
        }.also { require(it.map(Entry::id).distinct().size==it.size) }
    }
}

/** Parameter values are data: render once, then preserve original step boundaries. */
internal object SkillTemplateExecution {
    private val breaks=Regex("[\\r\\n\\u0085\\u2028\\u2029]+")
    fun singleInstruction(text:String)=text.split(breaks).map(String::trim).filter(String::isNotEmpty).joinToString("；")
    fun ready(template:String,values:Map<String,String>)=template.isNotBlank() &&
        SkillReuseReview.parameters(template).all { !values[it].isNullOrBlank() }
    fun steps(template:String,values:Map<String,String>,singleTask:Boolean):List<String> {
        val source=if(singleTask)listOf(template) else template.lines().filter(String::isNotBlank)
        return source.map { singleInstruction(SkillReuseReview.render(it,values)) }.filter(String::isNotBlank)
    }
}
