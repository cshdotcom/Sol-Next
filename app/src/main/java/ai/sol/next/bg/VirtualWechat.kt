// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

/** Android clone profiles share a package name. Only an explicit OS-reported clone of
 * this user is eligible. No guessing from user ids, labels or work profile names. */
internal object VirtualWechat {
    const val PKG = "com.tencent.mm"
    const val CLONE = "__sol_open_wechat_clone__:"
    const val VERIFY = "__sol_verify_wechat__:"
    const val UNAVAILABLE = "无法确认微信分身。请检查手机的应用分身设置，或手动打开分身后再接管。未改用主微信。"
    const val STATE = "__sol_wechat_state__:"
    const val UNVERIFIED = "执行失败：无法核验当前微信账号与虚拟屏，已暂停。"
    enum class Binding { NONE, PRIMARY, CLONE }
    fun binding(reply: Pair<Int, String>?): Binding? =
        reply?.takeIf { it.first == 0 }?.let { response ->
            Binding.entries.singleOrNull { it.name == response.second }
        }

    fun matches(value: Binding?, cloned: Boolean): Boolean =
        value == if (cloned) Binding.CLONE else Binding.PRIMARY

    private const val appName = """(?:(?<!企业)微信(?!读书|支付)|(?<![a-z])wechat(?![a-z]))"""
    private const val suffix = """(?:分身|双开|副本|副应用|克隆|小号|第二个(?=$|[）)\s，。])|clone|duplicate|dual)"""
    private val clone = Regex(
        """(?i)(?:$appName\s*(?:的\s*)?(?:[（(]\s*$suffix\s*[）)]|$suffix)|(?:分身|双开|第二个|第二套|副|克隆|clone|dual)\s*(?:的\s*)?$appName)""",
    )
    private val primary = Regex("""(?i)(?:主微信|微信主应用|微信本体|微信原版|原版微信|微信主号|primary\s+wechat)""")
    private val both = Regex("""(?i)$appName\s*(?:和|与|及|、|还有|and)\s*(?:$appName\s*)?(?:分身|双开|clone|duplicate|dual)""")
    private val plain = Regex("""(?i)$appName""")
    private val nonTarget = Regex("""(?i)(?:搜索|搜一下|输入|查找|发送|回复|点击|不要|禁止|别|取消|search\b|type\b|don't\b|do not\b)""")

    fun wantsClone(value: String) = clone.containsMatchIn(value)
    fun wantsPrimary(value: String) = primary.containsMatchIn(value)
    fun ambiguous(text: String): Boolean {
        if (both.containsMatchIn(text)) return true
        val request = clone.find(text) ?: return false
        return wantsPrimary(text) || plain.containsMatchIn(clone.replace(text, "")) ||
            nonTarget.containsMatchIn(text.substring(0, request.range.first))
    }

    fun normalized(text: String) = primary.replace(clone.replace(text, "微信"), "微信")
    fun cloneLabel(label: String) = clone.matches(label.trim())
    fun cloneTarget(text: String, parsedTarget: String?): Boolean {
        if (!wantsClone(text) || ambiguous(text)) return false
        // The app parser receives normalized(text). A quoted label or search term in another
        // app is never enough to authorize launching a different Android profile.
        return if (parsedTarget == null) cloneLabel(text) else parsedTarget.trim() == "微信"
    }

    data class Profile(val id: Int, val parent: Int, val type: String, val enabled: Boolean)

    fun select(owner: Int, profiles: List<Profile>): Int? {
        if (owner < 0) return null
        val candidate = profiles.filter {
            it.id > 0 && it.id != owner && it.parent == owner && it.enabled &&
                it.type == "android.os.usertype.profile.CLONE"
        }.distinct().singleOrNull() ?: return null
        return candidate.id.takeUnless { profiles.any { it.id == candidate.id && it != candidate } }
    }

    fun validTop(display: Int, actualDisplay: Int, expectedUser: Int, actualUser: Int, pkg: String?) =
        display > 0 && display == actualDisplay && expectedUser >= 0 && expectedUser == actualUser && pkg == PKG
}
