/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Super-simple 1-tap configuration sheet for Sol Next's External Software API Bridge.
 * Designed so users running `gsh` / Go / WeChat voice forwarders / PC scripts / Tasker / OpenAI tools
 * can enable the API, copy one line of code, and start invoking Sol Next in 5 seconds.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolExternalApiSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val palette = rememberOrbitPalette(isDark)
    val scope = rememberCoroutineScope()
    val state by app.externalApi.state.collectAsState()

    var selectedSnippet by remember { mutableStateOf("curl") }
    var testStatus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { app.externalApi.refreshEndpoints() }
    }

    fun copyText(label: String, content: String) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, content))
            Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("外部软件调用接口"),
                        style = SolType.LargeTitle.copy(fontSize = 21.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("供手机本机与电脑其他软件（gsh / Go / 微信语音脚本 / OpenAI 工具）直接指挥 Sol"),
                        style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                        color = palette.ink2,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = if (state.running) palette.greenSoft else palette.surfaceHigh,
                    border = BorderStroke(0.8.dp, if (state.running) palette.green else palette.border),
                ) {
                    Text(
                        text = if (state.running) "运行中 :${state.port}" else "未开启",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (state.running) palette.green else palette.ink3,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }

            // Primary Toggles Card
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.surface,
                border = BorderStroke(0.9.dp, if (state.running) palette.green.copy(alpha = 0.5f) else palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(ai.sol.next.i18n.SolLabels.show("开启外部接口服务"), fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, color = palette.ink)
                            Text(ai.sol.next.i18n.SolLabels.show("支持 MCP、OpenAPI、HTTP REST、OpenAI 通用协议和 URL 深链"), fontSize = 12.sp, color = palette.ink3)
                        }
                        Switch(
                            checked = state.enabled,
                            onCheckedChange = { checked ->
                                scope.launch(Dispatchers.IO) {
                                    val msg = app.externalApi.setEnabled(checked)
                                    withContext(Dispatchers.Main) { testStatus = msg }
                                }
                            },
                        )
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(ai.sol.next.i18n.SolLabels.show("允许同局域网电脑调用"), fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = palette.ink)
                            Text(ai.sol.next.i18n.SolLabels.show("电脑端 Go / Python / curl / OpenAI 客户端用令牌即可直连"), fontSize = 12.sp, color = palette.ink3)
                        }
                        Switch(
                            checked = state.allowLan,
                            onCheckedChange = { checked ->
                                scope.launch(Dispatchers.IO) {
                                    val msg = app.externalApi.setAllowLan(checked)
                                    withContext(Dispatchers.Main) { testStatus = msg }
                                }
                            },
                        )
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(ai.sol.next.i18n.SolLabels.show("本机 127.0.0.1 免密直调"), fontSize = 14.5.sp, fontWeight = FontWeight.Medium, color = palette.ink)
                            Text(ai.sol.next.i18n.SolLabels.show("手机本地脚本、gsh、快捷指令无需填令牌即可直接调用（电脑端仍强制校验令牌）"), fontSize = 12.sp, color = palette.ink3)
                        }
                        Switch(
                            checked = state.allowLocalNoAuth,
                            onCheckedChange = { app.externalApi.setAllowLocalNoAuth(it) },
                        )
                    }
                }
            }

            // Endpoints & Token Card
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.surface,
                border = BorderStroke(0.9.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(ai.sol.next.i18n.SolLabels.show("连接地址与简易令牌"), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.ink)

                    ApiCopyRow(
                        label = "本机地址",
                        value = state.localUrl,
                        paletteInk = palette.ink,
                        paletteSub = palette.ink3,
                        paletteBlue = palette.blue,
                        onCopy = { copyText("本机接口地址", state.localUrl) },
                    )
                    if (state.allowLan && state.lanUrls.isNotEmpty()) {
                        ApiCopyRow(
                            label = "电脑局域网",
                            value = state.lanUrls.first(),
                            paletteInk = palette.ink,
                            paletteSub = palette.ink3,
                            paletteBlue = palette.blue,
                            onCopy = { copyText("电脑局域网地址", state.lanUrls.first()) },
                        )
                    }
                    ApiCopyRow(
                        label = "MCP 工具地址",
                        value = state.localUrl+"/mcp",
                        paletteInk = palette.ink,
                        paletteSub = palette.ink3,
                        paletteBlue = palette.blue,
                        onCopy = { copyText("MCP 地址",state.localUrl+"/mcp") },
                    )
                    ApiCopyRow(
                        label = "OpenAPI 描述",
                        value = state.localUrl+"/openapi.json",
                        paletteInk = palette.ink,
                        paletteSub = palette.ink3,
                        paletteBlue = palette.blue,
                        onCopy = { copyText("OpenAPI 地址",state.localUrl+"/openapi.json") },
                    )
                    Text("其他 AI 可通过 MCP 发现并提交任务、查询执行结果。MCP 与能力描述始终需要令牌，手机上的权限与确认流程继续生效。",fontSize=12.sp,color=palette.ink3)
                    ApiCopyRow(
                        label = "简易令牌",
                        value = state.apiToken,
                        paletteInk = palette.ink,
                        paletteSub = palette.ink3,
                        paletteBlue = palette.blue,
                        onCopy = { copyText("调用令牌", state.apiToken) },
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val next = app.externalApi.regenerateToken()
                                testStatus = "已刷新新令牌：$next"
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("刷新令牌"), fontSize = 13.sp)
                        }
                        Button(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    val (_, msg) = app.externalApi.runSelfTest()
                                    withContext(Dispatchers.Main) { testStatus = msg }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = Color.White),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("⚡ 一键自测"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    testStatus?.let { tip ->
                        Text(
                            text = tip,
                            fontSize = 12.5.sp,
                            color = if (tip.startsWith("✓")) palette.green else palette.blue,
                        )
                    }
                }
            }

            // 1-Tap Copy Snippets
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.surface,
                border = BorderStroke(0.9.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("即复制即用示例"), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.ink)
                        val snippet = remember(selectedSnippet, state.localUrl, state.primaryPcUrl, state.apiToken) {
                            SolExternalApiBridge.buildSnippet(
                                kind = selectedSnippet,
                                localUrl = state.localUrl,
                                pcUrl = state.primaryPcUrl,
                                token = state.apiToken,
                            )
                        }
                        OutlinedButton(
                            onClick = { copyText("调用代码", snippet) },
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("一键复制"), fontSize = 12.sp)
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "curl" to "cURL / Shell",
                            "go_gsh" to "Go / gsh",
                            "openai" to "OpenAI 通用",
                            "mcp" to "MCP 连接",
                            "openapi" to "OpenAPI",
                            "android" to "Intent / 车机",
                        ).forEach { (id, label) ->
                            FilterChip(
                                selected = selectedSnippet == id,
                                onClick = { selectedSnippet = id },
                                label = { Text(label, fontSize = 12.sp) },
                            )
                        }
                    }

                    val snippet = remember(selectedSnippet, state.localUrl, state.primaryPcUrl, state.apiToken) {
                        SolExternalApiBridge.buildSnippet(
                            kind = selectedSnippet,
                            localUrl = state.localUrl,
                            pcUrl = state.primaryPcUrl,
                            token = state.apiToken,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isDark) Color(0xFF0C1119) else Color(0xFFF3F6FA))
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        Text(
                            text = snippet,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
                            lineHeight = 16.5.sp,
                            color = palette.ink,
                        )
                    }
                }
            }

            // Recent External Call Log
            if (state.recentTasks.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.surface,
                    border = BorderStroke(0.9.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "最近外部调用记录（累计 ${state.totalCalls} 次）",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.ink,
                        )
                        state.recentTasks.take(6).forEach { rec ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when (rec.status) {
                                                "done" -> palette.green
                                                "error" -> Color(0xFFD93025)
                                                else -> palette.blue
                                            },
                                        ),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = rec.query,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${rec.source} · ${rec.status}${if (rec.reply.isNotBlank()) " · ${rec.reply.take(40)}" else ""}",
                                        fontSize = 11.5.sp,
                                        color = palette.ink3,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun ApiCopyRow(
    label: String,
    value: String,
    paletteInk: Color,
    paletteSub: Color,
    paletteBlue: Color,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, fontSize = 11.5.sp, color = paletteSub)
            Text(
                text = value,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = paletteInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Surface(
            onClick = onCopy,
            shape = RoundedCornerShape(8.dp),
            color = paletteBlue.copy(alpha = 0.12f),
        ) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("复制"),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = paletteBlue,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
    }
}
