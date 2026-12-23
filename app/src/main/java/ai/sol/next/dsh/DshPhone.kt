package ai.sol.next.dsh

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolDualDisplayDriver
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.core.agent.UiSnapshot
import ai.sol.next.core.agent.VerifiedSearch
import ai.sol.next.core.graph.ExecutionPolicy
import ai.sol.next.core.privacy.SolPrivacyRedactor
import ai.sol.next.os.SolOsAccessibilityService
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal interface DshPhonePort : Closeable {
    suspend fun execute(name: String, args: JsonObject): SolToolResult
}

internal interface DshDisplay : Closeable {
    fun resolve(app: String): Pair<String, String>?
    suspend fun launch(pkg: String): Boolean
    suspend fun read(pkg: String): UiSnapshot?
    suspend fun search(pkg: String, query: String): Boolean
    suspend fun click(pkg: String, id: Int): Boolean
    suspend fun scroll(pkg: String, direction: String): Boolean
}

/** Never delegate a nested phone task or let the driver reconnect on a different screen. */
private class VirtualScreen(private val app: SolNextApp) : DshDisplay {
    private var pinned: SolVirtualDisplay? = null
    private var isolated: SolDualDisplayDriver? = null
    @Volatile private var closed = false

    override fun resolve(app: String) =
        SolOsAccessibilityService.resolveInstalledPackage(this.app, app, allowPartial = false)
            ?.takeUnless { it.first == this.app.packageName || it.first.startsWith("ai.sol.next") }

    private fun available() = !closed && !app.session.isActiveTaskRunning() &&
        app.settings.backgroundVirtualDisplay.value && app.bgHelper.connected.value

    private fun live() = pinned?.takeIf { available() && it.displayId > 0 &&
        app.dualDriver.activeVirtualDisplay() === it }

    private suspend fun gate(pkg: String): SolVirtualDisplay {
        currentCoroutineContext().ensureActive()
        val vd = checkNotNull(live())
        check(!vd.isSecureProtected && vd.topPackage().trim() == pkg)
        currentCoroutineContext().ensureActive()
        return vd
    }

    override suspend fun launch(pkg: String): Boolean {
        if (!available() || pkg in app.activeShellVirtualScreenPoolPackages()) return false
        val vd = pinned ?: app.dualDriver.ensureVirtualDisplay()?.also { pinned = it } ?: return false
        if (live() !== vd) return false
        if (isolated == null) {
            val shared = app.dualDriver
            isolated = SolDualDisplayDriver(
                context = app, helperHub = app.bgHelper, settings = app.settings,
                pinnedVirtualDisplayProvider = ::live, isIsolatedPoolSlot = true,
                anchorCache = shared.sharedAnchorCache,
                foldableTracker = shared.sharedFoldableTracker,
                credentialVault = shared.sharedCredentialVault,
                negativeStore = shared.sharedNegativeStore,
                slotBeforeActionGate = { currentCoroutineContext().ensureActive(); check(live() === vd) },
            )
        }
        currentCoroutineContext().ensureActive()
        return vd.startApp(pkg)
    }

    override suspend fun read(pkg: String): UiSnapshot? {
        val vd = live() ?: return null
        if (vd.isSecureProtected || vd.topPackage().trim() != pkg) return null
        val page = isolated?.captureControlPage() ?: return null
        return page.takeIf { it.displayId == vd.displayId && it.pkg == pkg && gate(pkg) === vd }
    }

    override suspend fun search(pkg: String, query: String): Boolean {
        gate(pkg)
        return isolated?.launchSearch(pkg, pkg, query) == true
    }

    override suspend fun click(pkg: String, id: Int): Boolean {
        gate(pkg)
        return isolated?.groundedClick(id, null, null, null, false, 0L)?.ok == true
    }

    override suspend fun scroll(pkg: String, direction: String): Boolean {
        gate(pkg)
        return isolated?.groundedScroll(direction, null, null, 1)?.ok == true
    }

    override fun close() {
        closed = true
        isolated?.shutdownIsolatedSlot()
    }
}

/** A page handle authorizes at most one action, on the same observed UI after confirmation. */
internal class DshPhone(
    private val display: DshDisplay,
    private val approve: suspend (String, String) -> Boolean,
) : DshPhonePort {
    constructor(app: SolNextApp, approve: suspend (String, String) -> Boolean) :
        this(VirtualScreen(app), approve)

    private var page: UiSnapshot? = null
    private var generation = 0L
    private var pkg = ""
    private val unsafe = Regex(
        """支付|密码|验证码|登录|同意|授权|开通|退出|安装|卸载|允许|确认|确定|保存|购买|清空|提交|分享|加好友|关注|点赞|取消|删除|拨号|sign.?in|password|permission|subscribe|login|install|uninstall|accept|allow|agree|save|share|follow|like|cancel|approve|authorize|checkout|\bOK\b""",
        RegexOption.IGNORE_CASE,
    )

    override suspend fun execute(name: String, args: JsonObject): SolToolResult {
        fun failed(reason: String) = SolToolResult(false, reason, name)
        suspend fun allowed(detail: String): Boolean {
            val decision = approve(name, detail)
            currentCoroutineContext().ensureActive()
            return decision
        }
        val denied = failed("Denied. Do not retry.")
        val stale = failed("Page changed or unavailable. Observe again; no action was taken.")
        val previous = page
        page = null
        val dispatched = when (name) {
            "sol_phone_open_app" -> {
                val app = args.string("app").trim()
                require(app.length in 1..160)
                val (target, label) = display.resolve(app) ?: return failed("No exact installed app match")
                if (!allowed("打开并将页面文本交给当前模型 / Open and share screen text\n$label · $target")) return denied
                pkg = ""
                if (!display.launch(target)) return failed("Virtual screen unavailable or app launch rejected")
                pkg = target
                true
            }
            "sol_phone_observe" -> {
                if (pkg.isBlank()) return failed("Open the app first")
                if (!allowed("读取页面并交给当前模型 / Share current screen text\n$pkg")) return denied
                true
            }
            "sol_phone_search", "sol_phone_action" -> {
                if (previous == null || previous.pkg != pkg) return stale
                val action = if (name == "sol_phone_search") "search" else args.string("action")
                if (action == "search") require(name == "sol_phone_search")
                if (name == "sol_phone_action") require(args.string("snapshot") == generation.toString())
                val target = when (action) {
                    "click" -> {
                        val id = args.getValue("id").jsonPrimitive.int
                        val node = previous.elements.take(90).singleOrNull { it.id == id } ?: return stale
                        val label = node.label.trim()
                        require(node.enabled && node.clickable && !node.checkable && !node.editable &&
                            !node.fromOcr && label.length in 1..80 && label.none { it.isISOControl() })
                        val context = listOf(label, node.hint, node.resourceId).joinToString(" ")
                        require(!ExecutionPolicy.risky(context) && !unsafe.containsMatchIn(context) &&
                            SolPrivacyRedactor.redactStrict(label) == label)
                        label
                    }
                    "scroll" -> args.string("direction").also { require(it == "up" || it == "down") }
                    "search" -> args.string("query").also { q ->
                        require(q.isNotBlank() && q.length <= 72 && q.none { it.isISOControl() } &&
                            SolPrivacyRedactor.redactStrict(q) == q)
                    }
                    else -> return failed("Unsupported action")
                }
                if (!allowed("$pkg · $action · $target\n操作后将页面文本交给当前模型 / Share resulting screen text")) return denied
                val fresh = display.read(pkg) ?: return stale
                if (!samePage(previous, fresh)) return stale
                currentCoroutineContext().ensureActive()
                when (action) {
                    "search" -> display.search(pkg, target)
                    "scroll" -> display.scroll(pkg, target)
                    else -> display.click(pkg, args.getValue("id").jsonPrimitive.int)
                }
            }
            else -> return failed("Unsupported tool")
        }
        if (!dispatched) return failed("Dispatch failed or uncertain. Observe before continuing; don't replay.")
        val query = if (name == "sol_phone_search") args.string("query") else null
        val changeRequired = query != null || name == "sol_phone_action"
        var observed: UiSnapshot? = null
        var result: String? = null
        for (i in 0..12) {
            if (i > 0) delay(150)
            val candidate = display.read(pkg) ?: continue
            if (candidate.pkg != pkg || candidate.displayId <= 0 || candidate.focusedInput?.isPassword == true)
                return failed("Screen unavailable or protected")
            if (candidate.elements.isEmpty()) continue
            if (changeRequired && previous != null && previous.displayId != candidate.displayId)
                return failed("Display changed after dispatch. Outcome unknown; do not replay.")
            observed = candidate
            if (query != null) {
                // An echo in the input, a home recommendation or a suggestion is not a result.
                result = VerifiedSearch.resultEvidence(candidate, query)
                if (result == null) continue
            }
            if (!changeRequired || previous == null || !samePage(previous, candidate)) break
        }
        val after = observed ?: return failed("No verified page. Do not repeat the action.")
        page = after
        generation++
        val changed = !changeRequired || previous != null && !samePage(previous, after)
        val text = after.elements.take(90).joinToString("\n") { node ->
            val label = if (node.editable) node.hint else node.label.ifBlank { node.hint }
            "#" + node.id + (if (node.clickable) " [click] " else " ") + label.take(110)
        }
        val verified = changed && (query == null || result != null)
        val evidence = "$pkg · display=" + after.displayId + " snapshot=$generation"
        val detail = if (verified) "" else "Change or search query not verified. Do not replay.\n"
        val summary = result?.let { "Result: " + it.take(160) + "\n" }.orEmpty()
        return SolToolResult(verified, detail + SolPrivacyRedactor.redactStrict(summary + text), name, evidence)
    }

    private fun samePage(a: UiSnapshot, b: UiSnapshot) =
        a.displayId == b.displayId && a.pkg == b.pkg && a.activity == b.activity &&
            a.widthPx == b.widthPx && a.heightPx == b.heightPx && a.elements == b.elements &&
            a.structuralHash == b.structuralHash && b.focusedInput?.isPassword != true

    override fun close() = display.close()
}
