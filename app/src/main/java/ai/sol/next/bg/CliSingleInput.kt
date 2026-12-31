// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.core.agent.FocusedInputSnapshot
import ai.sol.next.core.agent.UiElement
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import kotlin.math.roundToInt

/** Only an absent capability permits another input method. A failed Binder reply
 * can arrive after the application has already handled the input. */
internal enum class CliSingleInput {
    BLOCKED, UNSUPPORTED, UNCERTAIN, ACCEPTED;

    inline fun orDrag(drag: () -> CliSingleInput): CliSingleInput =
        if (this == UNSUPPORTED) drag() else this

    companion object {
        // identity()[0..2] remain uid, pid, versionCode for older clients.
        const val FOCUSED_TEXT = 1
        const val BACK_ONCE = 2
        const val TAP_ONCE = 4
        const val FRESH_UI_TREE = 8
        const val HELPER_FEATURES = FOCUSED_TEXT or BACK_ONCE or TAP_ONCE or FRESH_UI_TREE
        const val ACTION_BACK_ONCE = 10

        /** The previous timed-touch helper responds to a one-int protocol probe
         * without creating a touch. Never probe with a real coordinate. */
        inline fun supportsTap(identity: IntArray?, version: Int, probe: () -> Boolean): Boolean {
            if (identity == null || identity.getOrNull(2) != version) return false
            if (supports(identity, version, TAP_ONCE)) return true
            if (identity.size > 3 && identity[3] < 0) return false
            return probe()
        }

        /** Fractions in shared-screen observations use inclusive edges. */
        fun pixel(fraction: Float, extent: Int): Int? {
            if (!fraction.isFinite() || fraction !in 0f..1f || extent < 2) return null
            return (fraction.toDouble() * (extent - 1)).roundToInt()
        }

        fun tapPacket(
            rotation: Int,
            width: Int,
            height: Int,
            x: Int,
            y: Int,
            durationMs: Long = 28L,
        ): IntArray? {
            if (width < 2 || height < 2 || x !in 0 until width || y !in 0 until height) return null
            val dur = durationMs.coerceIn(28L, 250L)
            val mid = if (dur >= 50L) 22L else (dur / 2L).coerceAtLeast(1L)
            val points = listOf(0L, mid, dur).map { SolTouchTimeline.Point(x.toFloat(), y.toFloat(), it) }
            return SolTouchTimeline.encode(SolTouchTimeline.Plan(rotation, listOf(SolTouchTimeline.Path(points))))
        }

        fun supports(identity: IntArray?, version: Int, feature: Int): Boolean =
            identity != null && identity.size >= 4 && identity[2] == version &&
                identity[3] >= 0 && feature > 0 && identity[3] and feature == feature

        /** Never infer Back from an unlabeled icon or a substring such as "Feedback". */
        fun backTarget(elements: Collection<UiElement>): UiElement? = elements.singleOrNull {
            val b = it.bounds
            it.id > 0 && it.enabled && it.clickable && !it.editable && !it.checkable && !it.fromOcr &&
                b.isValid && b.centerX <= 280 && b.centerY <= 160 && b.width <= 320 && b.height <= 180 &&
                it.label.trim().lowercase() in backLabels
        }

        private val backLabels = setOf("返回", "转到上一层级", "返回上一级", "back", "navigate up")

        /** One DOWN and one UP. If the DOWN receipt is lost, only cancel the
         * possible held key. Never synthesize another completed Back. */
        inline fun backPair(down: () -> Boolean, release: (cancelled: Boolean) -> Boolean): Boolean {
            val accepted = down()
            val released = release(!accepted)
            return accepted && released
        }

        inline fun send(claim: () -> Boolean, dispatch: () -> Boolean): CliSingleInput {
            if (!claim()) return BLOCKED
            return try {
                if (dispatch()) ACCEPTED else UNCERTAIN
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                UNCERTAIN
            }
        }

        fun focused(field: UiElement?, previous: FocusedInputSnapshot?): Boolean =
            field != null && field.enabled && field.editable && field.focused && !field.fromOcr &&
                previous != null && !previous.isPassword && previous.elementId == field.id

        fun scrollTarget(elements: Collection<UiElement>, id: Int?, direction: String): UiElement? {
            val vertical = direction == "down" || direction == "up"
            if (!vertical && direction != "left" && direction != "right") return null
            val usable = elements.asSequence().filter {
                it.scrollable && !it.fromOcr && it.enabled && it.bounds.isValid &&
                    (!vertical || !it.className.contains("HorizontalScroll", true) && !it.className.contains("ViewPager", true))
            }
            if (id != null) return usable.singleOrNull { it.id == id }
            return usable.filter { !vertical || it.bounds.bottom - it.bounds.top >= 200 }
                .maxByOrNull { it.bounds.area }
        }

        fun withinTarget(segment: IntArray, target: UiElement?, imeTop: Int): Boolean {
            if (segment.size != 4) return false
            for (i in 0..2 step 2) {
                val x = segment[i]
                val y = segment[i+1]
                if (x !in 0..999 || y !in 0..999 || y >= imeTop) return false
                val b = target?.bounds ?: continue
                if (x !in b.left..b.right || y !in b.top..b.bottom) return false
            }
            return true
        }

        /** Compare the live editor across the two accessibility connections.
         * No previous text is sent to the helper or stored in a target registry. */
        fun editorKey(
            display: Int, pkg: String, window: Int, bounds: String, type: String, resource: String, oldText: String,
        ): String? {
            if (display <= 0) return null
            return editorFingerprint(display, pkg, window, bounds, type, resource, oldText)
        }
    }
}

/** Display 0 also needs a stable, privacy-preserving editor identity for local readback.
 * CLI callers still require an owned, positive display ID in [CliSingleInput.editorKey]. */
internal fun editorFingerprint(
    display: Int, pkg: String, window: Int, bounds: String, type: String, resource: String, oldText: String,
): String? {
    if (display < 0 || pkg.isBlank() || window < 0 || bounds.isBlank() || type.isBlank()) return null
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in listOf(display.toString(), pkg, window.toString(), bounds, type, resource, oldText)) {
        digest.update(part.length.toString().toByteArray())
        digest.update(0)
        digest.update(part.toByteArray())
    }
    return java.util.Base64.getEncoder().encodeToString(digest.digest())
}
