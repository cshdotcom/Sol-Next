package ai.sol.next.personal

/** A rule comparison has no account, notification handle, model, persistence or dispatch capability. */
internal object SolDutyReplay {
    const val MAX_LINES = 200
    const val MAX_CHARS = 32_000

    data class Row(
        val line: Int,
        val sample: String?,
        val saved: SolDutyDesk.Match,
        val edited: SolDutyDesk.Match,
    ) {
        val changed get() = saved != edited
        val conflict get() = edited.preview.status == "ambiguous"
        val human get() = conflict || edited.preview.status == "human"
        val unmatched get() = edited.preview.status == "unmatched"
    }

    data class Report(val rows: List<Row>) {
        val changed = rows.count { it.changed }
        val conflicts = rows.count { it.conflict }
        val human = rows.count { it.human }
        val unmatched = rows.count { it.unmatched }
        val drafts = rows.count { it.edited.preview.draft != null }
    }

    fun fits(text: String): Boolean = text.length <= MAX_CHARS &&
        text.lineSequence().filter { it.isNotBlank() }.take(MAX_LINES + 1).count() <= MAX_LINES

    fun compare(saved: List<SolDutyDesk.Rule>, edited: List<SolDutyDesk.Rule>, text: String): Report {
        require(fits(text) && SolDutyDesk.validRules(saved) && SolDutyDesk.validRules(edited))
        return Report(text.lineSequence().mapIndexedNotNull { index, raw ->
            val sample = raw.trim()
            if (sample.isBlank()) return@mapIndexedNotNull null
            val old = SolDutyDesk.inspect(saved, sample)
            val new = SolDutyDesk.inspect(edited, sample)
            Row(index + 1, sample.takeUnless { old.blockedInput || new.blockedInput }, old, new)
        }.toList())
    }

    data class Example(val before: String, val after: String, val samples: String)

    fun example(language: String): Example = when (language.substringBefore('-')) {
        "ru" -> Example(
            "часы работы => С 9 до 17.\nадрес => Наш адрес есть в профиле.",
            "часы работы => С 9 до 18.\nадрес => Наш адрес есть в профиле.\nдоставка => Доставка по городу завтра.",
            "Ваши часы работы?\nКакой у вас адрес?\nКогда будет доставка?\nДоставка и адрес\nНужен возврат\nЕсть парковка?",
        )
        "en" -> Example(
            "hours => Open from 9 am to 5 pm.\naddress => See our profile for the address.",
            "hours => Open from 9 am to 6 pm.\naddress => See our profile for the address.\ndelivery => Local delivery is available tomorrow.",
            "What are your hours?\nWhat is your address?\nWhen is delivery available?\nAddress and delivery?\nI need a refund\nIs there parking?",
        )
        else -> Example(
            "营业时间 => 每天 9 点到 17 点。\n地址 => 地址见店铺主页。",
            "营业时间 => 每天 9 点到 18 点。\n地址 => 地址见店铺主页。\n配送 => 市区明天可配送。",
            "请问营业时间？\n地址在哪里？\n什么时候能配送？\n请问地址和配送范围？\n我需要退款\n可以停车吗？",
        )
    }
}
