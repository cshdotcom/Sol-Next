/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.BuildConfig
import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.canvas.SolTab
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.personal.SolAgentPersonaStore
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Sol Next Material 3 Navigation Drawer:
 * - Adaptive pure white (`#FFFFFF`) light / `#141517` dark native `ModalDrawerSheet`
 * - Top header: Original `SolOrbitLogoMark` + `Sol Next` + Search toggle + Close button
 * - Soft rounded pill: `[✎] 发起新对话`
 * - Clean minimal primary items: `⊞ 库` · `◷ 已安排` · `◇ 智能体` · `··· 更多`
 * - `记忆与知识 ⌄` + `+ 打开记忆与知识图谱`
 * - `全部 ⌄` + filter icon -> clean conversation history rows with `⋮` menu on right
 * - Sticky bottom footer: Original Orbit Avatar + Account / active model + Settings gear button
 */
@Composable
fun SolOrbitNavDrawer(
    isDark: Boolean,
    mode: SolOrbitMode,
    activeTab: SolTab,
    activeModelName: String,
    currentAccount: SolAccountAuthManager.SolUserAccount?,
    threads: List<SolConversationStore.ConversationThread>,
    activeThreadId: String,
    agents: List<SolAgentPersonaStore.SolAgentPersona>,
    archivedReportCount: Int,
    virtualScreenActive: Boolean,
    taskRunning: Boolean,
    notificationReadoutEnabled: Boolean,
    activeRoutineCount: Int,
    onCloseDrawer: () -> Unit,
    onOpenLogin: () -> Unit,
    onSelectMode: (SolOrbitMode) -> Unit,
    onNewChat: () -> Unit,
    onOpenLibrary: () -> Unit,
    onSelectTab: (SolTab) -> Unit,
    onOpenVirtualScreen: () -> Unit,
    onOpenOrbitVoice: () -> Unit,
    onToggleNotificationReadout: () -> Unit,
    onOpenAutomations: () -> Unit,
    onOpenOpenMedia: () -> Unit = {},
    onOpenOpenMap: () -> Unit = {},
    onOpenOfficeWps: () -> Unit = {},
    onOpenCarDriving: () -> Unit = {},
    onOpenBluetoothHeadset: () -> Unit = {},
    onOpenBatteryHealth: () -> Unit = {},
    onOpenEssentialApps: () -> Unit = {},
    onOpenThemeStudio: () -> Unit = {},
    onLaunchGem: (SolAgentPersonaStore.SolAgentPersona) -> Unit,
    onSelectThread: (String) -> Unit,
    onRequestDeleteThread: (SolConversationStore.ConversationThread) -> Unit,
) {
    val palette = rememberOrbitPalette(isDark)
    val focusManager = LocalFocusManager.current
    val searchFocusRequester = remember { FocusRequester() }
    var searchQuery by remember { mutableStateOf("") }
    var moreExpanded by remember { mutableStateOf(false) }
    var memorySectionExpanded by remember { mutableStateOf(true) }
    var threadFilterMode by remember { mutableStateOf("all") } // "all" | "task" | "chat"

    val filteredThreads = remember(threads, searchQuery, threadFilterMode) {
        val q = searchQuery.trim().lowercase()
        threads.filter { th ->
            val matchQuery = q.isEmpty() ||
                th.title.lowercase().contains(q) ||
                th.turns.any { t -> t.intentText.lowercase().contains(q) || t.replyText.lowercase().contains(q) }
            val hasTask = th.turns.any { it.logs.isNotEmpty() }
            val matchFilter = when (threadFilterMode) {
                "task" -> hasTask
                "chat" -> !hasTask
                else -> true
            }
            matchQuery && matchFilter
        }
    }

    ModalDrawerSheet(
        drawerContainerColor = palette.drawerBg,
        drawerContentColor = palette.ink,
        drawerShape = RoundedCornerShape(topEnd = 0.dp, bottomEnd = 0.dp),
        modifier = Modifier
            .fillMaxWidth(0.82f)
            .widthIn(max = 324.dp)
            .testTag("sol-orbit-drawer"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            val hairlineColor = palette.ink.copy(alpha = if (palette.isDark) 0.10f else 0.07f)

            // 1. Drawer Top Brand Header: [3D Spirit Fox Logo 38dp] Sol Next + version   [🔍] [✕]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SolOrbitLogoMark(size = 38.dp)
                Spacer(Modifier.width(12.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = "Sol Next",
                        style = SolType.Title.copy(
                            fontSize = 18.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp,
                        ),
                        color = palette.ink,
                        maxLines = 1,
                    )
                    Text(
                        text = "v${BuildConfig.VERSION_NAME}",
                        style = SolType.Micro.copy(
                            fontSize = 11.5.sp,
                            fontFeatureSettings = "tnum",
                        ),
                        color = palette.ink3,
                        maxLines = 1,
                    )
                }
                IconButton(
                    onClick = {
                        if (searchQuery.isNotEmpty()) {
                            searchQuery = ""
                            focusManager.clearFocus()
                        } else {
                            runCatching { searchFocusRequester.requestFocus() }
                        }
                    },
                    modifier = Modifier
                        .size(36.dp)
                        .semantics { contentDescription = "定位搜索历史对话" },
                ) {
                    OrbitIcon(OrbitIconKind.SEARCH, palette.ink2, 18.dp)
                }
                IconButton(
                    onClick = onCloseDrawer,
                    modifier = Modifier
                        .size(36.dp)
                        .semantics { contentDescription = "关闭侧边栏" },
                ) {
                    OrbitIcon(OrbitIconKind.CLOSE, palette.ink2, 18.dp)
                }
            }

            Spacer(Modifier.height(10.dp))

            // Always-visible Real-Time Conversation Search Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.drawerPillBg)
                    .border(0.5.dp, hairlineColor, RoundedCornerShape(14.dp))
                    .padding(horizontal = 13.dp, vertical = 10.dp)
                    .testTag("orbit-drawer-search"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OrbitIcon(OrbitIconKind.SEARCH, palette.ink3, 15.dp)
                Box(Modifier.weight(1f)) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "搜索历史对话或任务内容…",
                            style = SolType.Body.copy(fontSize = 13.5.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = SolType.Body.copy(fontSize = 13.5.sp, color = palette.ink),
                        cursorBrush = SolidColor(palette.blue),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(searchFocusRequester),
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .clickable { searchQuery = "" }
                            .semantics { contentDescription = "清空搜索关键词" },
                        contentAlignment = Alignment.Center,
                    ) {
                        OrbitIcon(OrbitIconKind.CLOSE, palette.ink3, 13.dp)
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // 2. Clean Action Row: `[✎] 发起新对话`
            Surface(
                onClick = onNewChat,
                shape = RoundedCornerShape(14.dp),
                color = palette.drawerPillBg,
                border = BorderStroke(0.5.dp, hairlineColor),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .testTag("orbit-drawer-newchat"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OrbitIcon(OrbitIconKind.NEW_CHAT, palette.ink, 18.dp)
                    Text(
                        text = "发起新对话",
                        style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // 3. Scrollable Main Navigation + Memory/Gems + History List
            val isSearching = searchQuery.isNotBlank()
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (!isSearching) {
                    // Primary navigation items: `库 / 已安排 / 智能体 / 更多`
                    item(key = "nav_library") {
                    OrbitDrawerRow(
                        palette = palette,
                        icon = OrbitIconKind.GRID_LIBRARY,
                        label = "库",
                        selected = false,
                        badge = if (archivedReportCount > 0) "$archivedReportCount" else null,
                        onClick = onOpenLibrary,
                    )
                }
                item(key = "nav_scheduled") {
                    OrbitDrawerRow(
                        palette = palette,
                        icon = OrbitIconKind.CLOCK,
                        label = "已安排",
                        selected = activeTab == SolTab.TASK_CENTER,
                        badge = if (activeRoutineCount > 0) "$activeRoutineCount" else null,
                        onClick = onOpenAutomations,
                    )
                }
                item(key = "nav_gems") {
                    OrbitDrawerRow(
                        palette = palette,
                        icon = OrbitIconKind.GEM,
                        label = "智能体",
                        selected = activeTab == SolTab.AGENTS,
                        badge = null,
                        onClick = { onSelectTab(SolTab.AGENTS) },
                    )
                }
                item(key = "nav_app_settings") {
                    OrbitDrawerRow(
                        palette = palette,
                        icon = OrbitIconKind.SETTINGS,
                        label = "应用设置",
                        selected = activeTab == SolTab.SETTINGS,
                        badge = null,
                        onClick = { onSelectTab(SolTab.SETTINGS) },
                    )
                }
                item(key = "nav_more") {
                    OrbitDrawerRow(
                        palette = palette,
                        icon = OrbitIconKind.MORE_HORIZ,
                        label = if (moreExpanded) "收起更多" else "更多",
                        selected = false,
                        badge = null,
                        onClick = { moreExpanded = !moreExpanded },
                    )
                }

                // Expandable `更多` capabilities
                if (moreExpanded) {
                    item(key = "more_vscreen") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.VIRTUAL_PHONE,
                            label = "后台虚拟屏",
                            selected = mode == SolOrbitMode.TASK,
                            badge = if (virtualScreenActive) "运行中" else null,
                            badgeGreen = virtualScreenActive,
                            onClick = onOpenVirtualScreen,
                        )
                    }
                    item(key = "more_live") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.MIC,
                            label = "超感实时语音",
                            selected = activeTab == SolTab.VOICE_LIVE,
                            badge = "多语同传",
                            onClick = onOpenOrbitVoice,
                        )
                    }
                    item(key = "more_notify_readout") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.SPEAKER,
                            label = "通知语音朗读",
                            selected = notificationReadoutEnabled,
                            badge = if (notificationReadoutEnabled) "已开启" else "开车·免看",
                            badgeGreen = notificationReadoutEnabled,
                            onClick = onToggleNotificationReadout,
                        )
                    }
                    item(key = "more_call") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.PHONE_CALL,
                            label = "AI 智能电话",
                            selected = activeTab == SolTab.CALL,
                            badge = "语音",
                            onClick = { onSelectTab(SolTab.CALL) },
                        )
                    }
                    item(key = "more_tasks") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.LAYERS,
                            label = "任务中心",
                            selected = activeTab == SolTab.TASK_CENTER,
                            badge = if (taskRunning) "执行中" else null,
                            badgeGreen = taskRunning,
                            onClick = { onSelectTab(SolTab.TASK_CENTER) },
                        )
                    }
                    item(key = "more_toolbox") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.TOOLS,
                            label = "前沿工具箱",
                            selected = activeTab == SolTab.TOOLBOX,
                            badge = null,
                            onClick = { onSelectTab(SolTab.TOOLBOX) },
                        )
                    }
                    item(key = "more_open_media") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.PLAY,
                            label = "Hi-Res 影音中心",
                            selected = false,
                            badge = "64-bit DSP",
                            onClick = onOpenOpenMedia,
                        )
                    }
                    item(key = "more_open_map") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.SEARCH,
                            label = "Sol 离线地图导航",
                            selected = false,
                            badge = "离线引擎",
                            onClick = onOpenOpenMap,
                        )
                    }
                    item(key = "more_open_office") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.FILE,
                            label = "Sol 文档与表格工坊",
                            selected = false,
                            badge = "48函数",
                            onClick = onOpenOfficeWps,
                        )
                    }
                    item(key = "more_car_auto") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.MIC,
                            label = "多协议车机投屏与驾驶舱",
                            selected = false,
                            badge = "无线/双C",
                            onClick = onOpenCarDriving,
                        )
                    }
                    item(key = "more_bluetooth_headset") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.SPEAKER,
                            label = "蓝牙耳机中心",
                            selected = false,
                            badge = "Hi-Res",
                            onClick = onOpenBluetoothHeadset,
                        )
                    }
                    item(key = "more_battery_health") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.BRAIN,
                            label = "电池健康诊断",
                            selected = false,
                            badge = "卡尔曼",
                            onClick = onOpenBatteryHealth,
                        )
                    }
                    item(key = "more_essential_apps") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.PHONE_CALL,
                            label = "拨号盘与系统工具",
                            selected = false,
                            badge = "8合1",
                            onClick = onOpenEssentialApps,
                        )
                    }
                    item(key = "more_theme_studio") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.GEM,
                            label = "美学与光学主题工坊",
                            selected = false,
                            badge = "12套原创",
                            onClick = onOpenThemeStudio,
                        )
                    }
                }

                // Section: `记忆与知识 ⌄`
                item(key = "sec_memory_header") {
                    Column(modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = hairlineColor,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { memorySectionExpanded = !memorySectionExpanded }
                                .padding(start = 12.dp, end = 8.dp, top = 14.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "记忆与知识",
                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink3,
                            )
                            OrbitIcon(
                                kind = if (memorySectionExpanded) OrbitIconKind.CHEVRON_DOWN else OrbitIconKind.CHEVRON_RIGHT,
                                tint = palette.ink3,
                                size = 13.dp,
                            )
                        }
                    }
                }

                if (memorySectionExpanded) {
                    item(key = "sec_memory_open") {
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.PLUS,
                            label = "打开记忆与知识图谱",
                            selected = activeTab == SolTab.MEMORY,
                            badge = null,
                            onClick = { onSelectTab(SolTab.MEMORY) },
                        )
                    }
                    items(agents.take(2), key = { "drawer_gem_${it.id}" }) { gem ->
                        OrbitDrawerRow(
                            palette = palette,
                            icon = OrbitIconKind.GEM,
                            label = gem.name,
                            selected = false,
                            badge = null,
                            onClick = { onLaunchGem(gem) },
                        )
                    }
                }
                }

                // Section: `全部 ⌄` + Filter Funnel
                item(key = "sec_all_header") {
                    Column(modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) {
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = hairlineColor,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 4.dp, top = 12.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        threadFilterMode = when (threadFilterMode) {
                                            "all" -> "task"
                                            "task" -> "chat"
                                            else -> "all"
                                        }
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = when (threadFilterMode) {
                                        "task" -> "仅任务"
                                        "chat" -> "仅对话"
                                        else -> "全部对话"
                                    },
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink3,
                                )
                                OrbitIcon(OrbitIconKind.CHEVRON_DOWN, palette.ink3, 13.dp)
                            }
                            Spacer(Modifier.weight(1f))
                            IconButton(
                                onClick = {
                                    threadFilterMode = if (threadFilterMode == "all") "task" else "all"
                                },
                                modifier = Modifier
                                    .size(32.dp)
                                    .semantics { contentDescription = "按类型筛选历史对话" },
                            ) {
                                OrbitIcon(
                                    OrbitIconKind.FILTER,
                                    if (threadFilterMode == "all") palette.ink3 else palette.blue,
                                    16.dp,
                                )
                            }
                        }
                    }
                }

                if (filteredThreads.isEmpty()) {
                    item(key = "empty_recent") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = when {
                                    searchQuery.isNotBlank() -> "未找到包含「${searchQuery.trim()}」的对话"
                                    threadFilterMode == "task" -> "暂无历史任务记录"
                                    threadFilterMode == "chat" -> "暂无纯对话记录"
                                    else -> "暂无历史对话"
                                },
                                style = SolType.Micro.copy(fontSize = 13.sp),
                                color = palette.ink3,
                            )
                            if (searchQuery.isNotBlank() || threadFilterMode != "all") {
                                TextButton(
                                    onClick = {
                                        searchQuery = ""
                                        threadFilterMode = "all"
                                    },
                                ) {
                                    Text("清空筛选条件", fontSize = 12.5.sp, color = palette.blue)
                                }
                            }
                        }
                    }
                } else {
                    items(filteredThreads, key = { "th_${it.id}" }) { th ->
                        val isActive = th.id == activeThreadId && (activeTab == SolTab.CHAT || activeTab == SolTab.TASKS)
                        val isTaskThread = remember(th.turns) { th.turns.any { it.logs.isNotEmpty() } }
                        var menuOpen by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isActive) palette.drawerActiveBg else Color.Transparent)
                                .clickable { onSelectThread(th.id) }
                                .padding(start = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (isTaskThread) {
                                OrbitIcon(
                                    kind = OrbitIconKind.VIRTUAL_PHONE,
                                    tint = if (isActive) palette.onBlueContainer else palette.blue,
                                    size = 14.dp,
                                )
                            }
                            Text(
                                text = th.title.ifBlank { "新对话" },
                                style = SolType.Body.copy(
                                    fontSize = 14.5.sp,
                                    fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                                ),
                                color = if (isActive) palette.onBlueContainer else palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Box {
                                IconButton(
                                    onClick = { menuOpen = true },
                                    modifier = Modifier
                                        .size(30.dp)
                                        .semantics { contentDescription = "对话操作菜单" },
                                ) {
                                    OrbitIcon(OrbitIconKind.MORE_VERT, palette.ink3, 15.dp)
                                }
                                DropdownMenu(
                                    expanded = menuOpen,
                                    onDismissRequest = { menuOpen = false },
                                    containerColor = palette.menuBg,
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("打开对话", fontSize = 14.sp, color = palette.ink) },
                                        onClick = { menuOpen = false; onSelectThread(th.id) },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("删除", fontSize = 14.sp, color = palette.red) },
                                        onClick = { menuOpen = false; onRequestDeleteThread(th) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(
                thickness = 0.5.dp,
                modifier = Modifier.padding(vertical = 10.dp),
                color = hairlineColor,
            )

            // 4. Sticky Footer: Account Management + Settings gear icon
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(onClick = onOpenLogin)
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                        .testTag("orbit-drawer-account"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(if (currentAccount != null) palette.blueContainer else palette.surface)
                            .border(0.5.dp, hairlineColor, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (currentAccount != null) {
                            Text(
                                text = currentAccount.avatarInitial.take(2),
                                style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                color = palette.onBlueContainer,
                            )
                        } else {
                            SolOrbitLogoMark(size = 26.dp)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = currentAccount?.displayName ?: "登录 / 注册账号",
                                style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Text(
                                text = if (currentAccount != null) "已登录" else "¥5 公益可选",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                color = if (currentAccount != null) palette.green else palette.ink2,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(
                                        if (currentAccount != null) palette.green.copy(alpha = 0.11f)
                                        else palette.ink.copy(alpha = if (palette.isDark) 0.08f else 0.05f),
                                    )
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = if (currentAccount != null) {
                                "${currentAccount.provider.label} · $activeModelName"
                            } else {
                                "可选 ¥5.00 公益额度或接入自有模型"
                            },
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Surface(
                    onClick = { onSelectTab(SolTab.SETTINGS) },
                    shape = CircleShape,
                    color = if (activeTab == SolTab.SETTINGS) palette.drawerActiveBg else palette.drawerPillBg,
                    border = BorderStroke(0.5.dp, hairlineColor),
                    modifier = Modifier
                        .size(36.dp)
                        .semantics { contentDescription = "应用设置" }
                        .testTag("orbit-drawer-settings"),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        OrbitIcon(
                            OrbitIconKind.SETTINGS,
                            if (activeTab == SolTab.SETTINGS) palette.onBlueContainer else palette.ink2,
                            17.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OrbitDrawerRow(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    label: String,
    selected: Boolean,
    badge: String?,
    badgeGreen: Boolean = false,
    onClick: () -> Unit,
) {
    val badgeBg = if (badgeGreen) {
        palette.green.copy(alpha = if (palette.isDark) 0.16f else 0.11f)
    } else {
        palette.ink.copy(alpha = if (palette.isDark) 0.08f else 0.05f)
    }
    NavigationDrawerItem(
        selected = selected,
        onClick = onClick,
        icon = {
            OrbitIcon(icon, if (selected) palette.onBlueContainer else palette.ink2, 18.dp)
        },
        label = {
            Text(
                text = label,
                style = SolType.Body.copy(
                    fontSize = 14.5.sp,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        badge = if (!badge.isNullOrBlank()) {
            {
                Text(
                    text = badge,
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = if (badgeGreen) palette.green else palette.ink3,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .background(badgeBg)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        } else null,
        shape = RoundedCornerShape(12.dp),
        colors = NavigationDrawerItemDefaults.colors(
            selectedContainerColor = palette.drawerActiveBg,
            unselectedContainerColor = Color.Transparent,
            selectedTextColor = palette.onBlueContainer,
            unselectedTextColor = palette.ink,
            selectedIconColor = palette.onBlueContainer,
            unselectedIconColor = palette.ink2,
        ),
        modifier = Modifier.height(46.dp),
    )
}
