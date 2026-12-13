package ai.sol.next.os

/** Decisions shared by accessibility and display-specific click dispatch. */
internal object GroundedClickSafety {
    const val PENDING = "点击已受理，结果待核验。请先读取最新画面，不要重复点击。"
    fun validPoint(x: Int?, y: Int?) = (x == null && y == null) ||
        (x != null && y != null && x in 0..999 && y in 0..999)
    fun changed(before: String, after: String) = before.isNotBlank() && after.isNotBlank() &&
        !before.endsWith("|empty") && !after.endsWith("|empty") && after != before
    fun sameIdentity(oldLabel: String, newLabel: String, oldId: String, newId: String,
                     editable: Boolean, oldClass: String, newClass: String): Boolean {
        if (oldClass.isNotEmpty() && oldClass != newClass) return false
        if (oldId.isNotEmpty() && oldId != newId) return false
        if (!editable && oldLabel.isNotBlank() && newLabel.isNotBlank() &&
            !oldLabel.trim().equals(newLabel.trim(), ignoreCase = true)) return false
        return true
    }
    fun sameWindow(oldPkg:String, newPkg:String, oldWindow:Int, newWindow:Int) =
        (oldPkg.isBlank() || oldPkg == newPkg) && (oldWindow < 0 || oldWindow == newWindow)
}
