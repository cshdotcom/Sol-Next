/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.plugins

import ai.sol.next.SolNextApp
import ai.sol.next.core.plugins.SolQrConnectorAuthClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.LinkedHashMap

/**
 * Background Bidirectional WeChat iLink Bridge (`微信扫码直连通道`).
 *
 * Once the user connects WeChat by scanning the official Tencent iLink QR code:
 *  - Long-polls `/ilink/bot/getupdates` with zero battery spin (~35s hold per poll)
 *  - Persists the latest `(from_user_id, context_token, cursor)` encrypted on-device so
 *    Sol Next can push task reports directly back into personal WeChat at any time
 *  - When `ilinkAutoExecuteMessages` is enabled, executes incoming WeChat messages as Sol Next
 *    tasks or chats and automatically sends the complete reply back to WeChat!
 */
class SolWechatIlinkBridge(
    private val app: SolNextApp,
) {
    data class BridgeState(
        val listening: Boolean = false,
        val connectedBotId: String = "",
        val lastSyncAtMs: Long = 0L,
        val receivedCount: Int = 0,
        val lastError: String = "",
    )

    private val _state = MutableStateFlow(BridgeState())
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    @Volatile private var pollJob: Job? = null
    private val seenMsgIds: MutableSet<String> = Collections.newSetFromMap(
        object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 128
        },
    )

    @Synchronized
    fun syncLifecycle() {
        val wc = app.connectorPlugins.config.value.wechat
        if (wc.enabled && wc.hasIlinkSession) {
            startIfNeeded()
        } else {
            stop()
        }
    }

    @Synchronized
    fun startIfNeeded() {
        val wc = app.connectorPlugins.config.value.wechat
        if (!wc.enabled || !wc.hasIlinkSession) return
        if (pollJob?.isActive == true && _state.value.connectedBotId == wc.ilinkBotId) return
        pollJob?.cancel()
        pollJob = app.appScope.launch(Dispatchers.IO) {
            var backoffMs = 2_000L
            _state.value = BridgeState(
                listening = true,
                connectedBotId = wc.ilinkBotId,
            )
            try {
                while (isActive) {
                    val cur = app.connectorPlugins.config.value.wechat
                    if (!cur.enabled || !cur.hasIlinkSession) break
                    val batch = app.connectorPlugins.qrAuth.getWechatUpdates(
                        baseUrl = cur.ilinkBaseUrl,
                        botToken = cur.ilinkBotToken,
                        cursor = cur.ilinkCursor,
                    )
                    if (batch.unauthorized) {
                        _state.value = _state.value.copy(
                            listening = false,
                            lastError = batch.message.ifBlank { "微信登录已失效，请重新扫码连接" },
                        )
                        break
                    }
                    if (!batch.ok) {
                        _state.value = _state.value.copy(
                            listening = true,
                            lastError = batch.message.take(80),
                        )
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
                        continue
                    }
                    backoffMs = 2_000L
                    if (batch.nextCursor != cur.ilinkCursor && batch.nextCursor.isNotBlank()) {
                        app.connectorPlugins.updateWechat { it.copy(ilinkCursor = batch.nextCursor) }
                    }
                    _state.value = _state.value.copy(
                        listening = true,
                        connectedBotId = cur.ilinkBotId,
                        lastSyncAtMs = System.currentTimeMillis(),
                        lastError = "",
                    )
                    for (msg in batch.messages) {
                        handleIncoming(msg)
                    }
                    delay(300L)
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _state.value = _state.value.copy(listening = false)
            }
        }
    }

    @Synchronized
    fun stop() {
        pollJob?.cancel()
        pollJob = null
        _state.value = BridgeState(listening = false)
    }

    private fun handleIncoming(msg: SolQrConnectorAuthClient.WechatIncomingMessage) {
        val fresh = synchronized(seenMsgIds) { seenMsgIds.add(msg.msgId) }
        if (!fresh) return

        val sender = msg.fromUserId.trim()
        val curWc = app.connectorPlugins.config.value.wechat
        val boundOwner = curWc.ilinkUserId.trim()

        // Fail-closed sender verification: NEVER let an arbitrary third-party sender hijack an already-bound ilinkUserId or run commands!
        if (boundOwner.isNotBlank()) {
            if (sender.isBlank() || !sender.equals(boundOwner, ignoreCase = true)) {
                return
            }
            if (msg.contextToken.isNotBlank()) {
                app.connectorPlugins.updateWechat { prev ->
                    prev.copy(ilinkLastContextToken = msg.contextToken)
                }
            }
        } else {
            if (sender.isBlank()) return
            // First-time binding when QR pairing did not return userId yet
            app.connectorPlugins.updateWechat { prev ->
                if (prev.ilinkUserId.isNotBlank() && !prev.ilinkUserId.equals(sender, ignoreCase = true)) {
                    prev
                } else {
                    prev.copy(
                        ilinkUserId = sender,
                        ilinkLastContextToken = msg.contextToken.ifBlank { prev.ilinkLastContextToken },
                    )
                }
            }
        }
        _state.value = _state.value.copy(receivedCount = _state.value.receivedCount + 1)

        val wc = app.connectorPlugins.config.value.wechat
        if (!wc.ilinkAutoExecuteMessages) return
        if (wc.ilinkUserId.isNotBlank() && !wc.ilinkUserId.equals(sender, ignoreCase = true)) return
        val cleanText = msg.text.trim()
        if (cleanText.isEmpty()) return

        app.appScope.launch(Dispatchers.IO) {
            val assignedId = kotlinx.coroutines.CompletableDeferred<String>()
            app.session.submitIntent(
                text = cleanText,
                speakReply = false,
                cancelRunning = false,
                onTurnAssigned = { id -> assignedId.complete(id) },
            )
            val turnId = withTimeoutOrNull(10_000L) { assignedId.await() } ?: return@launch
            val outcome = withTimeoutOrNull(15L * 60_000L) {
                app.session.turnOutcomes.firstOrNull { it.turnId == turnId }
            }
            val reply = when {
                outcome == null -> "任务仍在执行中，可在手机 Sol Next「历史报告档案」查看完整结果。"
                !outcome.error.isNullOrBlank() -> "执行遇到异常：${outcome.error}"
                outcome.reply.isNotBlank() -> outcome.reply
                else -> "任务已执行完成。"
            }
            val latestWc = app.connectorPlugins.config.value.wechat
            if (latestWc.enabled && latestWc.hasIlinkSession) {
                app.connectorPlugins.qrAuth.sendWechatIlinkMessage(
                    baseUrl = latestWc.ilinkBaseUrl,
                    botToken = latestWc.ilinkBotToken,
                    toUserId = msg.fromUserId,
                    contextToken = msg.contextToken.ifBlank { latestWc.ilinkLastContextToken },
                    text = reply,
                )
            }
        }
    }
}
