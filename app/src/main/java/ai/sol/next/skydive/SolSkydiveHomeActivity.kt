/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 *
 * Virtual-display launcher concept (recent apps + search + all-apps grid for instant live control)
 * inspired by Mika (https://github.com/wangzan101/mika, Apache-2.0).
 */

package ai.sol.next.skydive

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SkydiveVirtualCore
import ai.sol.next.os.SolOsAccessibilityService
import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Executor

/** Persists recently launched virtual-screen apps so the virtual phone launcher surfaces them first. */
internal object SolSkydiveRecentApps {
    private const val PREFS = "sol_skydive_recent_apps"
    private const val KEY_PKGS = "recent_pkgs"
    private const val MAX_RECENTS = 8

    fun record(context: Context, pkg: String) {
        val clean = pkg.trim()
        if (clean.isEmpty() || clean == context.packageName) return
        val list = load(context).toMutableList()
        list.removeAll { it.equals(clean, ignoreCase = true) }
        list.add(0, clean)
        val trimmed = list.take(MAX_RECENTS)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PKGS, trimmed.joinToString("\n"))
            .apply()
    }

    fun load(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PKGS, "")
            .orEmpty()
        return raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_RECENTS).toList()
    }
}

/**
 * Lightweight Virtual Phone Home Launcher rendered directly INSIDE Codex Go's Virtual Display.
 *
 * Gives BOTH non-ChatGPT models (DeepSeek / free credit / Gemini / Claude / Qwen / Ollama) and
 * ChatGPT Official Skydive an instant, rich, tactile phone desktop the moment live Skydive starts
 * (zero blank black screen!), complete with:
 * - Instant Chinese/English app search (`EditText` with native Accessibility labels)
 * - "最近用过" recent virtual-screen apps bar
 * - Full 4-column installed apps grid clickable by BOTH human touch takeover AND AI taps
 */
class SolSkydiveHomeActivity : Activity() {

    companion object {
        const val COMPONENT_NAME = "ai.sol.next/.skydive.SolSkydiveHomeActivity"
        const val EXTRA_FOCUS_SEARCH = "focus_search"

        private val POPULAR_PRIORITY = listOf(
            "com.tencent.mm",
            "com.taobao.taobao",
            "com.ss.android.ugc.aweme",
            "com.sankuai.meituan",
            "com.eg.android.AlipayGphone",
            "com.xingin.xhs",
            "com.autonavi.minimap",
            "tv.danmaku.bili",
            "com.jingdong.app.mall",
            "com.xunmeng.pinduoduo",
            "com.tencent.mobileqq",
            "com.android.chrome",
            "com.google.android.youtube",
            "com.android.settings",
        )

        @Volatile
        private var cachedApps: List<AppEntry>? = null

        internal fun resolveCachedPackage(query: String): String? {
            val key = query.trim().lowercase(Locale.ROOT)
            if (key.length < 2) return null
            val entries = cachedApps.orEmpty()
            if (entries.isEmpty()) return null
            val exact = entries.filter { entry ->
                entry.label.trim().lowercase(Locale.ROOT) == key ||
                    entry.pkg.lowercase(Locale.ROOT) == key ||
                    entry.aliases.contains(key)
            }
            if (exact.size == 1) return exact.first().pkg
            if (exact.size > 1) return null
            val prefix = entries.filter { it.label.trim().lowercase(Locale.ROOT).startsWith(key) }
            if (prefix.size == 1) return prefix.first().pkg
            if (key.length >= 3) {
                val contains = entries.filter { it.label.trim().lowercase(Locale.ROOT).contains(key) }
                if (contains.size == 1) return contains.first().pkg
            }
            return null
        }
    }

    private data class AppEntry(
        val pkg: String,
        val label: String,
        val iconState: Drawable.ConstantState?,
        val searchKey: String,
        val aliases: Set<String>,
    )

    private val appScanExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "skydive-app-catalog").apply { isDaemon = true }
    }
    private val appLoadCoordinator = SkydiveAppLoadCoordinator<List<AppEntry>>(
        worker = appScanExecutor,
        ui = Executor { task -> Handler(Looper.getMainLooper()).post(task) },
    )

    private var allApps: List<AppEntry> = emptyList()
    private var filteredApps: List<AppEntry> = emptyList()
    private lateinit var searchBox: EditText
    private lateinit var recentSection: LinearLayout
    private lateinit var recentRow: LinearLayout
    private lateinit var gridAdapter: AppGridAdapter
    private var density = 2f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density.coerceAtLeast(1f)
        window.statusBarColor = Color.parseColor("#0F131A")
        window.navigationBarColor = Color.parseColor("#0F131A")
        buildUi()
        reloadApps()
        if (intent?.getBooleanExtra(EXTRA_FOCUS_SEARCH, false) == true) {
            searchBox.requestFocus()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        reloadApps()
        if (intent?.getBooleanExtra(EXTRA_FOCUS_SEARCH, false) == true) {
            searchBox.setText("")
            searchBox.requestFocus()
        }
    }

    override fun onResume() {
        super.onResume()
        renderRecents()
    }

    override fun onDestroy() {
        appLoadCoordinator.close()
        appScanExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F131A"))
            setPadding(dp(14), dp(18), dp(14), dp(12))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(10))
        }
        val title = TextView(this).apply {
            text = "codex go · 虚拟手机桌面"
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val subtitle = TextView(this).apply {
            text = "点击或语音打开任意应用"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        headerRow.addView(title)
        headerRow.addView(subtitle)
        root.addView(headerRow)

        val searchBg = GradientDrawable().apply {
            setColor(Color.parseColor("#1C222E"))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.parseColor("#2B3445"))
        }
        searchBox = EditText(this).apply {
            hint = "搜索 App（支持中/英文名称）"
            setHintTextColor(Color.parseColor("#7C889C"))
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            background = searchBg
            setPadding(dp(14), dp(10), dp(14), dp(10))
            contentDescription = "搜索应用"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    applyFilter(s?.toString().orEmpty())
                }
            })
        }
        root.addView(searchBox)

        recentSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val recentTitle = TextView(this).apply {
            text = "最近使用"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, 0, dp(6))
        }
        val recentScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        recentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recentScroll.addView(recentRow)
        recentSection.addView(recentTitle)
        recentSection.addView(recentScroll)
        root.addView(recentSection)

        val allTitle = TextView(this).apply {
            text = "全部应用"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), 0, 0, dp(8))
        }
        root.addView(allTitle)

        gridAdapter = AppGridAdapter()
        val grid = GridView(this).apply {
            numColumns = 4
            horizontalSpacing = dp(8)
            verticalSpacing = dp(12)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isVerticalScrollBarEnabled = false
            adapter = gridAdapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            setOnItemClickListener { _, _, position, _ ->
                filteredApps.getOrNull(position)?.let { launchApp(it) }
            }
        }
        root.addView(grid)
        setContentView(root)
    }

    private fun reloadApps() {
        cachedApps?.let(::installApps)
        appLoadCoordinator.request(::scanApps) { entries ->
            cachedApps = entries
            installApps(entries)
        }
    }

    private fun scanApps(): List<AppEntry> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, PackageManager.MATCH_ALL) }.getOrDefault(emptyList())
        val seen = HashSet<String>(resolved.size)
        val entries = ArrayList<AppEntry>(resolved.size)
        val aliasByPkg = SkydiveVirtualCore.FAST_APP_ALIASES
            .groupBy({ it.second }, { it.first })
            .mapValues { it.value.joinToString(" ").lowercase(Locale.ROOT) }
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == packageName || !seen.add(pkg)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull().orEmpty().ifBlank { pkg }
            val iconState = runCatching { ri.loadIcon(pm)?.constantState }.getOrNull()
            val aliases = aliasByPkg[pkg].orEmpty()
            val key = "${label.lowercase(Locale.ROOT)} ${pkg.lowercase(Locale.ROOT)} $aliases"
            entries += AppEntry(pkg = pkg, label = label, iconState = iconState, searchKey = key, aliases = aliases.split(' ').toSet())
        }
        val priorityIndex = POPULAR_PRIORITY.withIndex().associate { it.value to it.index }
        return entries.sortedWith(
            compareBy<AppEntry>({ priorityIndex[it.pkg] ?: Int.MAX_VALUE }, { it.label.lowercase(Locale.ROOT) }),
        )
    }

    private fun installApps(entries: List<AppEntry>) {
        if (isFinishing || isDestroyed) return
        allApps = entries
        applyFilter(searchBox.text?.toString().orEmpty())
        renderRecents()
    }

    private fun applyFilter(rawQuery: String) {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        filteredApps = if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter { it.searchKey.contains(q) }
        }
        gridAdapter.notifyDataSetChanged()
    }

    private fun renderRecents() {
        val recentPkgs = SolSkydiveRecentApps.load(this)
        val byPkg = allApps.associateBy { it.pkg }
        val items = recentPkgs.mapNotNull { byPkg[it] }
        recentRow.removeAllViews()
        if (items.isEmpty()) {
            recentSection.visibility = View.GONE
            return
        }
        recentSection.visibility = View.VISIBLE
        for (entry in items) {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                contentDescription = entry.label
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1C2432"))
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), Color.parseColor("#2B364B"))
                }
                setPadding(dp(8), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(8) }
                setOnClickListener { launchApp(entry) }
            }
            val iv = ImageView(this).apply {
                setImageDrawable(entry.iconState?.newDrawable(resources)?.mutate())
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(6) }
            }
            val tv = TextView(this).apply {
                text = entry.label
                setTextColor(Color.parseColor("#F1F5F9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            chip.addView(iv)
            chip.addView(tv)
            recentRow.addView(chip)
        }
    }

    private fun launchApp(entry: AppEntry) {
        val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
        if (d0Fg.equals(entry.pkg, ignoreCase = true)) {
            Toast.makeText(this, "「${entry.label}」正在主屏前台使用，请先切回桌面再在虚拟屏打开", Toast.LENGTH_SHORT).show()
            return
        }
        SolSkydiveRecentApps.record(this, entry.pkg)
        val targetDisplayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.displayId ?: Display.DEFAULT_DISPLAY
        } else {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.displayId ?: Display.DEFAULT_DISPLAY
        }
        val solApp = application as? SolNextApp
        if (targetDisplayId > Display.DEFAULT_DISPLAY && solApp != null && solApp.bgHelper.connected.value) {
            Thread {
                runCatching {
                    val shell = solApp.bgHelper.currentShell()
                    val started = shell?.startAppOnDisplay(targetDisplayId, entry.pkg) == true
                    if (!started) {
                        launchDirectOnDisplay(entry.pkg, targetDisplayId)
                    }
                }
            }.start()
        } else {
            launchDirectOnDisplay(entry.pkg, targetDisplayId)
        }
    }

    private fun launchDirectOnDisplay(pkg: String, displayId: Int) {
        val launch = packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && displayId > Display.DEFAULT_DISPLAY) {
                val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                startActivity(launch, opts.toBundle())
            } else {
                startActivity(launch)
            }
        }
    }

    private inner class AppGridAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredApps.size
        override fun getItem(position: Int): Any = filteredApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val entry = filteredApps[position]
            val cell = (convertView as? LinearLayout) ?: LinearLayout(this@SolSkydiveHomeActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#161B24"))
                    cornerRadius = dp(14).toFloat()
                }
                val iconView = ImageView(this@SolSkydiveHomeActivity).apply {
                    id = android.R.id.icon
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                        bottomMargin = dp(6)
                    }
                }
                val labelView = TextView(this@SolSkydiveHomeActivity).apply {
                    id = android.R.id.text1
                    setTextColor(Color.parseColor("#E2E8F0"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(iconView)
                addView(labelView)
            }
            cell.contentDescription = entry.label
            cell.findViewById<ImageView>(android.R.id.icon)
                ?.setImageDrawable(entry.iconState?.newDrawable(resources)?.mutate())
            cell.findViewById<TextView>(android.R.id.text1)?.text = entry.label
            return cell
        }
    }
}
