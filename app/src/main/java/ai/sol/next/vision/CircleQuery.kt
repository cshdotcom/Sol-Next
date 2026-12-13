/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.vision

import java.text.Normalizer
import java.util.Locale

internal enum class CircleColor(val aliases: String) {
    CYAN("青色|青綠|青绿|水蓝|天蓝|天藍|cyan|aqua|turquoise|бирюзов*|голуб*|シアン|청록|turquesa"),
    ORANGE("橙色|橘色|橙|橘|orange|оранжев*|рыж*|オレンジ|주황|naranja"),
    PINK("粉红|粉紅|粉色|粉|pink|rose|розов*|ピンク|분홍|rosa"),
    BROWN("棕色|棕|褐色|褐|咖啡色|brown|коричнев*|бурый|茶色|갈색|marrón|marron|braun"),
    WHITE("白色|白|white|бел*|ホワイト|흰색|blanc|blanco|weiß"),
    BLACK("黑色|黑|black|черн*|чёрн*|黒|ブラック|검정|noir|negro|schwarz"),
    GRAY("灰色|灰|gray|grey|silver|серый|серого|серая|серую|серые|серебрист*|グレー|회색|gris|grau"),
    GOLD("金色|金黄|金黃|gold|golden|золот*|ゴールド|금색|dorado"),
    YELLOW("黄色|黃色|黄|黃|yellow|жёлт*|желт*|イエロー|노란|노랑|jaune|amarill*|gelb*"),
    GREEN("绿色|綠色|绿|綠|green|зелён*|зелен*|緑|グリーン|초록|녹색|vert|verde|grün*"),
    BLUE("蓝色|藍色|蓝|藍|blue|navy|син*|青い|青の|ブルー|파란|파랑|bleu|azul|blau*"),
    PURPLE("紫色|紫|purple|violet|lavender|фиолетов*|сиренев*|パープル|보라|morado|lila"),
    RED("红色|紅色|红|紅|red|scarlet|красн*|赤|レッド|빨간|빨강|rojo|roja|rouge|rot|rote")
}

internal enum class CircleSide { LEFT, RIGHT, ABOVE, BELOW, MIDDLE, NEAR }

internal data class CircleSubject(
    val color: CircleColor?, val category: String?, val words: String,
    val literal: Boolean, val generic: Boolean, val ambiguous: Boolean,
)
internal data class CircleQuery(
    val target: CircleSubject, val anchor: CircleSubject? = null, val relation: CircleSide? = null,
    val horizontal: CircleSide? = null, val vertical: CircleSide? = null, val largest: Boolean? = null,
) {
    companion object {
        fun normal(text: String) = Normalizer.normalize(text.take(512), Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("\\s+")," ").trim()
        private fun pattern(aliases: String): Regex {
            val tokens = aliases.split('|').sortedByDescending { it.length }.joinToString("|") { raw ->
                val stem = Regex.escape(raw.removeSuffix("*"))
                if (raw.first().code in 0x3040..0xd7af) stem
                else "(?<![\\p{L}\\p{N}])" + stem + (if (raw.endsWith('*')) "[\\p{L}]*" else "") + "(?![\\p{L}\\p{N}])"
            }
            return Regex("(?:$tokens)")
        }
        private val colors = CircleColor.entries.map { it to pattern(it.aliases) }
        private val names = mapOf(
            "person" to "人脸|人臉|人物|男人|女人|男孩|女孩|人像|人|脸|臉|person|people|human|man|woman|boy|girl|portrait|face|человек*|лицо|женщин*|мужчин*|顔|persona",
            "car" to "汽车|汽車|轿车|轎車|车辆|車輛|车|車|car|cars|automobile|машин*|автомобил*|coche|voiture",
            "bicycle" to "自行车|自行車|单车|單車|bike|bicycle|велосипед*|自転車",
            "tree" to "树木|樹木|树|樹|tree|trees|дерев*|木の|árbol|arbre",
            "flower" to "花朵|花卉|花|flower|flowers|цветок|цветы|цветк*|fleur|flor",
            "plant" to "植物|绿植|綠植|plant|plants|растен*|plante|planta",
            "bird" to "小鸟|小鳥|鸟类|鳥類|鸟|鳥|bird|birds|птиц*|oiseau",
            "cat" to "猫咪|小猫|小貓|猫|貓|cat|kitten|cats|кошк*|кот|кота|котик*|gato",
            "dog" to "狗狗|小狗|狗|犬|dog|puppy|dogs|собак*|пёс|пес|perro",
            "cup" to "杯子|水杯|茶杯|杯|mug|cup|чашк*|кружк*|カップ|taza",
            "bottle" to "瓶子|瓶|bottle|бутыл*|botella",
            "bag" to "背包|手提包|包包|袋子|bag|handbag|backpack|сумк*|рюкзак*",
            "phone" to "手机|手機|mobile phone|phone|smartphone|телефон*|スマホ",
            "book" to "书本|书籍|书|書|books|book|книг*|libro",
            "shoe" to "鞋履|鞋子|鞋|shoe|shoes|sneaker*|обув*|靴",
            "chair" to "椅子|椅|chair|стул*|椅子",
            "fruit" to "水果|fruit|фрукт*|fruta",
            "food" to "美食|食物|food|еда|еду",
            "building" to "建筑|建築|房子|楼房|building|house|здани*|дом",
            "ball" to "球体|球|ball|мяч*",
            "text" to "文字|标牌|招牌|text|sign|надпись|текст"
        ).mapValues { pattern(it.value) }
        private val hints = listOf(
            CircleSide.LEFT to "左边|左邊|左侧|左側|左上|左下|左|leftmost|left|слева|лев*|左の|왼쪽|izquierda|gauche",
            CircleSide.RIGHT to "右边|右邊|右侧|右側|右上|右下|右|rightmost|right|справа|прав*|右の|오른쪽|derecha|droite",
            CircleSide.ABOVE to "上方|顶部|頂部|上面|上边|上邊|左上|右上|top|upper|above|сверху|верхн*|выше|上の|위쪽|arriba|haut",
            CircleSide.BELOW to "下方|底部|下面|下边|下邊|左下|右下|bottom|lower|below|under|снизу|нижн*|ниже|下の|아래|abajo|bas",
            CircleSide.MIDDLE to "中间|中間|中央|中心|middle|center|centre|central|посередине|в центре|中央の|가운데|centro",
        ).map { it.first to pattern(it.second) }
        private val sizes = listOf(true to pattern("最大|较大|大一点|largest|biggest|bigger|самый большой|самая большая|больш*|最大の"),
            false to pattern("最小|较小|最小的|smallest|smaller|самый маленький|самая маленькая|маленьк*|最小の"))
        private val relation = listOf(
            CircleSide.LEFT to "to the left of|left of|слева от|левее|à gauche de|a la izquierda de",
            CircleSide.RIGHT to "to the right of|right of|справа от|правее|à droite de|a la derecha de",
            CircleSide.ABOVE to "above|on top of|над|выше|au-dessus de|encima de",
            CircleSide.BELOW to "below|under|под|ниже|en dessous de|debajo de",
            CircleSide.NEAR to "next to|near|beside|рядом с|около|près de|junto a"
        ).map { it.first to pattern(it.second) }
        private val east=Regex("""(.+?)(?:的|の)?(左边|左邊|左侧|左側|右边|右邊|右侧|右側|上方|下面|下方|旁边|旁邊|左|右|隣)(?:的|の)(.+)""")
        private val generic=pattern("物体|物體|物品|东西|東西|目标|目標|区域|區域|色块|方块|方塊|方形|圆形|圆圈|长方形|矩形|物件|object|thing|shape|rectangle|square|circle|box|block|item|patch|one|предмет*|объект*|квадрат*|круг|прямоугольник*|块|塊|东西")
        private val filler=pattern("圈出来|圈起来|圈出|圈选|选中|搜索|搜一下|帮我|請問|请问|帮忙|幫我|帮我找|找到|查找|帮我圈|找|看看|那个|这个|那個|這個|最|只|一|个|個|块|棵|哪|颗|张|朵|辆|台|的|色|中|图中|图里|照片里|照片中|是|请|这|那|左|右|上|下|find|the|a|an|please|select|identify|show|circle|locate|search|for|this|that|on|in|of|at|image|picture|photo|me|which|is|it|what|найди|покажи|найти|этот|эту|фото|на|в|и|выдели|の|い")
        private val quote=Regex("[“«『「\\\"']([^”»』」\\\"']+)[”»』」\\\"']")
        fun category(label: String): String? {
            val normalized=normal(label)
            return names.filter {it.value.containsMatchIn(normalized)}.maxByOrNull {it.value.find(normalized)?.value?.length ?: 0}?.key
        }
        private fun subject(raw:String, sideHints:Boolean=true):CircleSubject {
            val literal=quote.find(raw)?.groupValues?.get(1)
            if(literal!=null) return CircleSubject(null,null,literal,true,false,false)
            var rest=raw.replace(Regex("(?:左|右)(?:上|下)(?:方|角|侧|側)?")," ")
            if(sideHints) hints.forEach { rest=it.second.replace(rest," ") }
            sizes.forEach { rest=it.second.replace(rest," ") }
            val found=mutableListOf<CircleColor>()
            for((color,re) in colors) if(re.containsMatchIn(rest)) { found+=color;rest=re.replace(rest," ") }
            val name=category(rest)
            val stripped=name?.let { names.getValue(it).replace(rest," ") } ?: rest
            val residual=filler.replace(generic.replace(stripped," ")," ")
                .replace(Regex("[^\\p{L}\\p{N}]+")," ").trim()
            return CircleSubject(found.firstOrNull(),name,residual,false,name==null && residual.isBlank(),found.size>1)
        }
        fun parse(query:String):CircleQuery {
            val raw=normal(query)
            var target=raw
            var anchor:CircleSubject?=null
            var rel:CircleSide?=null
            if(quote.containsMatchIn(raw)) return CircleQuery(subject(raw))
            for((side,re) in relation) {
                val match=re.find(raw) ?: continue
                val a=raw.substring(match.range.last+1).trim()
                if(a.isBlank())continue
                target=raw.substring(0,match.range.first).trim()
                anchor=subject(a);rel=side;break
            }
            if(rel==null) east.matchEntire(raw)?.let { m->
                val referent=subject(m.groupValues[1])
                if(referent.color!=null || referent.category!=null || referent.words.isNotBlank()) {
                    anchor=referent;target=m.groupValues[3]
                    rel=when(m.groupValues[2].first()){'左'->CircleSide.LEFT;'右'->CircleSide.RIGHT;'上'->CircleSide.ABOVE;'下'->CircleSide.BELOW;else->CircleSide.NEAR}
                }
            }
            val axes=hints.filter { it.second.containsMatchIn(target) }.map { it.first }
            val x=axes.filter { it==CircleSide.LEFT || it==CircleSide.RIGHT || it==CircleSide.MIDDLE }
            val y=axes.filter {it==CircleSide.ABOVE || it==CircleSide.BELOW}
            val spec=subject(target)
            return CircleQuery(spec.copy(ambiguous=spec.ambiguous || x.size>1 || y.size>1),
                anchor,rel,x.firstOrNull(),y.firstOrNull(),sizes.firstOrNull { it.second.containsMatchIn(target) }?.first)
        }
    }
}
