/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.SolNextApp
import ai.sol.next.bridge.SolCodexExtensions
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
import java.io.File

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
            Toast.makeText(this, "需要麦克风权限以启动实时语音操控模式", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this, "已取消屏幕共享授权", Toast.LENGTH_SHORT).show()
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
                // Official ChatGPT sign-in -> Official Skydive on Virtual Screen by default;
                // All other models (DeepSeek, built-in free credit, BYOK) -> Universal Skydive on Virtual Screen!
                val solApp = application as? SolNextApp
                if (solApp != null && solApp.bgHelper.connected.value) {
                    launchVirtualSmartMode = true
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        startSmartVirtualSkydive()
                        finish()
                    } else {
                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                } else {
                    launchVirtualSmartMode = false
                    beginUniversalSkydiveSession(task = "", captureScreen = true)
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
        val login = SolOpenAiPkceLogin(this)
        val codexHome = resolveCodexHomeDir()
        lifecycleScope.launch {
            try {
                login.login(
                    switching = switching,
                    codexHomeToSync = codexHome,
                    openBrowser = { uri, cancel ->
                        cancelPendingBrowser = cancel
                        withContext(Dispatchers.Main) { openCustomTabOrBrowser(uri) }
                    },
                    awaitReturn = {
                        val gate = CompletableDeferred<Unit>().also { returnedToFront = it }
                        if (hasWindowFocus()) gate.complete(Unit)
                        withTimeoutOrNull(8_000L) { gate.await() }
                    },
                )
                Toast.makeText(this@SolSkydiveLaunchActivity, "官方账号登录成功", Toast.LENGTH_SHORT).show()
            } catch (_: SolOpenAiPkceLogin.Denied) {
                Toast.makeText(this@SolSkydiveLaunchActivity, "已取消官方账号登录", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@SolSkydiveLaunchActivity,
                    e.message ?: "官方账号登录未完成",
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

    private fun resolveCodexHomeDir(): File? {
        val app = application as? SolNextApp ?: return null
        return runCatching { SolCodexExtensions(app).runtimeHome() }.getOrNull()
    }

    private fun beginOfficialSkydiveSession(task: String) {
        launchUniversalMode = false
        launchVirtualSmartMode = false
        wantScreenCapture = true
        pendingTask = task
        if (!SolOpenAiPkceLogin.hasOfficialChatGptAuth(this)) {
            Toast.makeText(this, "请先点击「官方账号登录」", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (SolOsAccessibilityService.instance == null) {
            Toast.makeText(this, "请先开启 codex go 无障碍服务", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (task.isEmpty() && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestScreenCapture()
        }
    }

    private fun beginUniversalSkydiveSession(task: String, captureScreen: Boolean) {
        launchUniversalMode = true
        wantScreenCapture = captureScreen
        pendingTask = task
        if (SolOsAccessibilityService.instance == null) {
            Toast.makeText(this, "请先开启 codex go 无障碍服务", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val nextApp = application as? SolNextApp
        if (nextApp == null || UniversalSkydiveModelSession(nextApp).open() == null) {
            Toast.makeText(this, "请先选择可用的免费额度、托管模型、自备密钥或本地模型", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (task.isEmpty() && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            proceedAfterMicPermission()
        }
    }

    private fun startSmartVirtualSkydive() {
        if (SolOpenAiPkceLogin.hasOfficialChatGptAuth(this)) {
            SolOfficialSkydiveService.startOnVirtualScreen(this)
        } else {
            SolUniversalSkydiveService.startOnVirtualScreen(this)
        }
    }

    private fun proceedAfterMicPermission() {
        if (launchVirtualSmartMode) {
            startSmartVirtualSkydive()
            finish()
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
                Toast.makeText(this, "当前系统不支持屏幕共享", Toast.LENGTH_SHORT).show()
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
