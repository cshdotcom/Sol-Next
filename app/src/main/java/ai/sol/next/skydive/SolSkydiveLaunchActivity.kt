/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.SolI18n
import ai.sol.next.i18n.SolLabels
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.os.SolOsAccessibilityService
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Translucent helper Activity for:
 * 1. One-tap Official ChatGPT / Codex PKCE login via Chrome Custom Tabs + loopback callback;
 * 2. MediaProjection + Microphone consent and launching [SolOfficialSkydiveService].
 */
class SolSkydiveLaunchActivity : ComponentActivity() {

    companion object {
        const val ACTION_SIGN_IN = "ai.sol.next.skydive.SIGN_IN"
        const val ACTION_START = "ai.sol.next.skydive.START"
        const val ACTION_START_UNIVERSAL = "ai.sol.next.skydive.START_UNIVERSAL"
        const val ACTION_START_SMART = "ai.sol.next.skydive.START_SMART"
        const val EXTRA_SWITCH_WORKSPACE = "switch_workspace"
        const val EXTRA_TASK = "task"
        const val EXTRA_CAPTURE_SCREEN = "capture_screen"

        fun launchSignIn(context: Context, switchWorkspace: Boolean = false) {
            val intent = Intent(context, SolSkydiveLaunchActivity::class.java).apply {
                action = ACTION_SIGN_IN
                putExtra(EXTRA_SWITCH_WORKSPACE, switchWorkspace)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun launchSkydive(context: Context, task: String = "") {
            val intent = Intent(context, SolSkydiveLaunchActivity::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TASK, task)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        fun launchUniversalSkydive(context: Context, task: String = "", captureScreen: Boolean = true) {
            val intent = Intent(context, SolSkydiveLaunchActivity::class.java).apply {
                action = ACTION_START_UNIVERSAL
                putExtra(EXTRA_TASK, task)
                putExtra(EXTRA_CAPTURE_SCREEN, captureScreen)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private var pendingTask: String = ""
    private var launchUniversalMode: Boolean = false
    private var launchVirtualSmartMode: Boolean = false
    private var wantScreenCapture: Boolean = true
    @Volatile private var returnedToFront: CompletableDeferred<Unit>? = null
    @Volatile private var cancelPendingBrowser: (() -> Unit)? = null

    private val micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            proceedAfterMicPermission()
        } else {
            Toast.makeText(this, SolLabels.show("需要麦克风权限以启动实时语音操控模式"), Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (launchUniversalMode) {
            // For DeepSeek / Universal Skydive, screen capture enhances OCR/Vision on games & WebViews,
            // but declining still launches cleanly using live Accessibility Spatial Map + Cursor + Ink + IME!
            startUniversalService(if (result.resultCode == Activity.RESULT_OK) data else null)
        } else {
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                val svc = Intent(this, SolOfficialSkydiveService::class.java).apply {
                    putExtra(SolOfficialSkydiveService.EXTRA_PROJECTION, data)
                    putExtra(SolOfficialSkydiveService.EXTRA_TASK, pendingTask)
                }
                startForegroundService(svc)
            } else {
                Toast.makeText(this, SolLabels.show("已取消屏幕共享授权"), Toast.LENGTH_SHORT).show()
            }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.data?.scheme == SolOpenAiPkceLogin.RETURN_SCHEME) {
            returnedToFront?.complete(Unit)
            return
        }
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        returnedToFront?.complete(Unit)
    }

    private fun message(zh: String, en: String): String {
        val lang = SolI18n.resolveForContext(this, (application as? SolNextApp)?.settings?.appLanguage?.value)
        return SolZeroBlindspotLocalizer.tr(lang, zh, en)
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_SIGN_IN -> beginPkceSignIn(intent.getBooleanExtra(EXTRA_SWITCH_WORKSPACE, false))
            ACTION_START -> beginOfficialSkydiveSession(intent.getStringExtra(EXTRA_TASK).orEmpty())
            ACTION_START_UNIVERSAL -> beginUniversalSkydiveSession(
                task = intent.getStringExtra(EXTRA_TASK).orEmpty(),
                captureScreen = intent.getBooleanExtra(EXTRA_CAPTURE_SCREEN, true),
            )
            ACTION_START_SMART -> {
                // Quick Settings Tile / Home Widget smart entry:
                // Official ChatGPT sign-in -> Official Native Skydive on Virtual Screen by default;
                // All other models (DeepSeek, BYOK, local) -> Universal Skydive on Virtual Screen!
                val solApp = application as? SolNextApp
                if (solApp != null && solApp.bgHelper.connected.value) {
                    launchVirtualSmartMode = true
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        startSmartVirtualSkydiveAndFinish()
                    } else {
                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                } else {
                    launchVirtualSmartMode = false
                    if (solApp != null && solApp.settings.usesCodexSubscription(solApp.auth.account.value?.uid.orEmpty())) {
                        beginOfficialSkydiveSession(task = "")
                    } else {
                        beginUniversalSkydiveSession(task = "", captureScreen = true)
                    }
                }
            }
            else -> {
                if (intent?.data?.scheme == SolOpenAiPkceLogin.RETURN_SCHEME) {
                    returnedToFront?.complete(Unit)
                } else {
                    finish()
                }
            }
        }
    }

    private fun beginPkceSignIn(switching: Boolean) {
        lifecycleScope.launch {
            try {
                // Do not stop any active Skydive session before login succeeds so cancelling keeps it alive.
                val (login, capturedOwner, previousWorkspaceId) = withContext(Dispatchers.IO) {
                    val pkce = SolOpenAiPkceLogin(this@SolSkydiveLaunchActivity)
                    val owner = SolOpenAiPkceLogin.currentOwnerId(this@SolSkydiveLaunchActivity)
                    val prevWs = pkce.currentWorkspaceId()
                    Triple(pkce, owner, prevWs)
                }
                val credentials = login.login(
                    switching = switching,
                    openBrowser = { uri, cancel ->
                        cancelPendingBrowser = cancel
                        withContext(Dispatchers.Main) { openCustomTabOrBrowser(uri) }
                    },
                    awaitReturn = {
                        val gate = CompletableDeferred<Unit>().also { returnedToFront = it }
                        val focused = withContext(Dispatchers.Main) { hasWindowFocus() }
                        if (focused) gate.complete(Unit)
                        withTimeoutOrNull(8_000L) { gate.await() }
                    },
                )
                val app = application as? ai.sol.next.SolNextApp
                if (!switching && app != null && app.auth.account.value?.uid == capturedOwner &&
                    ai.sol.next.os.SolPermissionBootstrap.mobileChatModel(app).isBlank()) {
                    app.selectCodexSubscription(capturedOwner)
                }
                val newWorkspaceId = credentials.accountId
                val syncResult = SolOpenAiPkceLogin.lastAuthSyncResult.value?.takeIf { it.ownerId == capturedOwner }
                val syncPartialFailed = syncResult != null && !syncResult.allSucceeded
                val workspaceChanged = switching || (previousWorkspaceId != null && newWorkspaceId != previousWorkspaceId)
                val wasSkydiveActive = SolOfficialSkydiveService.state.value.let { it.active || it.connecting }
                val toastText = if (workspaceChanged && wasSkydiveActive) {
                    val autoReconnecting = SolOfficialSkydiveService.handleWorkspaceSwitched(this@SolSkydiveLaunchActivity)
                    when {
                        autoReconnecting && syncPartialFailed -> message(
                            "工作区已切换并正在重连 Skydive，但部分 Codex 目录同步失败，可在模型设置中重试同步",
                            "Workspace switched and reconnecting Skydive, but some Codex directories failed to sync. Retry in Model Settings.",
                        )
                        autoReconnecting -> message(
                            "工作区已切换，正在使用新工作区重连 Skydive",
                            "Workspace switched. Reconnecting Skydive with the new workspace.",
                        )
                        syncPartialFailed -> message(
                            "工作区已切换，请重新启动 Skydive 以应用新工作区；部分 Codex 目录同步失败，可在模型设置中重试同步",
                            "Workspace switched. Please restart Skydive to apply the new workspace. Some Codex directories failed to sync; retry in Model Settings.",
                        )
                        else -> message(
                            "工作区已切换，请重新启动 Skydive 以应用新工作区",
                            "Workspace switched. Please restart Skydive to apply the new workspace.",
                        )
                    }
                } else if (syncPartialFailed) {
                    message(
                        "官方登录已成功，但部分 Codex 目录同步失败，可在模型设置中重试同步",
                        "Official sign-in succeeded, but some Codex directories failed to sync. Retry in Model Settings.",
                    )
                } else {
                    message(
                        "ChatGPT 已登录",
                        "Signed in to ChatGPT",
                    )
                }
                Toast.makeText(
                    this@SolSkydiveLaunchActivity,
                    toastText,
                    if (syncPartialFailed || (workspaceChanged && wasSkydiveActive)) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
            } catch (_: SolOpenAiPkceLogin.Denied) {
                Toast.makeText(
                    this@SolSkydiveLaunchActivity,
                    SolLabels.show("已取消官方账号登录"),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (_: SolOpenAiPkceLogin.AccountChangedException) {
                Toast.makeText(
                    this@SolSkydiveLaunchActivity,
                    message(
                        "应用账号已切换，已中止本次官方账号同步",
                        "App account changed. Official sign-in sync was aborted.",
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@SolSkydiveLaunchActivity,
                    SolLabels.show(e.message?.takeIf { it.isNotBlank() } ?: "官方账号登录未完成"),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                cancelPendingBrowser = null
                finish()
            }
        }
    }

    private fun openCustomTabOrBrowser(uri: Uri): Boolean {
        val customOk = runCatching {
            CustomTabsIntent.Builder().build().launchUrl(this, uri)
            true
        }.getOrDefault(false)
        if (customOk) return true
        return runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            false
        }.getOrDefault(false)
    }

    private fun beginOfficialSkydiveSession(task: String) {
        launchUniversalMode = false
        launchVirtualSmartMode = false
        wantScreenCapture = true
        pendingTask = task
        lifecycleScope.launch {
            val hasAuth = withContext(Dispatchers.IO) {
                SolOpenAiPkceLogin.hasOfficialChatGptAuth(this@SolSkydiveLaunchActivity)
            }
            if (!hasAuth) {
                Toast.makeText(this@SolSkydiveLaunchActivity, SolLabels.show("请先完成 ChatGPT 官方账号登录"), Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            if (SolOsAccessibilityService.instance == null) {
                Toast.makeText(this@SolSkydiveLaunchActivity, SolLabels.show("请先开启 codex go 无障碍服务"), Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            if (task.isEmpty() && ContextCompat.checkSelfPermission(this@SolSkydiveLaunchActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                requestScreenCapture()
            }
        }
    }

    private fun beginUniversalSkydiveSession(task: String, captureScreen: Boolean) {
        launchUniversalMode = true
        wantScreenCapture = captureScreen
        pendingTask = task
        if (SolOsAccessibilityService.instance == null) {
            Toast.makeText(this, SolLabels.show("请先开启 codex go 无障碍服务"), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val nextApp = application as? SolNextApp
        if (nextApp == null || UniversalSkydiveModelSession(nextApp).open() == null) {
            Toast.makeText(this, SolLabels.show("请先配置可用的模型服务、自备密钥或本地模型"), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (task.isEmpty() && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            proceedAfterMicPermission()
        }
    }

    private fun startSmartVirtualSkydiveAndFinish() {
        lifecycleScope.launch {
            val hasAuth = withContext(Dispatchers.IO) {
                SolOpenAiPkceLogin.hasOfficialChatGptAuth(this@SolSkydiveLaunchActivity)
            }
            if (hasAuth) {
                SolOfficialSkydiveService.startOnVirtualScreen(this@SolSkydiveLaunchActivity)
            } else {
                SolUniversalSkydiveService.startOnVirtualScreen(this@SolSkydiveLaunchActivity)
            }
            finish()
        }
    }

    private fun proceedAfterMicPermission() {
        if (launchVirtualSmartMode) {
            startSmartVirtualSkydiveAndFinish()
            return
        }
        if (launchUniversalMode && !wantScreenCapture) {
            startUniversalService(null)
            finish()
            return
        }
        requestScreenCapture()
    }

    private fun startUniversalService(projection: Intent?) {
        val svc = Intent(this, SolUniversalSkydiveService::class.java).apply {
            if (projection != null) putExtra(SolUniversalSkydiveService.EXTRA_PROJECTION, projection)
            putExtra(SolUniversalSkydiveService.EXTRA_TASK, pendingTask)
        }
        startForegroundService(svc)
    }

    private fun requestScreenCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            if (launchUniversalMode) {
                startUniversalService(null)
            } else {
                Toast.makeText(this, SolLabels.show("当前系统不支持屏幕共享"), Toast.LENGTH_SHORT).show()
            }
            finish()
            return
        }
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    override fun onDestroy() {
        cancelPendingBrowser?.invoke()
        super.onDestroy()
    }
}
