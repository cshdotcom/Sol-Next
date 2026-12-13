package ai.sol.next.canvas

/** Explicit visual lookup. Keep general navigation, app searches and "how to" questions on their own route. */
internal object CircleIntent {
    private val search = Regex("""搜索|查查|查一下|搜一下|搜搜|帮我搜|查一查|查什么|识别|是什么|是啥|什么(?:树|花|品种|东西|品牌|牌子|型号|鸟|车|植物)|叫什么|哪一种|哪款|认一下|find |look up|what (?:is|kind|type)|identify|search for|что за|что это|найди|определи""",RegexOption.IGNORE_CASE)
    private val visual = Regex("""画面|图中|图上|图里|照片|图片里|屏幕|屏上|截图|相片|那[个棵颗朵辆只款台件本栋座株]|这[个棵颗朵辆只款台件本栋座株](?:是什么|是啥|叫|什么|花|树|植物)|\b(?:screen|photo|picture|image|screenshot|this object)\b|на (?:фото|экране|снимке)""",RegexOption.IGNORE_CASE)
    private val instruction=Regex("""^(?:什么是|怎么用|如何使用|如何开启|教我|how (?:to|do i)|как (?:включить|использовать))""",RegexOption.IGNORE_CASE)
    fun requested(text:String,hasImage:Boolean):Boolean {
        val value=text.trim()
        if(value.isEmpty()||value.length>420)return false
        if(value.equals("/circle",true)||value.startsWith("/circle ",true))return true
        if(!hasImage && value.length<2)return false
        if(instruction.containsMatchIn(value))return false
        if(value.startsWith("圈搜")||value.startsWith("即圈即搜")||value.startsWith("圈选搜索")||
            value.startsWith("circle to search",true)||value.startsWith("обвести и найти",true))return true
        if(!hasImage && !visual.containsMatchIn(value))return false
        if(!search.containsMatchIn(value))return false
        if(!hasImage && listOf("点击","点开","滑动","拖动","拍照","搜索框","发给","输入框","click ","tap ","swipe ","type into").any{value.contains(it,true)})return false
        return true
    }
    fun subject(raw:String):String {
        val value=raw.trim()
        val prefix=listOf("/circle","即圈即搜","圈选搜索","圈搜","circle to search","обвести и найти").firstOrNull {value.startsWith(it,true)}
        return value.drop(prefix?.length?:0).trimStart(' ','：',':','，',',')
    }
}
