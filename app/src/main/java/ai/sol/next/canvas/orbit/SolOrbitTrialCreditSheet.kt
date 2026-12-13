/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.ui.graphics.Sol3DSpatialCard
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * VisionOS Liquid-Glass Sheet for Sol Next's **¥5.00 公益体验额度（官方 DeepSeek 试用）**.
 *
 * Supports BOTH:
 *  1. **1-Tap Hardware-Attested Charity Claim**: instantly binds Android Keystore TEE/StrongBox
 *     device proof and unlocks the ¥5.00 official trial quota with live balance tracking.
 *  2. **Dedicated Anti-Abuse `sol-trial-gateway` Sign-In / Registration**: connects to the default
 *     or any self-hosted `sol-trial-gateway` (`/v2/trial/challenge` -> `/v2/trial/register` ->
 *     per-request ECDSA PoP `/v2/trial/v1/chat/completions`, zero raw API key on device).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitTrialCreditSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onOpenByokModels: () -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    val identifierFocusRequester = remember { FocusRequester() }
    val trial by app.trialGateway.state.collectAsState()
    val account by app.accountAuth.account.collectAsState()
    val activeProfileId by app.settings.activeModelProfileId.collectAsState()
    val charitySpentYuan by app.settings.charitySpentYuan.collectAsState()

    val builtInRemainingYuan = (SolNextApp.BUILTIN_CHARITY_GRANT_YUAN - charitySpentYuan)
        .coerceIn(0.0, SolNextApp.BUILTIN_CHARITY_GRANT_YUAN)
    val hasBuiltInCharityKey = remember {
        ai.sol.next.settings.SolModelCredentials.hasDeepseekKey()
    }
    val hasBuiltInCharityAvailable = hasBuiltInCharityKey &&
        builtInRemainingYuan > 0.005 &&
        app.hasBuiltInCharityQuotaAvailable()
    val gatewayRemainingYuan = trial.remainingYuan.toDoubleOrNull()
        ?: trial.totalRemainingYuan.toDoubleOrNull()
        ?: 0.0
    val hasRealGatewayToken = trial.signedIn &&
        trial.channelMode == "gateway" &&
        trial.sessionToken.isNotBlank() &&
        trial.gatewayUrl.isNotBlank()
    val hasUsableGatewayQuota = hasRealGatewayToken &&
        !trial.shadowReviewPending &&
        gatewayRemainingYuan > 0.005
    val hasUsableTrialBalance = hasUsableGatewayQuota || hasBuiltInCharityAvailable
    val canDirectActivate = hasUsableTrialBalance
    val charitySelectedNow = activeProfileId == ai.sol.next.settings.SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
        activeProfileId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
        activeProfileId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_PRO
    val charityActiveNow = charitySelectedNow &&
        trial.signedIn &&
        !trial.shadowReviewPending &&
        hasUsableTrialBalance
    val isPositiveQuotaReady = charityActiveNow ||
        (trial.signedIn && !trial.shadowReviewPending && hasUsableTrialBalance)

    var gatewayDraft by remember(trial.gatewayUrl) {
        mutableStateOf(trial.gatewayUrl.ifBlank { SolTrialGatewayClient.DEFAULT_TRIAL_GATEWAY_URL })
    }
    var gatewayExpanded by remember { mutableStateOf(false) }
    var focusGatewayRequested by remember { mutableStateOf(false) }
    var authTab by remember { mutableIntStateOf(0) } // 0 = 注册领取, 1 = 已有账号登录
    var identifierDraft by remember(account) {
        // NEVER pre-fill masked phone strings like "138****5678" into the editable input value!
        val cleanEmail = account?.email?.trim()?.takeIf { it.isNotBlank() && !it.contains('*') }.orEmpty()
        mutableStateOf(cleanEmail)
    }
    var passwordDraft by remember { mutableStateOf("") }
    var inviteDraft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("") }
    var statusOk by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        if (trial.signedIn) {
            app.trialGateway.refreshQuotaSmart(app)
        }
    }

    LaunchedEffect(focusGatewayRequested, gatewayExpanded) {
        if (focusGatewayRequested && gatewayExpanded) {
            delay(120L)
            runCatching { scrollState.animateScrollTo(scrollState.maxValue) }
            runCatching { identifierFocusRequester.requestFocus() }
            focusGatewayRequested = false
        }
    }

    val localCharitySpent = charitySpentYuan
    val displayGrantYuan = if (hasRealGatewayToken) trial.grantYuan else "5.00"
    val displaySpentYuan = if (hasRealGatewayToken) {
        trial.spentYuan
    } else {
        String.format(java.util.Locale.US, "%.2f", localCharitySpent.coerceIn(0.0, 5.0))
    }
    val displayRemainingYuan = if (hasRealGatewayToken) {
        trial.remainingYuan
    } else if (hasBuiltInCharityKey) {
        String.format(java.util.Locale.US, "%.2f", (5.0 - localCharitySpent).coerceIn(0.0, 5.0))
    } else if (trial.signedIn) {
        trial.remainingYuan
    } else {
        "5.00"
    }

    val grantVal = displayGrantYuan.toFloatOrNull()?.coerceAtLeast(0.01f) ?: 5.0f
    val remVal = displayRemainingYuan.toFloatOrNull() ?: 5.0f
    val progress = (remVal / grantVal).coerceIn(0f, 1f)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.sheetBg,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .testTag("orbit-trial-credit-sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("¥5.00 公益体验额度"),
                        style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("显式按需启用 ¥5.00 公益体验额度，也可随时自由切换自有 API Key / 本地模型"),
                        style = SolType.Micro.copy(fontSize = 12.5.sp),
                        color = palette.ink3,
                    )
                }
                Surface(
                    shape = SolShapes.Pill,
                    color = when {
                        isPositiveQuotaReady -> palette.greenSoft
                        trial.shadowReviewPending || (trial.signedIn && !hasUsableTrialBalance) -> palette.amberSoft
                        else -> palette.blueContainer
                    },
                ) {
                    Text(
                        text = when {
                            charityActiveNow -> "使用中 · 剩 ¥$displayRemainingYuan"
                            trial.shadowReviewPending -> "风控复核中"
                            trial.signedIn && !hasUsableTrialBalance -> "额度已用完"
                            canDirectActivate -> "剩 ¥$displayRemainingYuan"
                            else -> "网关领取 ¥5.00"
                        },
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = when {
                            isPositiveQuotaReady -> palette.green
                            trial.shadowReviewPending || (trial.signedIn && !hasUsableTrialBalance) -> palette.amber
                            else -> palette.onBlueContainer
                        },
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                    )
                }
            }

            // Hero Quota Card
            Sol3DSpatialCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = palette.surface,
                borderColor = palette.border,
                isDark = palette.isDark,
                accentTint = if (isPositiveQuotaReady) palette.green else palette.blue,
                elevation = if (palette.isDark) 5.dp else 8.dp,
                contentPadding = PaddingValues(18.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = when {
                                    trial.shadowReviewPending -> "体验额度正在风控复核中"
                                    (trial.signedIn || hasBuiltInCharityKey) && !hasUsableTrialBalance -> "当前公益体验额度已用完"
                                    canDirectActivate -> "当前可用公益体验余额"
                                    else -> "可通过体验网关领取公益试用金"
                                },
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                            )
                            Text(
                                text = "¥$displayRemainingYuan",
                                style = SolType.Title.copy(fontSize = 30.sp, fontWeight = FontWeight.Bold),
                                color = if (isPositiveQuotaReady) palette.green else palette.blue,
                            )
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "总额 ¥$displayGrantYuan · 已用 ¥$displaySpentYuan",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink2,
                            )
                            Text(
                                text = if (trial.signedIn) {
                                    "真机防刷校验：${trial.attestationLevel.uppercase()}"
                                } else {
                                    "Keystore 硬件防刷 · 零密钥泄露"
                                },
                                style = SolType.Micro.copy(fontSize = 11.sp),
                                color = palette.ink3,
                            )
                        }
                    }

                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(SolShapes.Pill),
                        color = if (isPositiveQuotaReady) palette.green else palette.blue,
                        trackColor = palette.surfaceHigh,
                    )

                    Text(
                        text = trial.dripStageLabel,
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink2,
                    )

                    when {
                        charityActiveNow -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = palette.greenSoft,
                                border = BorderStroke(0.75.dp, palette.green.copy(alpha = 0.35f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("orbit-trial-active-banner"),
                            ) {
                                Text(
                                    text = "✓ 当前正在使用 ¥5.00 公益体验额度（剩 ¥$displayRemainingYuan / ¥$displayGrantYuan）",
                                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                    color = palette.green,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                )
                            }
                            Button(
                                onClick = {
                                    onDismiss()
                                    onOpenByokModels()
                                },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.blue,
                                    contentColor = palette.onBlue,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("orbit-trial-switch-byok-btn"),
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("切换到自有模型"), fontSize = 13.sp, maxLines = 1)
                            }
                        }
                        canDirectActivate -> {
                            Button(
                                onClick = {
                                    if (busy) return@Button
                                    busy = true
                                    statusMessage = "正在启用并切换至 ¥5.00 公益体验额度…"
                                    statusOk = true
                                    scope.launch {
                                        try {
                                            if (hasRealGatewayToken && !hasBuiltInCharityAvailable) {
                                                val (ok, msg) = app.trialGateway.refreshQuotaSmart(app)
                                                val latest = app.trialGateway.state.value
                                                val latestRem = latest.remainingYuan.toDoubleOrNull()
                                                    ?: latest.totalRemainingYuan.toDoubleOrNull()
                                                    ?: 0.0
                                                val gatewayStillUsable = latest.signedIn &&
                                                    latest.channelMode == "gateway" &&
                                                    latest.sessionToken.isNotBlank() &&
                                                    !latest.shadowReviewPending &&
                                                    latestRem > 0.005
                                                if (ok && gatewayStillUsable) {
                                                    app.settings.selectBuiltInCharityQuota()
                                                    statusOk = true
                                                    statusMessage = "✓ 已启用并切换至 ¥5.00 公益体验额度（当前剩余 ¥${String.format(java.util.Locale.US, "%.2f", latestRem)}）"
                                                } else {
                                                    statusOk = false
                                                    statusMessage = when {
                                                        latest.shadowReviewPending -> "当前体验额度正在风控复核中，已保留原有模型配置"
                                                        ok && latestRem <= 0.005 -> "当前公益体验额度已用完（¥0.00），已保留原有模型配置，可申请助学额度或切换自有模型"
                                                        else -> msg.ifBlank { "公益体验额度暂不可用，已保留原有模型配置" }
                                                    }
                                                }
                                            } else {
                                                val (ok, msg) = app.trialGateway.activateBuiltInCharityQuota(app, identifierDraft)
                                                val latest = app.trialGateway.state.value
                                                val latestRem = latest.remainingYuan.toDoubleOrNull()
                                                    ?: latest.totalRemainingYuan.toDoubleOrNull()
                                                    ?: 0.0
                                                val usableAfter = (latest.signedIn && !latest.shadowReviewPending && latestRem > 0.005) ||
                                                    app.hasBuiltInCharityQuotaAvailable()
                                                if (ok && usableAfter) {
                                                    app.settings.selectBuiltInCharityQuota()
                                                    statusOk = true
                                                    statusMessage = msg
                                                } else {
                                                    statusOk = false
                                                    statusMessage = msg.ifBlank { "当前无可用公益体验额度，已保留原有模型配置" }
                                                }
                                            }
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                enabled = !busy,
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.blue,
                                    contentColor = palette.onBlue,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                                    .testTag("orbit-trial-claim-btn"),
                            ) {
                                Text(
                                    text = if (busy) "正在启用 ¥5.00 公益体验额度…" else "选择并使用 ¥5.00 公益体验额度",
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                )
                            }
                        }
                        trial.shadowReviewPending || ((trial.signedIn || hasBuiltInCharityKey) && !hasUsableTrialBalance) -> {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = palette.amberSoft,
                                border = BorderStroke(0.75.dp, palette.amber.copy(alpha = 0.35f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (trial.shadowReviewPending) {
                                        "当前公益体验额度正在风控复核中，请稍后刷新余额或切换自有模型。"
                                    } else {
                                        "¥5.00 公益体验额度已用完（剩余 ¥0.00），可邮件申请公益助学额度或切换到自有模型。"
                                    },
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                    color = palette.amber,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                )
                            }
                            Button(
                                onClick = {
                                    onDismiss()
                                    onOpenByokModels()
                                },
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.blue,
                                    contentColor = palette.onBlue,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                                    .testTag("orbit-trial-switch-byok-btn"),
                            ) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("切换到自有模型"),
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                )
                            }
                        }
                        else -> {
                            // Keyless install with neither built-in key nor gateway token (Codex #2 P1 #12):
                            // Expand and focus the gateway registration form directly instead of returning an error!
                            Button(
                                onClick = {
                                    gatewayExpanded = true
                                    authTab = 0
                                    focusGatewayRequested = true
                                    statusOk = true
                                    statusMessage = "请在下方填写手机号/邮箱与密码，完成真机校验即可从体验网关领取 ¥5.00 公益额度"
                                },
                                enabled = !busy,
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.blue,
                                    contentColor = palette.onBlue,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                                    .testTag("orbit-trial-claim-btn"),
                            ) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("通过公益网关领取 ¥5.00 公益体验额度"),
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                )
                            }
                        }
                    }

                    if (trial.signedIn) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (busy) return@OutlinedButton
                                    busy = true
                                    scope.launch {
                                        try {
                                            val (ok, msg) = app.trialGateway.refreshQuotaSmart(app)
                                            statusOk = ok
                                            statusMessage = msg
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(0.8.dp, palette.border),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("刷新余额"), fontSize = 13.sp, color = palette.ink)
                            }
                            OutlinedButton(
                                onClick = {
                                    app.trialGateway.signOutTrial()
                                    statusOk = true
                                    statusMessage = "已重置公益试用状态，可随时重新领取或切换体验网关账号"
                                },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(0.8.dp, palette.border),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("切换/退出"), fontSize = 13.sp, color = palette.ink2)
                            }
                        }
                    }
                }
            }

            if (statusMessage.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (statusOk) palette.greenSoft else Color(0x18EF4444),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = statusMessage,
                        style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                        color = if (statusOk) palette.green else Color(0xFFDC2626),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }

            // Public-Welfare Quota Email Application Channel (Children <16 in underprivileged regions, Teachers, Students)
            val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
            val globalCopy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
            val sheetCtx = androidx.compose.ui.platform.LocalContext.current
            var selectedGrantGroup by remember { mutableIntStateOf(0) }
            val grantGroups = remember(globalCopy) {
                listOf(globalCopy.grantGroupChild, globalCopy.grantGroupTeacher, globalCopy.grantGroupStudent)
            }
            Sol3DSpatialCard(
                shape = RoundedCornerShape(20.dp),
                containerColor = palette.surface,
                borderColor = palette.blue.copy(alpha = 0.28f),
                isDark = palette.isDark,
                accentTint = palette.blue,
                elevation = if (palette.isDark) 4.dp else 6.dp,
                contentPadding = PaddingValues(15.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-welfare-email-grant-card"),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = globalCopy.grantTitle,
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = palette.ink,
                    )
                    Text(
                        text = globalCopy.grantSubtitle,
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.5.sp),
                        color = palette.ink2,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        grantGroups.forEachIndexed { idx, label ->
                            val selected = selectedGrantGroup == idx
                            Surface(
                                onClick = { selectedGrantGroup = idx },
                                shape = SolShapes.Pill,
                                color = if (selected) palette.blue else palette.surfaceHigh,
                                border = BorderStroke(0.7.dp, if (selected) palette.blue else palette.border),
                                modifier = Modifier.weight(if (idx == 0) 1.55f else 0.85f),
                            ) {
                                Text(
                                    text = label,
                                    style = SolType.Micro.copy(
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = if (selected) palette.onBlue else palette.ink2,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                ai.sol.next.i18n.SolGlobalEqualityCopy.launchWelfareGrantEmail(
                                    sheetCtx,
                                    activeLang,
                                    selectedGrantGroup,
                                )
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.blue,
                                contentColor = palette.onBlue,
                            ),
                            modifier = Modifier
                                .weight(1.35f)
                                .testTag("orbit-welfare-email-apply-btn"),
                        ) {
                            Text(globalCopy.grantSendEmailBtn, fontSize = 13.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = {
                                ai.sol.next.i18n.SolGlobalEqualityCopy.copyAuthorEmail(sheetCtx, activeLang)
                            },
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(0.8.dp, palette.border),
                            modifier = Modifier.weight(0.95f),
                        ) {
                            Text(globalCopy.grantCopyEmailBtn, fontSize = 12.5.sp, color = palette.ink, maxLines = 1)
                        }
                    }
                    Text(
                        text = globalCopy.grantAnyLangHint,
                        style = SolType.Micro.copy(fontSize = 11.sp),
                        color = palette.ink3,
                    )
                }
            }

            // Expandable Dedicated Gateway Account Login / Register (for self-hosted or hosted sol-trial-gateway)
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.surface,
                border = BorderStroke(0.7.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { gatewayExpanded = !gatewayExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("公益网关账号同步 / 自建网关"),
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("支持通过 sol-trial-gateway 手机号/邮箱防刷注册与多设备同步额度"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.ink3,
                            )
                        }
                        Text(
                            text = if (gatewayExpanded) "收起" else "展开",
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.blue,
                        )
                    }

                    if (gatewayExpanded) {
                        OrbitObsidianSegmentBar(
                            palette = palette,
                            labels = listOf("网关注册领取", "已有账号登录"),
                            selectedIndex = authTab,
                            onSelect = { authTab = it },
                        )
                        OutlinedTextField(
                            value = gatewayDraft,
                            onValueChange = { gatewayDraft = it },
                            label = { Text(ai.sol.next.i18n.SolLabels.show("体验网关地址"), fontSize = 12.sp) },
                            placeholder = { Text(SolTrialGatewayClient.DEFAULT_TRIAL_GATEWAY_URL, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = identifierDraft,
                            onValueChange = { identifierDraft = it },
                            label = { Text(ai.sol.next.i18n.SolLabels.show("手机号或邮箱"), fontSize = 12.sp) },
                            placeholder = {
                                Text(
                                    text = account?.phoneMasked?.takeIf { it.isNotBlank() }
                                        ?.let { "请输入完整手机号或邮箱（如 $it）" }
                                        ?: "请输入完整手机号或邮箱",
                                    fontSize = 12.sp,
                                )
                            },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(identifierFocusRequester),
                        )
                        OutlinedTextField(
                            value = passwordDraft,
                            onValueChange = { passwordDraft = it },
                            label = { Text(ai.sol.next.i18n.SolLabels.show("密码（至少 6 位）"), fontSize = 12.sp) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (authTab == 0) {
                            OutlinedTextField(
                                value = inviteDraft,
                                onValueChange = { inviteDraft = it },
                                label = { Text(ai.sol.next.i18n.SolLabels.show("邀请码（选填）"), fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Button(
                            onClick = {
                                if (busy) return@Button
                                if (identifierDraft.isBlank() || passwordDraft.length < 6) {
                                    statusOk = false
                                    statusMessage = "请填写手机号或邮箱，以及至少 6 位密码"
                                    return@Button
                                }
                                if (identifierDraft.contains('*')) {
                                    statusOk = false
                                    statusMessage = "请输入完整真实的手机号或邮箱，请勿包含脱敏星号 *"
                                    return@Button
                                }
                                busy = true
                                statusMessage = if (authTab == 0) "正在连接公益体验网关并完成防刷校验…" else "正在登录公益体验网关…"
                                statusOk = true
                                scope.launch {
                                    try {
                                        val (ok, msg) = if (authTab == 0) {
                                            app.trialGateway.registerForTrial(
                                                identifier = identifierDraft,
                                                password = passwordDraft,
                                                inviteCode = inviteDraft,
                                                gatewayUrlOverride = gatewayDraft,
                                            )
                                        } else {
                                            app.trialGateway.loginTrial(
                                                identifier = identifierDraft,
                                                password = passwordDraft,
                                                gatewayUrlOverride = gatewayDraft,
                                            )
                                        }
                                        statusOk = ok
                                        statusMessage = msg
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                            enabled = !busy,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (authTab == 0) "注册并同步 ¥5.00 体验网关" else "登录并同步余额", fontSize = 13.5.sp)
                        }
                    }
                }
            }

            // Footer shortcut to BYOK models
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("已有自己的 API Key？"),
                    style = SolType.Micro.copy(fontSize = 12.5.sp),
                    color = palette.ink3,
                )
                TextButton(
                    onClick = {
                        onDismiss()
                        onOpenByokModels()
                    },
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("配置自有模型线路 ›"), fontSize = 13.sp, color = palette.blue)
                }
            }
        }
    }
}
