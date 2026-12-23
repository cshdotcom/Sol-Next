/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.canvas.orbit.OrbitWorkSheet
import ai.sol.next.canvas.orbit.WorkHeading
import ai.sol.next.i18n.LocalSolLanguage
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Interactive built-in Linux / Termux PTY terminal inside Sol Next (`/termux`).
 * Shares the exact same `$PREFIX`, `$HOME`, `$HOME/workspace`, Python 3.12, Bun/Node/TS,
 * Git, ripgrep, jq, curl, sqlite3, BusyBox, and Codex CLI environment.
 */
@Composable
fun SolTermuxTerminalSheet(
    app: SolNextApp,
    onDismiss: () -> Unit,
) {
    val lang = LocalSolLanguage.current.code.substringBefore('-')
    fun tr(zh: String, en: String, ru: String) = when (lang) {
        "en" -> en
        "ru" -> ru
        else -> zh
    }

    val session = app.termuxSession
    val ui by session.state.collectAsState()
    var commandDraft by remember { mutableStateOf("") }
    val scrollState = rememberScrollState()

    LaunchedEffect(Unit) {
        session.startIfNeeded(rows = 28, cols = 72)
    }

    LaunchedEffect(ui.output.length) {
        scrollState.scrollTo(scrollState.maxValue)
    }

    OrbitWorkSheet(onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("sol-termux-terminal"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                WorkHeading(
                    tr("内置 Termux 电脑终端", "Embedded Termux Shell", "Встроенный терминал"),
                    OrbitIconKind.BRAIN,
                    Modifier.weight(1f),
                )
                TextButton(onClick = { session.sendCommandLine("pkg doctor") }) {
                    Text(tr("自检", "Doctor", "Тест"))
                }
                TextButton(onClick = { session.clearScreen() }) {
                    Text(tr("清屏", "Clear", "Очистить"))
                }
                TextButton(onClick = { session.startFresh(rows = 28, cols = 72) }) {
                    Text(tr("重启", "Restart", "Перезапуск"))
                }
            }

            // Toolchain readiness chips
            val caps = ui.capabilities
            if (caps != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val statusTag = if (ui.running) {
                        if (ui.usingNativePty) "PTY · PID ${ui.pid}" else "PIPE"
                    } else {
                        "EXIT ${ui.exitCode ?: "-"}"
                    }
                    Surface(
                        color = if (ui.running) Color(0xFF103B2C) else Color(0xFF3E1C22),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = statusTag,
                            color = if (ui.running) Color(0xFF6EE7B7) else Color(0xFFFCA5A5),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    for (tool in caps.availableTools) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text(
                                text = tool,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            // Main monospace terminal screen
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color(0xFF0B101B), RoundedCornerShape(12.dp))
                    .padding(10.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = ui.output.ifEmpty { tr("正在启动嵌入式 Linux / Termux 环境…", "Starting embedded Linux / Termux shell…", "Запуск терминала…") },
                        color = Color(0xFFE2E8F0),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState),
                    )
                }
            }

            // Termux extra-keys bar (ESC, TAB, Ctrl+C, arrows, symbols)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                val extraKeys = listOf(
                    "ESC" to "\u001B",
                    "TAB" to "\t",
                    "↑" to "\u001B[A",
                    "↓" to "\u001B[B",
                    "←" to "\u001B[D",
                    "→" to "\u001B[C",
                    "|" to "|",
                    "/" to "/",
                    "-" to "-",
                    "~" to "~",
                )
                FilledTonalButton(
                    onClick = { session.sendCtrlC() },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text("Ctrl+C", fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
                extraKeys.forEach { (label, seq) ->
                    OutlinedButton(
                        onClick = {
                            if (seq.length == 1 && seq[0] in setOf('|', '/', '-', '~')) {
                                commandDraft += seq
                            } else {
                                session.sendInput(seq)
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 2.dp),
                    ) {
                        Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
                AssistChip(
                    onClick = { session.sendCommandLine("cd ~/workspace && ls -la") },
                    label = { Text(tr("工作区", "workspace", "файлы"), fontSize = 11.sp) },
                )
                AssistChip(
                    onClick = { session.sendCommandLine("python3 --version && bun --version && git --version && rg --version | head -n 1") },
                    label = { Text(tr("版本检查", "versions", "версии"), fontSize = 11.sp) },
                )
            }

            // Command input line
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = commandDraft,
                    onValueChange = { commandDraft = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = {
                        Text(
                            tr("输入 bash / python3 / bun / git / pip / pkg 命令…", "Run bash / python3 / bun / git / pip / pkg…", "Введите команду…"),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            val cmd = commandDraft
                            commandDraft = ""
                            session.sendCommandLine(cmd)
                        },
                    ),
                )
                Button(
                    onClick = {
                        val cmd = commandDraft
                        commandDraft = ""
                        session.sendCommandLine(cmd)
                    },
                    enabled = ui.running,
                ) {
                    Text(tr("执行", "Run", "Пуск"))
                }
            }
        }
    }
}
