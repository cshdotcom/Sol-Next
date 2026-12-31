// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/** One live tree, one exact leaf, one action. No coordinate injection or retry.
 * An ancestor is established by the actual traversal, never by rectangle size. */
internal object LiveControlProof {
    private val layouts = setOf("android.widget.FrameLayout", "android.widget.LinearLayout",
        "android.widget.RelativeLayout", "android.view.ViewGroup", "androidx.constraintlayout.widget.ConstraintLayout")

    private fun label(node: AccessibilityNodeInfo) =
        node.text?.toString().orEmpty().ifBlank { node.contentDescription?.toString().orEmpty() }.trim()

    private fun matches(node: AccessibilityNodeInfo, pkg: String, window: Int) =
        node.windowId == window && node.packageName?.toString() == pkg && node.isVisibleToUser && !node.isPassword

    /** Null means no dispatch. False means dispatch was attempted but its result is uncertain. */
    @JvmStatic fun click(
        root: AccessibilityNodeInfo, pkg: String, label: String, viewId: String, draft: String?,
        x: Int, y: Int, current: () -> Boolean,
    ): Boolean? {
        if (!current() || pkg.isBlank() || label.isBlank() || label.length >= 96 || x < 0 || y < 0) return null
        val window = root.windowId
        if (window < 0 || !matches(root, pkg, window)) return null
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val parent = ArrayList<Int>()
        val hits = ArrayList<Int>()
        val rect = Rect()
        var editor: AccessibilityNodeInfo? = null
        var selected = -1
        var attempted = false
        fun target(node: AccessibilityNodeInfo): Boolean {
            if (!matches(node, pkg, window) || !node.isEnabled || !node.isClickable || node.isEditable ||
                node.isCheckable || node.isScrollable || label(node) != label ||
                node.viewIdResourceName.orEmpty().substringAfterLast('/') != viewId.substringAfterLast('/')) return false
            node.getBoundsInScreen(rect)
            return rect.contains(x, y) && rect.width() >= 6 && rect.height() >= 6
        }
        fun sameDraft(node: AccessibilityNodeInfo): Boolean {
            if (!matches(node, pkg, window) || !node.isEnabled || !node.isEditable || node.isShowingHintText ||
                draft.isNullOrBlank() || draft.length >= 96) return false
            node.getBoundsInScreen(rect)
            return !rect.contains(x, y) && y in rect.top - rect.height() / 2..rect.bottom + rect.height() / 2 &&
                node.text?.toString()?.trim()?.replace('\n', ' ') == draft.trim().replace('\n', ' ')
        }
        try {
            nodes.add(root)
            parent.add(-1)
            var i = 0
            while (i < nodes.size) {
                val index = i++
                val node = nodes[index]
                if (!node.isVisibleToUser) continue
                if (draft != null && node.isEditable) {
                    if (editor != null || !sameDraft(node)) return null
                    editor = node
                }
                node.getBoundsInScreen(rect)
                if (rect.contains(x, y)) {
                    if (!matches(node, pkg, window) || node.isEditable || node.isCheckable) return null
                    if (target(node)) {
                        if (selected != -1) return null
                        selected = index
                    } else if (node.isClickable || node.isLongClickable || label(node).isNotBlank() ||
                        !node.hintText.isNullOrBlank()) hits.add(index)
                }
                if (node.childCount > 720 - nodes.size) return null
                for (c in 0 until node.childCount) {
                    nodes.add(node.getChild(c) ?: return null)
                    parent.add(index)
                }
            }
            if (selected < 0 || (draft != null && editor == null)) return null
            val ancestors = HashSet<Int>()
            var a = parent[selected]
            while (a >= 0) { ancestors.add(a); a = parent[a] }
            for (hit in hits) {
                val other = nodes[hit]
                if (hit !in ancestors || other.className?.toString() !in layouts ||
                    !other.isEnabled || other.isLongClickable || other.isScrollable || other.isSelected ||
                    label(other).isNotBlank() || !other.hintText.isNullOrBlank()) return null
            }
            val node = nodes[selected]
            if (editor?.let { !it.refresh() || !sameDraft(it) } == true ||
                !node.refresh() || !target(node) || !current()) return null
            attempted = true
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: RuntimeException) {
            return if (attempted) false else null
        } finally {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                for (index in 1 until nodes.size) runCatching { nodes[index].recycle() }
            }
        }
    }
}

internal object ChatSendProof {
    @JvmStatic fun click(
        root: AccessibilityNodeInfo, pkg: String, label: String, viewId: String, draft: String,
        x: Int, y: Int, current: () -> Boolean,
    ): Boolean? = LiveControlProof.click(root, pkg, label, viewId, draft, x, y, current)
}
