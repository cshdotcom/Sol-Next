// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.roundToInt

/** The Codex renderer owns navigation. Only the page rectangle is drawn by Android. */
internal class MobileTabs {
    private class Tab(initial: CodexPageCommand) {
        var command by mutableStateOf(initial)
        var bounds by mutableStateOf<MobileTabBounds?>(null)
        var canGoBack by mutableStateOf(false)
        var capture by mutableStateOf<String?>(null)
        val automation = MobileTabAutomation()
        val shown by derivedStateOf(structuralEqualityPolicy()) { bounds != null }

        // Read moving CSS bounds only during measure. IME animation should not
        // recreate a WebView or subcompose the whole stack on each resize.
        val area = Modifier.fillMaxSize().layout { child, constraints ->
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
            val height = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
            val rect = bounds
            val left = (width * (rect?.x ?: 0f)).roundToInt()
            val top = (height * (rect?.y ?: 0f)).roundToInt()
            val right = (width * (rect?.right ?: 0f)).roundToInt()
            val bottom = (height * (rect?.bottom ?: 0f)).roundToInt()
            val page = child.measure(Constraints.fixed(right - left, bottom - top))
            layout(width, height) { page.place(left, top) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var rendered by mutableStateOf<List<MobileTabRegistry.Entry<Tab>>>(emptyList())
    private val tabs = MobileTabRegistry<Tab>({ main.post(it) }, { rendered = it })
    private val validID = Regex("[a-zA-Z0-9_-]{1,80}")
    private var serial = 0

    fun dispose() = tabs.dispose()

    /** The caller authorizes this particular model-opened id, never the active tab by default. */
    suspend fun automate(
        id: String, op: String, target: String, value: String, current: () -> Boolean,
    ): Pair<Boolean, String> = withContext(Dispatchers.Main.immediate) {
        val entry = tabs[id] ?: return@withContext MobileTabAutomation.unavailable
        val tab = entry.page
        val serialAtStart = tab.command.serial
        tab.automation.run(op, target, value) {
            tabs.owns(entry) && tab.command.serial == serialAtStart && tab.shown &&
                tab.capture == null && current()
        }
    }

    fun accept(msg: JSONObject) {
        if (Looper.myLooper() !== main.looper) {
            main.post { accept(msg) }
            return
        }
        val id = msg.optString("id")
        if (!id.matches(validID)) return
        val action = msg.optString("action")
        val tab = tabs[id]?.page
        when (action) {
            "close" -> tabs.close(id)
            "capture" -> {
                val request = msg.optString("requestId")
                if (tab != null && tab.shown && validID.matches(request) && tab.capture == null)
                    tab.capture = request
            }
            "layout" -> {
                if (tab == null) return
                tab.bounds = if (!msg.optBoolean("visible")) null else MobileTabBounds.visible(
                    msg.optDouble("x", 0.0), msg.optDouble("y", 0.0),
                    msg.optDouble("right", 0.0), msg.optDouble("bottom", 0.0),
                )
                if (tab.bounds == null) tab.capture = null
            }
            "navigate" -> {
                val url = msg.optString("url")
                if (url.length !in 1..8192) return
                val command = CodexPageCommand(id,action,url,++serial)
                if (tab == null) tabs.add(id, Tab(command)) else {
                    tab.automation.takeOver()
                    tab.capture = null
                    tab.command = command
                }
            }
            "reload","back","forward","stop" -> if (tab != null) {
                tab.capture = null
                tab.automation.takeOver()
                tab.command = tab.command.copy(action=action,serial=++serial)
            }
        }
    }

    @Composable
    fun Render(visible: Boolean, post: (JSONObject) -> Unit) {
        val pages = rendered
        // Keep a single child in the editor even when all tabs are closed.
        Box(Modifier.fillMaxSize()) {
            for (entry in pages) key(entry.generation) {
                val tab = entry.page
                val active = visible && tab.shown
                BackHandler(enabled = active && tab.canGoBack) {
                    if (tabs.owns(entry)) {
                        tab.capture = null
                        tab.automation.takeOver()
                        tab.command = tab.command.copy(action="back", serial=++serial)
                    }
                }
                CodexPageSurface(tab.command, active, {
                    if (tabs.owns(entry)) {
                        tab.canGoBack = it.optBoolean("back")
                        post(it)
                    }
                }, tab.area, automation = tab.automation, capture = tab.capture, onCapture = { request, image ->
                    if (tabs.owns(entry) && tab.capture == request) {
                        tab.capture = null
                        if (tab.shown && visible) post(JSONObject()
                            .put("type", "browser-state").put("id", tab.command.id)
                            .put("captureRequestId", request).put("captureJpeg", image.orEmpty()))
                    }
                })
            }
        }
    }
}
