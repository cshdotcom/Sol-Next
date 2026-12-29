// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.mobilePromptBlocked
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.webkit.WebView
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
internal data class HomeNotice(
    val id: String, val title: String, val zh: String, val en: String,
    val start: String, val end: String,
) {
    val startsAt get() = Instant.parse(start).toEpochMilli()
    val expiresAt get() = Instant.parse(end).toEpochMilli()
}

@Serializable
internal data class AnnouncementFeed(val schema: Int, val notices: List<HomeNotice>) {
    fun next(now: Long, dismissed: (String) -> Boolean) =
        notices.firstOrNull { now in it.startsAt until it.expiresAt && !dismissed(it.id) }

    companion object {
        const val MAX_BYTES = 16_384L
        private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")
        fun parse(text: String): AnnouncementFeed {
            require(text.toByteArray().size <= MAX_BYTES)
            val feed = Json.decodeFromString<AnnouncementFeed>(text)
            require(feed.schema == 1 && feed.notices.size <= 8)
            val ids = mutableSetOf<String>()
            for (n in feed.notices) {
                require(n.id.matches(idPattern) && ids.add(n.id))
                require(n.startsAt < n.expiresAt)
                require(n.title.isNotBlank() && n.title.length <= 100)
                for (body in listOf(n.zh, n.en)) require(body.isNotBlank() && body.length <= 2000)
            }
            // Older installs can still have a valid copy cached when they upgrade offline.
            return feed.copy(notices = feed.notices.filterNot { it.id == "model_recovery_20261226" })
        }
    }
}

// Public text only. No account, device ID, read receipt, URL action or shared cookies.
private object AnnouncementSource {
    private const val URL = "https://dl.solnext.app/fast/announcements.json"
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    }
    private var refreshAfter = 0L

    // Called on IO. Throttle re-entry from e.g. opening/closing the keyboard.
    @Synchronized
    fun load(app: SolNextApp, prefs: SharedPreferences): AnnouncementFeed {
        val now = SystemClock.elapsedRealtime()
        if (now >= refreshAfter) {
            refreshAfter = now + 30_000
            try {
                val request = Request.Builder().url(URL).header("Cache-Control", "no-cache").build()
                client.newCall(request).execute().use { response ->
                    check(response.code == 200)
                    val source = checkNotNull(response.body).source()
                    check(!source.request(AnnouncementFeed.MAX_BYTES + 1))
                    val json = source.readUtf8()
                    val feed = AnnouncementFeed.parse(json)
                    // A valid empty list revokes all notices, including the packaged fallback.
                    if (prefs.getString("feed", null) != json) prefs.edit().putString("feed", json).apply()
                    return feed
                }
            } catch (_: Exception) {
                // An unavailable or malformed feed must never block startup.
            }
        }
        val saved = prefs.getString("feed", null)
        return runCatching {
            AnnouncementFeed.parse(saved ?: app.assets.open("initial-announcements.json").bufferedReader().use { it.readText() })
        }.getOrElse { AnnouncementFeed(1, emptyList()) }
    }
}

@Composable
internal fun HomeAnnouncements(app: SolNextApp, signedIn: Boolean, web: WebView? = null) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (lifecycle != Lifecycle.State.RESUMED || WindowInsets.ime.getBottom(LocalDensity.current) > 0) return
    val prefs = remember(app) { app.getSharedPreferences("service_notices", Context.MODE_PRIVATE) }
    var notice by remember { mutableStateOf<HomeNotice?>(null) }
    LaunchedEffect(prefs) {
        while (true) {
            val feed = withContext(Dispatchers.IO) { AnnouncementSource.load(app, prefs) }
            val now = System.currentTimeMillis()
            notice = feed.next(now) { prefs.getBoolean("dismissed_" + it, false) }
            val boundary = feed.notices.flatMap { listOf(it.startsAt, it.expiresAt) }
                .filter { it > now }.minOrNull()
            delay(minOf(60_000L, boundary?.minus(now) ?: 60_000L))
        }
    }
    val item = notice ?: return
    // Do not initialize account or workspace services on the login screen.
    if (signedIn) {
        val ota by app.otaManager.state.collectAsState()
        val passcode by app.auth.pendingPasscodeBackup.collectAsState()
        val frame by app.frameApproval.preview.collectAsState()
        if (ota.shouldShowPopup || !passcode.isNullOrBlank() || frame != null || mobilePromptBlocked(app)) return
        val idle by produceState(false, web, item.id) {
            while (!app.otaManager.rendererIdle(web)) delay(5_000)
            value = true
        }
        if (!idle) return
    }
    fun dismiss() {
        prefs.edit().putBoolean("dismissed_" + item.id, true).apply()
        notice = null
    }
    key(item.id) {
        AlertDialog(
            modifier = Modifier.testTag("home-announcement"),
            onDismissRequest = ::dismiss,
            text = {
                androidx.compose.foundation.layout.Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(item.title, style = androidx.compose.material3.MaterialTheme.typography.titleLarge)
                    Text("\n" + item.zh + "\n\n" + item.en)
                }
            },
            confirmButton = { TextButton(onClick = ::dismiss) { Text("知道了 / Got it") } },
        )
    }
}
