/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.auth.SolAccountAuthManager.PasswordStrength
import ai.sol.next.i18n.solTr
import ai.sol.next.ui.graphics.Sol3DFloatingPill
import ai.sol.next.ui.graphics.Sol3DSpatialCard
import ai.sol.next.ui.graphics.sol3DFresnelRimBrush
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.MutableState
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.constrainWidth
import ai.sol.next.canvas.useLoginImeTarget
import ai.sol.next.canvas.loginGutterDp
import ai.sol.next.canvas.showLoginDialCode
import ai.sol.next.i18n.SolGlobalCopy
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Match the mobile renderer without changing the independent Sol Next client. */
internal fun OrbitPalette.forMobileSetup(): OrbitPalette {
    if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) return this
    val paper = if (isDark) Color(0xFF191919) else Color.White
    val text = if (isDark) Color(0xFFF4F4F4) else Color(0xFF191919)
    val line = if (isDark) Color(0xFF414141) else Color(0xFFDEDEDE)
    return copy(
        bg = paper, surface = if (isDark) Color(0xFF282828) else Color.White,
        surfaceHigh = if (isDark) Color(0xFF303030) else Color(0xFFF6F6F6),
        ink = text, ink2 = if (isDark) Color(0xFFBBBBBB) else Color(0xFF606060),
        ink3 = if (isDark) Color(0xFFAAAAAA) else Color(0xFF747474),
        border = line, hairline = line,
        blue = text,
        onBlue = paper,
        blueContainer = if (isDark) Color(0xFF333333) else Color(0xFFF5F5F5),
        onBlueContainer = text,
    )
}

/** The mobile edition also confirms a provider before starting the workspace. */
@Composable
internal fun OrbitOnboardingStepHeader(
    palette: OrbitPalette,
    activeStep: Int,
    modifier: Modifier = Modifier,
) {
    val language = ai.sol.next.i18n.LocalSolLanguage.current
    val copy = remember(language) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(language) }
    val steps = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE)
        listOf(copy.stepLogin, copy.stepPermissions, if (language == ai.sol.next.i18n.SolLanguage.JA) "モデル設定" else solTr("配置模型", "Models"))
    else listOf(copy.stepLogin, copy.stepPermissions)
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (steps.size == 3) 8.dp else 14.dp)) {
        steps.forEachIndexed { index, label ->
            val active = activeStep == index + 1
            val done = activeStep > index + 1
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (done) OrbitIcon(OrbitIconKind.CHECK, palette.green, 16.dp)
                    else Text(
                        "0${index + 1}", color = if (active) palette.blue else palette.ink2,
                        style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
                    )
                    Text(
                        label, color = if (active) palette.ink else palette.ink2,
                        style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 18.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
                Box(Modifier.fillMaxWidth().height(2.dp).background(
                    when { done -> palette.green
                        active -> palette.blue
                        else -> palette.border }
                ))
            }
        }
    }
}

/** Edge-to-edge art with a quiet fade into the surrounding paper. */
@Composable
internal fun OrbitArrivalArt(palette: OrbitPalette, modifier: Modifier = Modifier) {
    Box(modifier) {
        Image(
            painter = painterResource(ai.sol.next.R.drawable.sol_paris_sky),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            alignment = Alignment.Center,
            alpha = if (palette.isDark) .84f else 1f,
            modifier = Modifier.matchParentSize()
        )
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to palette.bg.copy(alpha = .26f),
            .22f to palette.bg.copy(alpha = 0f),
            .74f to palette.bg.copy(alpha = 0f),
            1f to palette.bg
        )))
    }
}

@Composable
internal fun OrbitArrivalTitle(text: String, palette: OrbitPalette, modifier: Modifier = Modifier) {
    Text(
        text = text, color = palette.ink, modifier = modifier,
        style = SolType.Title.copy(fontFamily = FontFamily.Serif, fontSize = 29.sp,
            lineHeight = 36.sp, fontWeight = FontWeight.Medium, letterSpacing = (-.45).sp)
    )
}

// Only the independent client needs bounded hero art. A phone uses a fixed logo,
// so measure its responsive margins in layout without subcomposing the whole form.
@Composable
private fun LoginViewport(
    mobile: Boolean,
    modifier: Modifier,
    content: @Composable (Dp, Modifier) -> Unit,
) {
    if (mobile) {
        val margins = remember {
            Modifier.layout { measurable, constraints ->
                val gutter = loginGutterDp(constraints.maxWidth.toDp().value).dp.roundToPx()
                val child = measurable.measure(constraints.offset(horizontal = -2 * gutter))
                layout(constraints.constrainWidth(child.width + 2 * gutter), child.height) {
                    child.placeRelative(gutter, 0)
                }
            }
        }
        Box(modifier, contentAlignment = Alignment.TopCenter) { content(0.dp, margins) }
    } else {
        BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
            val heroHeight = minOf(maxWidth * .445f, maxHeight * .26f, 278.dp)
            content(heroHeight, Modifier.padding(horizontal = loginGutterDp(maxWidth.value).dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SolOrbitLoginGateScreen(
    isDark: Boolean,
    authManager: SolAccountAuthManager,
    onRequestGooglePicker: (onFallbackToManual: () -> Unit) -> Unit,
    onSignedInToast: (String) -> Unit,
    savedLanguageCode: String = "auto",
    onSelectAppLanguage: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val mobile = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
    val palette = rememberOrbitPalette(isDark).forMobileSetup()
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val globalCopy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
    var googleFallbackNotice by remember { mutableStateOf<String?>(null) }
    var languagePickerOpen by remember { mutableStateOf(false) }
    var welfareSelectorOpen by remember { mutableStateOf(false) }

    // Use one inset for layout and the header, including Chinese candidate-row
    // height changes. Android 10 and the independent client keep live insets.
    val ime = if (useLoginImeTarget(mobile, android.os.Build.VERSION.SDK_INT))
        WindowInsets.imeAnimationTarget else WindowInsets.ime
    val density = LocalDensity.current
    val imeOpen by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    LoginViewport(
        mobile = mobile,
        modifier = modifier.fillMaxSize().background(palette.bg)
            .statusBarsPadding().navigationBarsPadding()
            .testTag("sol-orbit-login-gate"),
    ) { heroHeight, margins ->
        Column(
            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth().windowInsetsPadding(ime).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Keep the header in composition across IME changes. A collapsed header
            // has no placed children, so it neither draws nor intercepts touches.
            Column(
                Modifier.fillMaxWidth().layout { measurable, constraints ->
                    if (imeOpen) layout(constraints.minWidth, constraints.minHeight) {}
                    else {
                        val header = measurable.measure(constraints)
                        layout(header.width, header.height) { header.placeRelative(0, 0) }
                    }
                },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.fillMaxWidth()) {
                    if (mobile) Spacer(Modifier.height(64.dp))
                    else OrbitArrivalArt(palette, Modifier.fillMaxWidth().height(heroHeight))
                    if (mobile) {
                        val app = LocalContext.current.applicationContext as? ai.sol.next.SolNextApp
                        if (app?.otaManager?.updateUiEnabled == true) {
                            Column(Modifier.align(Alignment.TopStart).fillMaxWidth(.56f)
                                .padding(start = 10.dp, top = 8.dp)) {
                                MobileUpdateEntry(app, palette, compact = true)
                            }
                        }
                    }
                    if (onSelectAppLanguage != null) {
                        Surface(
                            onClick = { languagePickerOpen = true },
                            shape = RoundedCornerShape(9.dp),
                            color = palette.bg.copy(alpha = .94f),
                            modifier = Modifier.align(if (mobile) Alignment.TopEnd else Alignment.TopStart)
                                .then(if (mobile) Modifier.fillMaxWidth(.44f) else Modifier)
                                .padding(top = 12.dp, start = if (mobile) 0.dp else 16.dp, end = if (mobile) 10.dp else 0.dp)
                                .testTag("orbit-global-language-pill")
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)
                            ) {
                                Text(activeLang.nativeName, style = SolType.Body.copy(fontSize = 13.sp), color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                OrbitIcon(OrbitIconKind.CHEVRON_DOWN, palette.blue, 13.dp)
                            }
                        }
                    }
                }
                Column(
                    Modifier.widthIn(max = 508.dp).fillMaxWidth().then(margins).padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (mobile) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Image(
                                painter = painterResource(ai.sol.next.R.drawable.codex_cloud),
                                contentDescription = null, modifier = Modifier.size(60.dp),
                            )
                            Text("codex go", color = palette.ink,
                                style = SolType.Title.copy(fontSize = 28.sp, lineHeight = 34.sp,
                                    fontWeight = FontWeight.SemiBold, letterSpacing = (-.65).sp))
                            Text(if (activeLang == ai.sol.next.i18n.SolLanguage.JA) "スマートフォンで Codex CLI を実行し、仮想画面でアプリを操作できます。" else solTr("在手机上运行 Codex CLI，用虚拟屏执行任务",
                                "Run Codex CLI on your phone and work across apps on virtual screens."),
                                color = palette.ink2, textAlign = TextAlign.Center,
                                style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp))
                        }
                    } else OrbitArrivalTitle(globalCopy.loginWelcomeTitle, palette, Modifier.padding(top = 2.dp))
                    OrbitOnboardingStepHeader(palette, 1, Modifier.padding(top = 6.dp))
                }
            }
            Column(
                Modifier.widthIn(max = 508.dp).fillMaxWidth().then(margins),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.fillMaxWidth().padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                    OrbitPasswordAuthForm(
                        palette = palette,
                        authManager = authManager,
                        externalNotice = googleFallbackNotice,
                        onClearExternalNotice = { googleFallbackNotice = null },
                        onRequestGooglePicker = {
                            googleFallbackNotice = null
                            onRequestGooglePicker {
                                googleFallbackNotice = if (activeLang == ai.sol.next.i18n.SolLanguage.ZH_CN || activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW) {
                                    "暂时无法打开 Google 登录，请使用上方其他登录方式"
                                } else {
                                    "Google sign-in is unavailable. Please choose another sign-in method above."
                                }
                            }
                        },
                        onSignedIn = { msg -> onSignedInToast(msg) },
                    )

                }
                if (ai.sol.next.os.SolRuntimeInstall.enabled) RuntimeNotice(null, palette.ink)
                if (mobile) {
                    Text(if (activeLang == ai.sol.next.i18n.SolLanguage.JA) "独立開発のオープンソースプロジェクト" else solTr("开源独立发行", "Independently published open-source project"),
                        color = palette.ink2, textAlign = TextAlign.Center, style = SolType.Micro,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                    if (!ai.sol.next.BuildConfig.SOL_PUBLIC_EDITION) {
                        MobileStartupReport(palette, dialog = true)
                    }
                } else {
                    HorizontalDivider(Modifier.padding(top = 8.dp), color = palette.border, thickness = .75.dp)
                    Column(Modifier.fillMaxWidth().testTag("orbit-equality-harmony-card"),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(globalCopy.equalityTitle, color = palette.ink, style = SolType.BodyStrong.copy(fontSize = 15.sp))
                        Text(globalCopy.equalitySubtitle, color = palette.ink2, style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.sp))
                        Row(
                            Modifier.fillMaxWidth().clickable { welfareSelectorOpen = true }
                                .padding(vertical = 10.dp).testTag("orbit-login-welfare-apply-pill"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(globalCopy.grantTitle, color = palette.blue,
                                style = SolType.BodyStrong.copy(fontSize = 14.sp), modifier = Modifier.weight(1f))
                            OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.blue, 16.dp)
                        }
                    }
                    DeepseekEntitlementBanner(palette)
                    Text(globalCopy.loginWelcomeSubtitle, color = palette.ink2,
                        style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.sp))
                    Text(globalCopy.securityFooter, color = palette.ink2,
                        style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 19.sp))
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (languagePickerOpen && onSelectAppLanguage != null) {
        OrbitGlobalLanguagePickerDialog(
            palette = palette,
            savedLanguageCode = savedLanguageCode,
            onSelectLanguage = onSelectAppLanguage,
            onDismiss = { languagePickerOpen = false },
        )
    }

    if (welfareSelectorOpen) {
        OrbitWelfareGrantSelectorDialog(
            isDark = isDark,
            onDismiss = { welfareSelectorOpen = false },
        )
    }
}

/**
 * Native Spatial 3D Account Center & Login Bottom Sheet:
 * - Signed out: `账号登录` | `注册新账号` + Google OAuth browser sign-in + Terms & Privacy modal reader.
 * - Signed in: Full Account Center with `¥5.00 公益体验额度` status, Edit Nickname, Change Password,
 *   Model/App Settings shortcuts, Sign Out, and compliant Delete Account with password verification.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitLoginBottomSheet(
    palette: OrbitPalette,
    authManager: SolAccountAuthManager,
    currentAccount: SolAccountAuthManager.SolUserAccount?,
    onDismiss: () -> Unit,
    onRequestGooglePicker: (onFallbackToManual: () -> Unit) -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenModelSettings: () -> Unit = {},
    onSignedInToast: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var googleFallbackNotice by remember { mutableStateOf<String?>(null) }
    var editNameOpen by remember { mutableStateOf(false) }
    var changePasswordOpen by remember { mutableStateOf(false) }
    var deleteAccountOpen by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = palette.sheetBg,
        contentColor = palette.ink,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp)
                .testTag("orbit-login-sheet"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OrbitArrivalArt(palette, Modifier.fillMaxWidth().height(112.dp).clip(RoundedCornerShape(14.dp)))

            if (currentAccount != null) {
                Text(
                    text = solTr("${ai.sol.next.clientDisplayName} 账号中心", "${ai.sol.next.clientDisplayName} Account Center"),
                    style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )

                // Account Summary Card + Built-in DeepSeek Active Badge
                Sol3DSpatialCard(
                    shape = RoundedCornerShape(24.dp),
                    containerColor = if (palette.isDark) palette.surfaceHigh else Color.White,
                    borderColor = palette.border,
                    isDark = palette.isDark,
                    accentTint = providerAccent(currentAccount.provider),
                    elevation = if (palette.isDark) 6.dp else 10.dp,
                    contentPadding = PaddingValues(18.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(CircleShape)
                                    .background(providerAccent(currentAccount.provider)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = currentAccount.avatarInitial.take(2),
                                    style = SolType.BodyStrong.copy(fontSize = 17.sp),
                                    color = Color.White,
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = currentAccount.displayName,
                                        style = SolType.BodyStrong.copy(fontSize = 16.5.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Text(
                                        text = solTr(currentAccount.provider.label, currentAccount.provider.label),
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.onBlueContainer,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(palette.blueContainer)
                                            .padding(horizontal = 9.dp, vertical = 2.dp),
                                    )
                                }
                                Text(
                                    text = currentAccount.email
                                        .ifBlank { currentAccount.phoneMasked }
                                        .ifBlank { "UID: ${currentAccount.uid}" },
                                    style = SolType.Micro.copy(fontSize = 12.5.sp),
                                    color = palette.ink2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        // Green Entitlement Pill: ¥5.00 公益体验额度 / 自有模型随时切换
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = palette.greenSoft,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("orbit-account-deepseek-active"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OrbitIcon(OrbitIconKind.CHECK, palette.green, 14.dp)
                                Text(
                                    text = solTr(
                                        "已登录 · 可在模型设置中自由接入自有模型或本地模型",
                                        "Signed in · Connect BYOK APIs, subscriptions, or local models anytime",
                                    ),
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.green,
                                )
                            }
                        }
                    }
                }

                // Profile & Security Management Row: 修改昵称 | 修改密码
                val isPasswordAccount = currentAccount.requiresPasswordForAccountChanges
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AccountActionOutlinePill(
                        palette = palette,
                        label = solTr("修改昵称", "Edit Nickname"),
                        onClick = { editNameOpen = true },
                        modifier = Modifier.weight(1f).testTag("orbit-account-edit-name"),
                    )
                    if (isPasswordAccount) {
                        AccountActionOutlinePill(
                            palette = palette,
                            label = solTr("修改密码", "Change Password"),
                            onClick = { changePasswordOpen = true },
                            modifier = Modifier.weight(1f).testTag("orbit-account-change-password"),
                        )
                    }
                }

                // Settings Shortcuts Row
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AccountActionOutlinePill(
                        palette = palette,
                        label = solTr("模型与订阅 ›", "Models & Subscriptions ›"),
                        onClick = { onDismiss(); onOpenModelSettings() },
                        modifier = Modifier.weight(1f),
                    )
                    AccountActionOutlinePill(
                        palette = palette,
                        label = solTr("应用设置 ›", "App Settings ›"),
                        onClick = { onDismiss(); onOpenSettings() },
                        modifier = Modifier.weight(1f),
                    )
                }

                // Primary Actions Row: 退出登录 | 完成
                val signedOutMsg = solTr("已安全退出登录", "Signed out safely")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Sol3DFloatingPill(
                        onClick = {
                            authManager.signOut()
                            onDismiss()
                            onSignedInToast(signedOutMsg)
                        },
                        containerColor = palette.redSoft,
                        contentColor = palette.red,
                        isDark = palette.isDark,
                        extruded = false,
                        contentPadding = PaddingValues(vertical = 13.dp),
                        modifier = Modifier.weight(1f).testTag("orbit-account-sign-out"),
                    ) {
                        Text(
                            text = solTr("退出登录", "Sign Out"),
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            textAlign = TextAlign.Center,
                        )
                    }
                    Sol3DFloatingPill(
                        onClick = onDismiss,
                        containerColor = palette.blue,
                        contentColor = palette.onBlue,
                        isDark = palette.isDark,
                        extruded = true,
                        contentPadding = PaddingValues(vertical = 13.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = solTr("完成", "Done"),
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                TextButton(
                    onClick = { deleteAccountOpen = true },
                    modifier = Modifier.testTag("orbit-account-delete"),
                ) {
                    Text(
                        text = solTr("永久注销此账号", "Delete Account Permanently"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = solTr("登录或注册 ${ai.sol.next.clientDisplayName}", "Sign in or Register ${ai.sol.next.clientDisplayName}"),
                        style = SolType.Title.copy(fontSize = 21.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = solTr(
                            "支持手机号 / 邮箱安全注册登录，以及已就绪的快捷授权方式",
                            "Sign in securely with phone, email, or ready quick OAuth providers",
                        ),
                        style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 19.sp),
                        color = palette.ink2,
                        textAlign = TextAlign.Center,
                    )
                }

                DeepseekEntitlementBanner(palette = palette)

                val googleFallbackText = solTr(
                    "暂时无法打开 Google 登录，请使用上方其他登录方式",
                    "Google sign-in is unavailable. Please choose another sign-in method above.",
                )
                Box(Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        OrbitPasswordAuthForm(
                            palette = palette,
                            authManager = authManager,
                            externalNotice = googleFallbackNotice,
                            onClearExternalNotice = { googleFallbackNotice = null },
                            onRequestGooglePicker = {
                                googleFallbackNotice = null
                                onRequestGooglePicker {
                                    googleFallbackNotice = googleFallbackText
                                }
                            },
                            onSignedIn = { msg ->
                                onSignedInToast(msg)
                                onDismiss()
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.navigationBarsPadding().height(12.dp))
        }
    }

    if (editNameOpen && currentAccount != null) {
        EditDisplayNameDialog(
            palette = palette,
            authManager = authManager,
            initialName = currentAccount.displayName,
            onDismiss = { editNameOpen = false },
            onUpdated = { msg ->
                editNameOpen = false
                onSignedInToast(msg)
            },
        )
    }

    if (changePasswordOpen && currentAccount != null) {
        ChangePasswordDialog(
            palette = palette,
            authManager = authManager,
            onDismiss = { changePasswordOpen = false },
            onChanged = { msg ->
                changePasswordOpen = false
                onSignedInToast(msg)
            },
        )
    }

    if (deleteAccountOpen && currentAccount != null) {
        DeleteAccountConfirmDialog(
            palette = palette,
            authManager = authManager,
            requirePassword = currentAccount.requiresPasswordForAccountChanges,
            onDismiss = { deleteAccountOpen = false },
            onDeleted = { msg ->
                deleteAccountOpen = false
                onDismiss()
                onSignedInToast(msg)
            },
        )
    }
}

@Composable
private fun AccountActionOutlinePill(
    palette: OrbitPalette,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = if (palette.isDark) palette.surface else Color.White,
        border = BorderStroke(
            0.9.dp,
            sol3DFresnelRimBrush(isDark = palette.isDark, borderColor = palette.border),
        ),
        modifier = modifier,
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
            color = palette.ink,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(vertical = 11.dp),
        )
    }
}

@Composable
private fun DeepseekEntitlementBanner(palette: OrbitPalette) {
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val globalCopy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
    Row(
        modifier = Modifier.fillMaxWidth().testTag("orbit-login-deepseek-banner"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OrbitIcon(OrbitIconKind.CHECK, palette.blue, 16.dp)
        Text(globalCopy.loginDeepseekBanner, color = palette.ink2,
            style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.sp))
    }
}

private enum class AuthFormTab { OTP, PASSWORD_LOGIN, REGISTER }


// Read text in the field's restart scope. The parent owns each input across tab
// changes and reads its latest value only in callbacks, never on each keystroke.
@Composable
private fun LoginIdentifierField(
    palette: OrbitPalette,
    globalCopy: SolGlobalCopy,
    input: MutableState<String>,
    countryCode: String,
    busy: Boolean,
    onEdit: () -> Unit,
    otp: SolAccountAuthManager.AuthCapabilities?,
    onDialCode: (String) -> Unit,
) {
    val emailOnly = otp?.emailOtpReady == true && !otp.phoneOtpReady
    val phoneOnly = otp?.phoneOtpReady == true && !otp.emailOtpReady
    val japanese = ai.sol.next.i18n.LocalSolLanguage.current == ai.sol.next.i18n.SolLanguage.JA
    val focusManager = LocalFocusManager.current
    var ccMenuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!emailOnly && (phoneOnly || showLoginDialCode(input.value))) {
            Box {
                Surface(
                    onClick = { if (!busy) ccMenuOpen = true },
                    shape = RoundedCornerShape(12.dp),
                    color = palette.surface,
                    border = BorderStroke(0.8.dp, palette.border),
                    modifier = Modifier.height(56.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = countryCode,
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                        )
                        OrbitIcon(OrbitIconKind.CHEVRON_DOWN, palette.ink2, 12.dp)
                    }
                }
                DropdownMenu(
                    expanded = ccMenuOpen,
                    onDismissRequest = { ccMenuOpen = false },
                    containerColor = if (palette.isDark) palette.surfaceHigh else Color.White,
                ) {
                    SolAccountAuthManager.COUNTRY_CODES.forEach { (cc, region) ->
                        DropdownMenuItem(
                            text = { Text("$cc  $region", fontSize = 14.sp, color = palette.ink) },
                            onClick = {
                                onDialCode(cc)
                                ccMenuOpen = false
                            },
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = input.value,
            onValueChange = { raw ->
                input.value = raw.take(120)
                onEdit()
            },
            label = { Text(when {
                emailOnly -> if (japanese) "メールアドレス" else solTr("邮箱地址", "Email address")
                phoneOnly -> if (japanese) "電話番号" else solTr("手机号", "Phone number")
                else -> globalCopy.identifierLabel
            }) },
            placeholder = { Text(when {
                emailOnly -> "name@example.com"
                phoneOnly -> if (japanese) "電話番号を入力" else solTr("输入手机号", "Enter phone number")
                else -> globalCopy.identifierPlaceholder
            }) },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (phoneOnly) KeyboardType.Phone else KeyboardType.Email,
                imeAction = ImeAction.Next,
            ),
            keyboardActions = KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Down) },
            ),
            colors = orbitLoginFieldColors(palette),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .weight(1f)
                .testTag("orbit-login-identifier-input"),
        )
    }
}

@Composable
private fun LoginPasswordField(
    palette: OrbitPalette,
    globalCopy: SolGlobalCopy,
    input: MutableState<String>,
    visibility: MutableState<Boolean>,
    isRegisterMode: Boolean,
    busy: Boolean,
    onEdit: () -> Unit,
    submitAuth: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var passwordVisible by visibility
    OutlinedTextField(
        value = input.value,
        onValueChange = { raw ->
            input.value = raw.take(128)
            onEdit()
        },
        label = { Text(if (isRegisterMode) globalCopy.passwordCreateLabel else globalCopy.passwordLabel) },
        placeholder = { Text(globalCopy.passwordPlaceholder) },
        singleLine = true,
        enabled = !busy,
        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            PasswordEyeButton(
                visible = passwordVisible,
                tint = palette.ink2,
                onToggle = { passwordVisible = !passwordVisible },
            )
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = if (isRegisterMode) ImeAction.Next else ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(
            onNext = { focusManager.moveFocus(FocusDirection.Down) },
            onDone = { submitAuth() },
        ),
        colors = orbitLoginFieldColors(palette),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("orbit-login-password-input"),
    )
}

@Composable
private fun LoginCodeField(
    palette: OrbitPalette,
    input: MutableState<String>,
    otpHintLabel: String,
    isZh: Boolean,
    isZhTw: Boolean,
    busy: Boolean,
    onEdit: () -> Unit,
    submitAuth: () -> Unit,
    modifier: Modifier,
) {
    OutlinedTextField(
        value = input.value,
        onValueChange = { raw ->
            input.value = raw.filter { it.isDigit() }.take(6)
            onEdit()
        },
        label = { Text(otpHintLabel) },
        placeholder = { Text(if (ai.sol.next.i18n.LocalSolLanguage.current == ai.sol.next.i18n.SolLanguage.JA) "6 桁の数字を入力" else if (isZhTw) "輸入或貼上 6 位數字" else if (isZh) "输入或粘贴 6 位数字" else "Enter or paste 6 digits") },
        singleLine = true,
        enabled = !busy,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(
            onDone = { submitAuth() },
        ),
        colors = orbitLoginFieldColors(palette),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.testTag("orbit-login-otp-input"),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OrbitPasswordAuthForm(
    palette: OrbitPalette,
    authManager: SolAccountAuthManager,
    externalNotice: String?,
    onClearExternalNotice: () -> Unit,
    onRequestGooglePicker: () -> Unit,
    onSignedIn: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val isZh = activeLang == ai.sol.next.i18n.SolLanguage.ZH_CN || activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW
    val isZhTw = activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW
    val globalCopy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
    val mustAgreeLegalMsg = if (isZhTw) {
        "請先閱讀並勾選同意${globalCopy.legalTerms}${globalCopy.legalAnd}${globalCopy.legalPrivacy}"
    } else if (isZh) {
        "请先阅读并勾选同意${globalCopy.legalTerms}${globalCopy.legalAnd}${globalCopy.legalPrivacy}"
    } else {
        "Please read and agree to the ${globalCopy.legalTerms}${globalCopy.legalAnd}${globalCopy.legalPrivacy}"
    }

    var activeTab by remember { mutableStateOf(AuthFormTab.PASSWORD_LOGIN) }
    var countryCode by remember { mutableStateOf(globalCopy.defaultDialCode) }
    var userPickedDialCode by remember { mutableStateOf(false) }
    val identifierInput = remember { mutableStateOf("") }
    val identifier by identifierInput
    LaunchedEffect(activeLang) {
        if (!userPickedDialCode && identifier.isBlank()) {
            countryCode = ai.sol.next.i18n.SolGlobalEqualityCopy.dialCodeFor(activeLang)
        }
    }
    val otpCodeInput = remember { mutableStateOf("") }
    val otpCode by otpCodeInput
    var otpCooldownSec by remember { mutableIntStateOf(0) }
    var sendingCode by remember { mutableStateOf(false) }
    val passwordInput = remember { mutableStateOf("") }
    val password by passwordInput
    val passwordVisibility = remember { mutableStateOf(false) }
    var confirmPassword by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var confirmVisible by remember { mutableStateOf(false) }
    var agreedLegal by remember { mutableStateOf(false) }
    var legalDocDialog by remember { mutableStateOf<LegalDocKind?>(null) }
    var busy by remember { mutableStateOf(false) }
    var oauthBusyProvider by remember { mutableStateOf<SolAccountAuthManager.AuthProvider?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    LaunchedEffect(otpCooldownSec) {
        if (otpCooldownSec > 0) {
            delay(1_000L)
            otpCooldownSec = (otpCooldownSec - 1).coerceAtLeast(0)
        }
    }

    val isRegisterMode = activeTab == AuthFormTab.REGISTER
    val isOtpMode = activeTab == AuthFormTab.OTP
    val japanese = activeLang == ai.sol.next.i18n.SolLanguage.JA
    var authCaps by remember(authManager) { mutableStateOf(SolAccountAuthManager.AuthCapabilities()) }
    val codeIdentifierHint = when {
        authCaps.emailOtpReady && !authCaps.phoneOtpReady ->
            if (japanese) "有効なメールアドレスを入力してください。" else solTr("验证码仅支持邮箱，请输入有效的邮箱地址。", "Enter a valid email address to receive a code.")
        authCaps.phoneOtpReady && !authCaps.emailOtpReady ->
            if (japanese) "有効な電話番号を入力してください。" else solTr("验证码仅支持短信，请输入有效的手机号。", "Enter a valid phone number to receive a text code.")
        else -> if (japanese) "メールアドレスまたは電話番号を確認してください。" else solTr("请检查手机号或邮箱。", "Check your phone number or email address.")
    }
    fun checkCodeChannel(): Boolean {
        if (authCaps.acceptsCodeFor(identifier, countryCode)) return true
        isError = true
        statusMessage = codeIdentifierHint
        return false
    }
    fun triggerRequestCode() {
        if (busy || sendingCode || otpCooldownSec > 0 || !checkCodeChannel()) return
        keyboard?.hide()
        onClearExternalNotice()
        if (!agreedLegal) {
            isError = true
            statusMessage = mustAgreeLegalMsg
            return
        }
        scope.launch {
            sendingCode = true
            statusMessage = null
            val res = authManager.requestVerificationCode(identifier, countryCode)
            sendingCode = false
            isError = !res.ok
            statusMessage = res.message
            if (res.cooldownSeconds > 0 && (res.ok || res.statusCode == 429)) {
                otpCooldownSec = res.cooldownSeconds
            }
        }
    }

    fun submitAuth() {
        if (busy || sendingCode || (isOtpMode && !checkCodeChannel())) return
        keyboard?.hide()
        onClearExternalNotice()
        if (!agreedLegal) {
            isError = true
            statusMessage = mustAgreeLegalMsg
            return
        }
        scope.launch {
            busy = true
            statusMessage = null
            val res = when (activeTab) {
                AuthFormTab.OTP -> authManager.signInWithVerificationCode(
                    identifier = identifier,
                    verificationCode = otpCode,
                    displayName = displayName,
                    countryCode = countryCode,
                )
                AuthFormTab.REGISTER -> authManager.registerWithPassword(
                    identifier = identifier,
                    password = password,
                    confirmPassword = confirmPassword,
                    displayName = displayName,
                    countryCode = countryCode,
                )
                AuthFormTab.PASSWORD_LOGIN -> authManager.loginWithPassword(
                    identifier = identifier,
                    password = password,
                    countryCode = countryCode,
                )
            }
            busy = false
            isError = !res.ok
            statusMessage = res.message
            if (res.ok) {
                onSignedIn(res.message)
            }
        }
    }

    fun triggerThirdPartyOAuth(provider: SolAccountAuthManager.AuthProvider) {
        if (busy || oauthBusyProvider != null) return
        keyboard?.hide()
        onClearExternalNotice()
        if (!agreedLegal) {
            isError = true
            statusMessage = mustAgreeLegalMsg
            return
        }
        if (provider == SolAccountAuthManager.AuthProvider.GOOGLE) {
            statusMessage = null
            onRequestGooglePicker()
            return
        }
        scope.launch {
            oauthBusyProvider = provider
            statusMessage = null
            val res = authManager.startSocialOAuth(context, provider)
            oauthBusyProvider = null
            isError = !res.ok
            statusMessage = res.message
        }
    }

    // Live server-verified capabilities: ONLY render genuinely working channels (zero dead buttons!)
    var userTouchedTab by remember { mutableStateOf(false) }
    LaunchedEffect(authManager) {
        val fetched = runCatching { authManager.fetchAuthCapabilities() }.getOrNull()
        if (fetched != null) {
            authCaps = fetched
            // Auto-select OTP tab ONLY when the user hasn't interacted or started typing yet,
            // so async capability loads NEVER hijack an active password/email form!
            if ((fetched.phoneOtpReady || fetched.emailOtpReady) &&
                activeTab == AuthFormTab.PASSWORD_LOGIN &&
                !userTouchedTab &&
                identifier.isBlank() &&
                password.isBlank()
            ) {
                activeTab = AuthFormTab.OTP
            } else if (!fetched.phoneOtpReady && !fetched.emailOtpReady && activeTab == AuthFormTab.OTP) {
                activeTab = AuthFormTab.PASSWORD_LOGIN
            }
        }
    }
    val otpChannelAvailable = authCaps.phoneOtpReady || authCaps.emailOtpReady
    var githubDialogOpen by remember { mutableStateOf(false) }
    var githubTokenDraft by remember { mutableStateOf("") }
    var githubBusy by remember { mutableStateOf(false) }
    var githubErr by remember { mutableStateOf<String?>(null) }

    var resetDialogOpen by remember { mutableStateOf(false) }
    var resetEmailDraft by remember { mutableStateOf("") }
    var resetCodeDraft by remember { mutableStateOf("") }
    var resetNewPwdDraft by remember { mutableStateOf("") }
    var resetPwdVisible by remember { mutableStateOf(false) }
    var resetSendingCode by remember { mutableStateOf(false) }
    var resetCooldownSec by remember { mutableIntStateOf(0) }
    var resetBusy by remember { mutableStateOf(false) }
    var resetFeedback by remember { mutableStateOf<String?>(null) }
    var resetIsError by remember { mutableStateOf(false) }
    LaunchedEffect(resetCooldownSec) {
        if (resetCooldownSec > 0) {
            delay(1_000L)
            resetCooldownSec = (resetCooldownSec - 1).coerceAtLeast(0)
        }
    }

    var passcodeDialogOpen by remember { mutableStateOf(false) }
    var passcodeDraft by remember { mutableStateOf("") }
    var passcodeBusy by remember { mutableStateOf(false) }
    var passcodeErr by remember { mutableStateOf<String?>(null) }
    var quickStartBusy by remember { mutableStateOf(false) }

    // 1. Mature Adaptive Auth Mode Selector (shows OTP tab ONLY when server SMS/Email OTP is live!)
    val visibleTabs = remember(otpChannelAvailable, globalCopy) {
        buildList {
            if (otpChannelAvailable) add(Triple(AuthFormTab.OTP, globalCopy.tabOtp, "orbit-auth-tab-otp"))
            add(Triple(AuthFormTab.PASSWORD_LOGIN, globalCopy.tabPasswordLogin, "orbit-auth-tab-login"))
            add(Triple(AuthFormTab.REGISTER, globalCopy.tabRegister, "orbit-auth-tab-register"))
        }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(palette.blue.copy(alpha = if (palette.isDark) .12f else .065f)).padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        visibleTabs.forEach { (tab, label, tag) ->
            val selected = activeTab == tab
            Surface(
                onClick = {
                    if (!busy && !sendingCode) {
                        userTouchedTab = true
                        activeTab = tab
                        statusMessage = null
                        onClearExternalNotice()
                    }
                },
                shape = RoundedCornerShape(9.dp),
                color = if (selected) palette.surface else Color.Transparent,
                modifier = Modifier.weight(1f).testTag(tag),
            ) {
                Box(Modifier.heightIn(min = 42.dp).padding(vertical = 6.dp, horizontal = 3.dp),
                    contentAlignment = Alignment.Center) {
                    Text(
                        text = label, textAlign = TextAlign.Center,
                        style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 17.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                        color = if (selected) palette.blue else palette.ink2,
                    )
                }
            }
        }
    }

    val clearFeedback = {
        statusMessage = null
        onClearExternalNotice()
    }
    LoginIdentifierField(palette, globalCopy, identifierInput, countryCode, busy || sendingCode, {
        otpCodeInput.value = ""
        clearFeedback()
    }, authCaps.takeIf { isOtpMode }) { code ->
        otpCodeInput.value = ""
        countryCode = code
        userPickedDialCode = true
    }

    // 3a. Self-Written 6-Digit OTP Verification Section (auto-activates when SMS/Email OTP gateway is live!)
    if (isOtpMode) {
        val otpHintLabel = when {
            japanese && authCaps.phoneOtpReady && authCaps.emailOtpReady -> "6 桁の認証コード"
            japanese && authCaps.emailOtpReady -> "メール認証コード（6 桁）"
            japanese -> "SMS 認証コード（6 桁）"
            isZh && authCaps.phoneOtpReady && authCaps.emailOtpReady -> if (isZhTw) "6 位簡訊 / 電子郵件驗證碼" else "6 位短信 / 邮箱验证码"
            isZh && authCaps.emailOtpReady -> if (isZhTw) "6 位電子郵件驗證碼" else "6 位邮箱验证码"
            isZh -> if (isZhTw) "6 位簡訊驗證碼" else "6 位短信验证码"
            authCaps.phoneOtpReady && authCaps.emailOtpReady -> "6-digit SMS / Email Code"
            authCaps.emailOtpReady -> "6-digit Email Code"
            else -> "6-digit SMS Code"
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LoginCodeField(
                palette, otpCodeInput, otpHintLabel, isZh, isZhTw, busy, clearFeedback,
                ::submitAuth, Modifier.weight(1f),
            )

            Surface(
                onClick = ::triggerRequestCode,
                enabled = !busy && !sendingCode && otpCooldownSec == 0,
                shape = RoundedCornerShape(12.dp),
                color = if (otpCooldownSec > 0 || sendingCode) palette.surface else palette.blueContainer,
                border = BorderStroke(
                    0.8.dp,
                    if (otpCooldownSec > 0 || sendingCode) palette.border else palette.blue.copy(alpha = 0.35f),
                ),
                modifier = Modifier
                    .height(56.dp)
                    .testTag("orbit-login-get-code-btn"),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 13.dp),
                ) {
                    Text(
                        text = when {
                            japanese && sendingCode -> "送信中…"
                            sendingCode -> if (isZhTw) "傳送中…" else if (isZh) "发送中…" else "Sending…"
                            otpCooldownSec > 0 -> "${otpCooldownSec}s"
                            japanese -> "コード送信"
                            else -> if (isZhTw) "取得驗證碼" else if (isZh) "获取验证码" else "Get Code"
                        },
                        style = SolType.Micro.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (otpCooldownSec > 0 || sendingCode) palette.ink3 else palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        Text(
            text = when {
                japanese -> "初回認証でアカウントを作成します。ログイン後にモデルを選択できます。"
                ai.sol.next.BuildConfig.SOL_CODEX_MOBILE -> solTr(
                    "首次验证后自动注册。登录后可选择模型服务，或使用自己的模型。",
                    "Verification creates your account. You can then choose our model service or use your own model."
                )
                isZhTw -> "未註冊帳號通過驗證碼驗證後將自動建立，後續可在設定中接入自有模型或本地模型"
                isZh -> "未注册账号通过验证码验证后将自动创建，后续可在设置中接入自有模型或本地模型"
                else -> "New accounts are created automatically upon verification; enable public-welfare quota or BYOK models anytime"
            },
            style = SolType.Micro.copy(fontSize = 13.sp),
            color = palette.ink2,
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        LoginPasswordField(
            palette, globalCopy, passwordInput, passwordVisibility, isRegisterMode, busy, clearFeedback, ::submitAuth,
        )
        if (!isRegisterMode && authCaps.emailPasswordResetReady) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Text(
                    text = if (isZhTw) "忘記密碼？用電子郵件驗證碼重設" else if (isZh) "忘记密码？用邮箱验证码重置" else "Forgot password? Reset via email",
                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                    color = palette.blue,
                    modifier = Modifier
                        .clickable(enabled = !busy) {
                            resetEmailDraft = identifier.trim().takeIf { it.contains('@') }.orEmpty()
                            resetCodeDraft = ""
                            resetNewPwdDraft = ""
                            resetFeedback = null
                            resetIsError = false
                            resetDialogOpen = true
                        }
                        .padding(vertical = 2.dp, horizontal = 2.dp)
                        .testTag("orbit-login-forgot-password"),
                )
            }
        }
        if (isRegisterMode && authCaps.usernamePasswordReady) {
            Text(
                text = if (isZhTw) {
                    "支援手機號碼、電子郵件或自訂英文字母使用者名稱（3–24 位），免收簡訊即可註冊。"
                } else if (isZh) {
                    "支持手机号、邮箱或自定义英文字母用户名（3–24 位），免收短信即可注册。"
                } else {
                    "Register with phone, email, or a custom username (3–24 chars starting with a letter)."
                },
                style = SolType.Micro.copy(fontSize = 12.sp),
                color = palette.ink2,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    // 4. Registration Extras: Real-Time Password Strength Bar + Confirm Password + Optional Nickname
    AnimatedVisibility(visible = isRegisterMode) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Password feedback is only observed by the registration section.
            val confirmMismatch = isRegisterMode && confirmPassword.isNotEmpty() && password != confirmPassword
            if (password.isNotEmpty()) {
                val strength = remember(password) { SolAccountAuthManager.evaluatePasswordStrength(password) }
                PasswordStrengthBar(palette = palette, strength = strength)
            }

            OutlinedTextField(
                value = confirmPassword,
                onValueChange = { raw ->
                    confirmPassword = raw.take(128)
                    statusMessage = null
                },
                label = { Text(globalCopy.confirmPasswordLabel) },
                placeholder = { Text(globalCopy.passwordPlaceholder) },
                singleLine = true,
                enabled = !busy,
                isError = confirmMismatch,
                visualTransformation = if (confirmVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    PasswordEyeButton(
                        visible = confirmVisible,
                        tint = palette.ink2,
                        onToggle = { confirmVisible = !confirmVisible },
                    )
                },
                supportingText = if (confirmPassword.isNotEmpty()) {
                    {
                        Text(
                            text = if (confirmMismatch) {
                                if (isZhTw) "兩次輸入的密碼不一致" else if (isZh) "两次输入的密码不一致" else "Passwords do not match"
                            } else {
                                if (isZhTw) "✓ 兩次輸入的密碼一致" else if (isZh) "✓ 两次输入的密码一致" else "✓ Passwords match"
                            },
                            style = SolType.Micro.copy(fontSize = 13.sp),
                            color = if (confirmMismatch) palette.red else palette.green,
                        )
                    }
                } else null,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Next,
                ),
                keyboardActions = KeyboardActions(
                    onNext = { focusManager.moveFocus(FocusDirection.Down) },
                ),
                colors = orbitLoginFieldColors(palette),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-register-confirm-input"),
            )

            OutlinedTextField(
                value = displayName,
                onValueChange = { raw ->
                    displayName = raw.take(24)
                    statusMessage = null
                },
                label = { Text(globalCopy.nicknameLabel) },
                placeholder = {
                    Text(
                        if (isZhTw) "希望助手如何稱呼你（1–24 字）"
                        else if (isZh) "希望助手如何称呼你（1–24 字）"
                        else "How should Sol address you (1–24 chars)",
                    )
                },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { submitAuth() },
                ),
                colors = orbitLoginFieldColors(palette),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-register-nickname-input"),
            )
        }
    }

    // 5. Terms of Service & Privacy Policy Agreement Row
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = agreedLegal,
            onCheckedChange = {
                agreedLegal = it
                if (it && isError) statusMessage = null
            },
            colors = CheckboxDefaults.colors(
                checkedColor = palette.blue,
                checkmarkColor = palette.onBlue,
                uncheckedColor = palette.ink3,
            ),
            modifier = Modifier
                .size(32.dp)
                .testTag("orbit-auth-agreement-checkbox"),
        )
        Spacer(Modifier.width(4.dp))
        FlowRow(
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text = globalCopy.legalPrefix,
                style = SolType.Micro.copy(fontSize = 13.sp),
                color = palette.ink2,
                modifier = Modifier.clickable { agreedLegal = !agreedLegal },
            )
            Text(
                text = globalCopy.legalTerms,
                style = SolType.Micro.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = TextDecoration.Underline,
                ),
                color = palette.blue,
                modifier = Modifier
                    .clickable { legalDocDialog = LegalDocKind.TERMS }
                    .testTag("orbit-auth-open-terms"),
            )
            Text(
                text = globalCopy.legalAnd,
                style = SolType.Micro.copy(fontSize = 13.sp),
                color = palette.ink2,
            )
            Text(
                text = globalCopy.legalPrivacy,
                style = SolType.Micro.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = TextDecoration.Underline,
                ),
                color = palette.blue,
                modifier = Modifier
                    .clickable { legalDocDialog = LegalDocKind.PRIVACY }
                    .testTag("orbit-auth-open-privacy"),
            )
        }
    }

    val feedbackMessage = statusMessage?.takeIf { it.isNotBlank() } ?: externalNotice
    val feedbackIsError = if (!statusMessage.isNullOrBlank()) isError else !externalNotice.isNullOrBlank()
    if (!feedbackMessage.isNullOrBlank()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (feedbackIsError) palette.redSoft else palette.greenSoft,
            border = BorderStroke(
                0.75.dp,
                if (feedbackIsError) palette.red.copy(alpha = 0.35f) else palette.green.copy(alpha = 0.35f),
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = feedbackMessage,
                style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 17.sp),
                color = if (feedbackIsError) palette.red else palette.green,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }

    Surface(
        onClick = ::submitAuth,
        enabled = !busy && !sendingCode,
        color = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) palette.ink.copy(alpha = if (busy) .72f else 1f)
            else if (busy) palette.blue.copy(alpha = .72f) else palette.blue,
        contentColor = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) palette.bg else palette.onBlue,
        shape = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) CircleShape else RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().testTag("orbit-login-submit"),
    ) {
        Row(Modifier.heightIn(min = 54.dp).padding(vertical = 12.dp, horizontal = 16.dp),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (busy) {
            CircularProgressIndicator(
                color = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) palette.bg else palette.onBlue,
                strokeWidth = 2.dp,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = when {
                busy && isRegisterMode -> if (isZhTw) "正在建立帳號…" else if (isZh) "正在创建账号…" else "Creating account…"
                busy && isOtpMode -> if (isZhTw) "正在驗證驗證碼…" else if (isZh) "正在校验验证码…" else "Verifying code…"
                busy -> if (isZhTw) "正在驗證登入…" else if (isZh) "正在验证登录…" else "Signing in…"
                isOtpMode -> if (isZhTw) "驗證並登入" else if (isZh) "验证并登录" else globalCopy.tabOtp
                isRegisterMode -> if (isZhTw) "立即註冊並登入" else if (isZh) "立即注册并登录" else globalCopy.tabRegister
                else -> if (isZhTw) "立即登入" else if (isZh) "立即登录" else globalCopy.stepLogin
            },
            style = SolType.BodyStrong.copy(fontSize = 16.sp, lineHeight = 22.sp),
            textAlign = TextAlign.Center,
        )
        }
    }

    // 7. Live-Only Multi-Channel Login & Quick Registration Dock (ONLY renders genuinely live channels!)
    val liveProviders = remember(authCaps) {
        buildList {
            if (authCaps.googleWebReady) add(SolAccountAuthManager.AuthProvider.GOOGLE)
            if (authCaps.githubReady) add(SolAccountAuthManager.AuthProvider.GITHUB)
            if (authCaps.wechatReady) add(SolAccountAuthManager.AuthProvider.WECHAT)
            if (authCaps.qqReady) add(SolAccountAuthManager.AuthProvider.QQ)
            if (authCaps.feishuReady) add(SolAccountAuthManager.AuthProvider.FEISHU)
        }
    }
    if (liveProviders.isNotEmpty() || authCaps.quickPasscodeReady) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HorizontalDivider(Modifier.weight(1f), thickness = 0.5.dp, color = palette.hairline)
            Text(
                text = if (japanese) "その他の登録・ログイン方法" else if (isZhTw) "其他註冊與登入方式" else if (isZh) "其他注册与登录方式" else if (activeLang == ai.sol.next.i18n.SolLanguage.RU) "Другие способы входа" else "More Sign-In & Sign-Up Options",
                style = SolType.Micro.copy(fontSize = 13.sp),
                color = palette.ink2,
            )
            HorizontalDivider(Modifier.weight(1f), thickness = 0.5.dp, color = palette.hairline)
        }

        if (authCaps.quickPasscodeReady) {
            Row(
                modifier = Modifier.fillMaxWidth().testTag("orbit-passcode-auth-row"),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    onClick = {
                        if (busy || quickStartBusy) return@Surface
                        keyboard?.hide()
                        onClearExternalNotice()
                        if (!agreedLegal) {
                            isError = true
                            statusMessage = mustAgreeLegalMsg
                            return@Surface
                        }
                        scope.launch {
                            quickStartBusy = true
                            statusMessage = null
                            val res = authManager.quickStartPasscodeAccount(displayName)
                            quickStartBusy = false
                            isError = !res.ok
                            statusMessage = res.message
                            if (res.ok) onSignedIn(res.message)
                        }
                    },
                    enabled = !busy && !quickStartBusy,
                    shape = RoundedCornerShape(12.dp),
                    color = palette.blueContainer,
                    border = BorderStroke(.8.dp, palette.blue.copy(alpha = 0.3f)),
                    modifier = Modifier.weight(1f).testTag("orbit-login-quick-start"),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (quickStartBusy) {
                            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp), color = palette.onBlueContainer)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            text = if (quickStartBusy) {
                                solTr("生成账号中…", "Creating…")
                            } else if (isZhTw) {
                                "⚡ 免信箱一鍵註冊"
                            } else if (isZh) {
                                "⚡ 免邮箱一键注册"
                            } else {
                                "⚡ Instant Passcode"
                            },
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                Surface(
                    onClick = {
                        if (busy || quickStartBusy) return@Surface
                        keyboard?.hide()
                        onClearExternalNotice()
                        if (!agreedLegal) {
                            isError = true
                            statusMessage = mustAgreeLegalMsg
                            return@Surface
                        }
                        passcodeDraft = ""
                        passcodeErr = null
                        passcodeDialogOpen = true
                    },
                    enabled = !busy && !quickStartBusy,
                    shape = RoundedCornerShape(12.dp),
                    color = palette.surface,
                    border = BorderStroke(.8.dp, palette.border),
                    modifier = Modifier.weight(1f).testTag("orbit-login-passcode-btn"),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (isZhTw) "🔑 通行碼登入" else if (isZh) "🔑 通行码登录" else "🔑 Passcode Sign-In",
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }

        if (liveProviders.isNotEmpty()) FlowRow(
            modifier = Modifier.fillMaxWidth().testTag("orbit-social-oauth-row"),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            maxItemsInEachRow = 2,
        ) {
            liveProviders.forEach { prov ->
                val loadingThis = oauthBusyProvider == prov
                Surface(
                    onClick = {
                        if (prov == SolAccountAuthManager.AuthProvider.GITHUB) {
                            if (!agreedLegal) {
                                isError = true
                                statusMessage = mustAgreeLegalMsg
                            } else {
                                githubErr = null
                                githubDialogOpen = true
                            }
                        } else {
                            triggerThirdPartyOAuth(prov)
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = palette.surface,
                    border = BorderStroke(.8.dp, palette.border),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("orbit-login-${prov.code}"),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 6.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                            if (loadingThis) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp), color = providerAccent(prov))
                            } else {
                                when (prov) {
                                    SolAccountAuthManager.AuthProvider.WECHAT -> WeChatBrandLogo(20.dp)
                                    SolAccountAuthManager.AuthProvider.QQ -> QqBrandLogo(20.dp)
                                    SolAccountAuthManager.AuthProvider.FEISHU -> FeishuBrandLogo(20.dp)
                                    SolAccountAuthManager.AuthProvider.GITHUB -> OrbitIcon(OrbitIconKind.POP_OUT, palette.ink, 17.dp)
                                    else -> GoogleBrandLogo(18.dp)
                                }
                            }
                        }
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = if (prov == SolAccountAuthManager.AuthProvider.GITHUB) "GitHub" else prov.label,
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }

    if (githubDialogOpen) {
        AlertDialog(
            onDismissRequest = { if (!githubBusy) githubDialogOpen = false },
            containerColor = palette.sheetBg,
            title = { Text(solTr("GitHub 账号快捷登录", "Sign In with GitHub"), style = SolType.Title.copy(fontSize = 17.sp), color = palette.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = solTr(
                            "登录时，令牌将发送给 GitHub 和 ${ai.sol.next.clientDisplayName} 的账号服务进行验证。登录成功后还会在此设备上连接 GitHub 仓库。",
                            "Your token will be sent to GitHub and the account service for verification. Signing in also connects GitHub repositories on this device.",
                        ),
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink2,
                    )
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse("https://github.com/settings/tokens/new?scopes=read:user,user:email&description=codex-go"),
                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                    ) {
                        Text(
                            solTr("去 GitHub 一键生成 Token（自动预填权限）↗", "Create GitHub Token in browser ↗"),
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                        )
                    }
                    OutlinedTextField(
                        value = githubTokenDraft,
                        onValueChange = { githubTokenDraft = it.trim(); githubErr = null },
                        label = { Text("GitHub Token (ghp_ / github_pat_)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = orbitLoginFieldColors(palette),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!githubErr.isNullOrBlank()) {
                        Text(githubErr!!, style = SolType.Micro.copy(fontSize = 12.sp), color = palette.red)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !githubBusy && githubTokenDraft.length >= 16,
                    onClick = {
                        scope.launch {
                            githubBusy = true
                            val res = authManager.signInWithGitHubToken(githubTokenDraft)
                            if (res.ok) {
                                // Also connect SolGitHubManager automatically so repos/issues work right away!
                                val appCtx = context.applicationContext as? ai.sol.next.SolNextApp
                                appCtx?.githubHub?.connectWithToken(githubTokenDraft)
                                githubBusy = false
                                githubDialogOpen = false
                                onSignedIn(res.message)
                            } else {
                                githubBusy = false
                                githubErr = res.message
                            }
                        }
                    },
                ) { Text(if (githubBusy) solTr("验证中…", "Verifying…") else solTr("登录", "Sign In")) }
            },
            dismissButton = {
                TextButton(enabled = !githubBusy, onClick = { githubDialogOpen = false }) { Text(solTr("取消", "Cancel")) }
            },
        )
    }

    if (resetDialogOpen) {
        AlertDialog(
            onDismissRequest = { if (!resetBusy && !resetSendingCode) resetDialogOpen = false },
            containerColor = palette.sheetBg,
            title = {
                Text(
                    if (isZhTw) "電子郵件驗證碼重設密碼" else if (isZh) "邮箱验证码重置密码" else "Reset Password via Email",
                    style = SolType.Title.copy(fontSize = 17.sp),
                    color = palette.ink,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = resetEmailDraft,
                        onValueChange = { resetEmailDraft = it.trim().take(120); resetFeedback = null },
                        label = { Text(solTr("绑定邮箱地址", "Account email")) },
                        placeholder = { Text("name@example.com") },
                        singleLine = true,
                        enabled = !resetBusy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        colors = orbitLoginFieldColors(palette),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = resetCodeDraft,
                            onValueChange = { resetCodeDraft = it.filter(Char::isDigit).take(6); resetFeedback = null },
                            label = { Text(solTr("6 位验证码", "6-digit code")) },
                            singleLine = true,
                            enabled = !resetBusy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            colors = orbitLoginFieldColors(palette),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            enabled = !resetBusy && !resetSendingCode && resetCooldownSec == 0,
                            onClick = {
                                scope.launch {
                                    resetSendingCode = true
                                    resetFeedback = null
                                    val res = authManager.requestEmailOtp(resetEmailDraft)
                                    resetSendingCode = false
                                    resetIsError = !res.ok
                                    resetFeedback = res.message
                                    if (res.cooldownSeconds > 0 && (res.ok || res.statusCode == 429)) {
                                        resetCooldownSec = res.cooldownSeconds
                                    }
                                }
                            },
                        ) {
                            Text(
                                when {
                                    resetSendingCode -> solTr("发送中…", "Sending…")
                                    resetCooldownSec > 0 -> "${resetCooldownSec}s"
                                    else -> solTr("获取验证码", "Send Code")
                                },
                                color = palette.blue,
                            )
                        }
                    }
                    OutlinedTextField(
                        value = resetNewPwdDraft,
                        onValueChange = { resetNewPwdDraft = it.take(128); resetFeedback = null },
                        label = { Text(solTr("新密码（至少 6 位）", "New password (6+ chars)")) },
                        singleLine = true,
                        enabled = !resetBusy,
                        visualTransformation = if (resetPwdVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            PasswordEyeButton(
                                visible = resetPwdVisible,
                                tint = palette.ink2,
                                onToggle = { resetPwdVisible = !resetPwdVisible },
                            )
                        },
                        colors = orbitLoginFieldColors(palette),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!resetFeedback.isNullOrBlank()) {
                        Text(
                            resetFeedback!!,
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.sp),
                            color = if (resetIsError) palette.red else palette.green,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !resetBusy && resetCodeDraft.length == 6 && resetNewPwdDraft.length >= SolAccountAuthManager.MIN_PASSWORD_LENGTH,
                    onClick = {
                        scope.launch {
                            resetBusy = true
                            resetFeedback = null
                            val res = authManager.resetPasswordWithCode(
                                identifier = resetEmailDraft,
                                verificationCode = resetCodeDraft,
                                newPassword = resetNewPwdDraft,
                            )
                            resetBusy = false
                            resetIsError = !res.ok
                            resetFeedback = res.message
                            if (res.ok) {
                                resetDialogOpen = false
                                onSignedIn(res.message)
                            }
                        }
                    },
                ) { Text(if (resetBusy) solTr("重置中…", "Resetting…") else solTr("确认重置并登录", "Reset & Sign In")) }
            },
            dismissButton = {
                TextButton(enabled = !resetBusy, onClick = { resetDialogOpen = false }) { Text(solTr("取消", "Cancel")) }
            },
        )
    }

    if (passcodeDialogOpen) {
        AlertDialog(
            onDismissRequest = { if (!passcodeBusy) passcodeDialogOpen = false },
            containerColor = palette.sheetBg,
            title = {
                Text(
                    if (isZhTw) "通行碼快速登入" else if (isZh) "通行码快速登录" else "Sign In with Passcode",
                    style = SolType.Title.copy(fontSize = 17.sp),
                    color = palette.ink,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = solTr(
                            "粘贴此前「免邮箱一键注册」生成的 16 位通行码（格式如 SOL-XXXX-XXXX-XXXX-XXXX），即可跨设备恢复云端账号。",
                            "Paste the 16-character recovery passcode (SOL-XXXX-XXXX-XXXX-XXXX) created via Instant Passcode to sign back in.",
                        ),
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink2,
                    )
                    OutlinedTextField(
                        value = passcodeDraft,
                        onValueChange = { passcodeDraft = it.trim().take(32); passcodeErr = null },
                        label = { Text(solTr("16 位通行码", "Recovery passcode")) },
                        placeholder = { Text("SOL-XXXX-XXXX-XXXX-XXXX") },
                        singleLine = true,
                        enabled = !passcodeBusy,
                        colors = orbitLoginFieldColors(palette),
                        modifier = Modifier.fillMaxWidth().testTag("orbit-passcode-input"),
                    )
                    if (!passcodeErr.isNullOrBlank()) {
                        Text(passcodeErr!!, style = SolType.Micro.copy(fontSize = 12.sp), color = palette.red)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !passcodeBusy && passcodeDraft.length >= 16,
                    onClick = {
                        scope.launch {
                            passcodeBusy = true
                            passcodeErr = null
                            val res = authManager.loginWithPasscode(passcodeDraft)
                            passcodeBusy = false
                            if (res.ok) {
                                passcodeDialogOpen = false
                                onSignedIn(res.message)
                            } else {
                                passcodeErr = res.message
                            }
                        }
                    },
                ) { Text(if (passcodeBusy) solTr("验证中…", "Verifying…") else solTr("登录", "Sign In")) }
            },
            dismissButton = {
                TextButton(enabled = !passcodeBusy, onClick = { passcodeDialogOpen = false }) { Text(solTr("取消", "Cancel")) }
            },
        )
    }

    legalDocDialog?.let { kind ->
        LegalDocumentDialog(
            palette = palette,
            kind = kind,
            onDismiss = { legalDocDialog = null },
            onAgree = {
                agreedLegal = true
                if (isError) statusMessage = null
                legalDocDialog = null
            },
        )
    }
}

@Composable
private fun PasswordStrengthBar(
    palette: OrbitPalette,
    strength: PasswordStrength,
) {
    val activeColor = when (strength) {
        PasswordStrength.STRONG -> palette.green
        PasswordStrength.MEDIUM -> Color(0xFFE59900)
        else -> palette.red
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (idx in 1..3) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(4.dp)
                        .clip(SolShapes.Pill)
                        .background(if (strength.level >= idx) activeColor else palette.border),
                )
            }
        }
        Text(
            text = when (strength) {
                PasswordStrength.STRONG -> solTr("密码强度：强（安全性高）", "Password strength: Strong")
                PasswordStrength.MEDIUM -> solTr("密码强度：中（可进一步加入大小写或符号）", "Password strength: Medium (add mixed case or symbols)")
                else -> solTr("密码强度：弱（建议至少 8 位并包含字母与数字）", "Password strength: Weak (use 8+ chars with letters & digits)")
            },
            style = SolType.Micro.copy(fontSize = 11.5.sp),
            color = activeColor,
        )
    }
}

@Composable
private fun PasswordEyeButton(
    visible: Boolean,
    tint: Color,
    onToggle: () -> Unit,
) {
    val toggleDesc = if (visible) solTr("隐藏密码", "Hide password") else solTr("显示密码", "Show password")
    IconButton(
        onClick = onToggle,
        modifier = Modifier.semantics {
            contentDescription = toggleDesc
        },
    ) {
        Canvas(Modifier.size(20.dp)) {
            val w = size.width
            val h = size.height
            val stroke = Stroke(width = w * 0.09f, cap = StrokeCap.Round)
            drawArc(
                color = tint,
                startAngle = 205f,
                sweepAngle = 130f,
                useCenter = false,
                topLeft = Offset(w * 0.08f, h * 0.22f),
                size = Size(w * 0.84f, h * 0.68f),
                style = stroke,
            )
            drawArc(
                color = tint,
                startAngle = 25f,
                sweepAngle = 130f,
                useCenter = false,
                topLeft = Offset(w * 0.08f, h * 0.10f),
                size = Size(w * 0.84f, h * 0.68f),
                style = stroke,
            )
            drawCircle(
                color = tint,
                radius = w * 0.14f,
                center = Offset(w * 0.50f, h * 0.50f),
                style = stroke,
            )
            if (!visible) {
                drawLine(
                    color = tint,
                    start = Offset(w * 0.18f, h * 0.82f),
                    end = Offset(w * 0.82f, h * 0.18f),
                    strokeWidth = w * 0.09f,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

private enum class LegalDocKind { TERMS, PRIVACY }

@Composable
private fun LegalDocumentDialog(
    palette: OrbitPalette,
    kind: LegalDocKind,
    onDismiss: () -> Unit,
    onAgree: () -> Unit,
) {
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val isZh = activeLang == ai.sol.next.i18n.SolLanguage.ZH_CN || activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW
    val title = if (kind == LegalDocKind.TERMS) {
        solTr("${ai.sol.next.clientDisplayName} 用户服务协议", "${ai.sol.next.clientDisplayName} Terms of Service")
    } else {
        solTr("${ai.sol.next.clientDisplayName} 隐私保护政策", "${ai.sol.next.clientDisplayName} Privacy Policy")
    }
    val rawContent = if (kind == LegalDocKind.TERMS) {
        if (isZh) {
            """
            欢迎使用 ${ai.sol.next.clientDisplayName} 智能个人助理与跨应用自动化服务。为保障您的合法权益，请在注册或登录前仔细阅读本协议：

            一、账号注册与安全规范
            1. 您可使用本人合法持有的手机号码、电子邮箱或系统授权的 Google 账号完成注册与登录。
            2. 请妥善保管您的账号密码。云端仅保存加盐 PBKDF2-HMAC-SHA256 密码摘要，任何工作人员均无法获知您的明文密码。

            二、自有模型与自动化服务
            1. 您可在模型设置中自由接入第三方大模型 API Key、套餐服务或本地模型，随时切换与管理。
            2. 跨应用自动化、AI 电话代接与定时任务功能均在您明确下达指令或手动开启开关后执行，涉及支付、转账、删除等敏感动作默认受安全护盾保护并需您本人确认。

            三、合规使用承诺
            1. 请勿利用本服务从事违反法律法规、侵害他人隐私、批量恶意骚扰或破坏计算机信息系统的行为。
            2. 您可随时在「账号中心」修改昵称、修改登录密码、退出登录或一键永久注销账号。
            """.trimIndent()
        } else {
            """
            Welcome to ${ai.sol.next.clientDisplayName} AI Assistant and cross-app automation. Please review these Terms before signing in:

            1. Account & Security
            • You may register or sign in with your phone number, email address, or authorized OAuth provider.
            • Passwords are stored exclusively as salted PBKDF2-HMAC-SHA256 hashes; plain-text passwords are never stored.

            2. Custom Models & Automation
            • You may connect your own third-party API keys, subscriptions, or local models anytime in Model Settings.
            • Cross-app automation, AI calls, and scheduled routines run only at your explicit instruction or toggle; payments, transfers, and destructive actions are guarded by confirmation shields.

            3. Acceptable Use & Account Control
            • Do not use ${ai.sol.next.clientDisplayName} for illegal activity, privacy violations, or abusive automation.
            • You may update your display name, change your password, sign out, or permanently delete your account anytime in Account Center.
            """.trimIndent()
        }
    } else {
        if (isZh) {
            """
            ${ai.sol.next.clientDisplayName} 始终将用户隐私与端侧数据安全置于首位。我们严格遵循「最小必要、端侧优先、硬件加密、透明可控」原则：

            一、我们收集与加密存储的信息
            1. 账号基础凭证：仅保存您主动提供的手机号或邮箱标识、昵称及高强度单向哈希摘要；本机登录令牌采用 Android Keystore AES-256-GCM 硬件密钥加密保存。
            2. 个人记忆与对话记录：对话历史、任务报告与个人偏好记忆默认保存在您的手机本地沙盒中（核心隐私库经 AES-256-GCM 加密），并在外发云端模型前经过本机隐私防火墙自动脱敏身份证号、银行卡号及密钥信息。

            二、系统权限用途说明
            1. 麦克风与语音：用于 24kHz 端侧神经网络语音识别与实时对话交互。
            2. 无障碍服务与悬浮窗：仅在您发起跨应用任务时用于理解界面结构并完成操作，绝不采集密码输入框内容。
            3. 通知与通话权限：仅在您主动开启通知播报或 AI 电话代接时在端侧工作，验证码数字播报时默认自动隐藏。

            三、您的权利与账号注销
            您可随时在「设置」或「账号中心」清空本地记忆、修改个人资料、修改密码，或点击「永久注销此账号」立即删除云端账号记录及全部会话。
            """.trimIndent()
        } else {
            """
            ${ai.sol.next.clientDisplayName} prioritizes your privacy and on-device data security under data-minimization and hardware-encryption principles:

            1. Encrypted Data Storage
            • Account credentials store only your chosen identifier, display name, and salted hash; local tokens are hardware-encrypted with Android Keystore AES-256-GCM.
            • Chat history, reports, and personal memory stay in your local app sandbox by default, and sensitive identifiers/keys are redacted before outbound model requests.

            2. Permission Usage
            • Microphone: Used strictly for live voice dialogue and on-device speech recognition when activated.
            • Accessibility & Overlay: Used only when you launch cross-app tasks; password fields are never captured.
            • Notifications & Calls: Optional on-device features enabled only by your explicit toggle; OTP codes are masked during readout.

            3. Your Rights
            • You can clear local memory, edit profile details, change your password, or permanently delete your account and sessions anytime in Settings or Account Center.
            """.trimIndent()
        }
    }
    val content = if (activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW) {
        ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, rawContent, rawContent)
    } else {
        rawContent
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = if (palette.isDark) palette.surface else Color.White,
        title = {
            Text(title, style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold), color = palette.ink)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = content,
                    style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 20.sp),
                    color = palette.ink2,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(solTr("关闭", "Close"), color = palette.ink2)
            }
        },
        confirmButton = {
            TextButton(onClick = onAgree) {
                Text(solTr("同意并继续", "Agree & Continue"), fontWeight = FontWeight.SemiBold, color = palette.blue)
            }
        },
    )
}

@Composable
private fun EditDisplayNameDialog(
    palette: OrbitPalette,
    authManager: SolAccountAuthManager,
    initialName: String,
    onDismiss: () -> Unit,
    onUpdated: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initialName) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = if (palette.isDark) palette.surface else Color.White,
        title = { Text(solTr("修改账号昵称", "Edit Display Name"), style = SolType.Title.copy(fontSize = 18.sp), color = palette.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(24); err = null },
                    label = { Text(solTr("新昵称（1–24 个字符）", "New display name (1–24 chars)")) },
                    singleLine = true,
                    enabled = !busy,
                    colors = orbitLoginFieldColors(palette),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!err.isNullOrBlank()) {
                    Text(err.orEmpty(), style = SolType.Micro.copy(fontSize = 12.sp), color = palette.red)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(solTr("取消", "Cancel"), color = palette.ink2) }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        val res = authManager.updateDisplayName(name)
                        busy = false
                        if (res.ok) onUpdated(res.message) else err = res.message
                    }
                },
            ) {
                Text(if (busy) solTr("保存中…", "Saving…") else solTr("保存", "Save"), fontWeight = FontWeight.SemiBold, color = palette.blue)
            }
        },
    )
}

@Composable
private fun ChangePasswordDialog(
    palette: OrbitPalette,
    authManager: SolAccountAuthManager,
    onDismiss: () -> Unit,
    onChanged: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var oldPwd by remember { mutableStateOf("") }
    var newPwd by remember { mutableStateOf("") }
    var confirmPwd by remember { mutableStateOf("") }
    var showPwd by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = if (palette.isDark) palette.surface else Color.White,
        title = { Text(solTr("修改登录密码", "Change Password"), style = SolType.Title.copy(fontSize = 18.sp), color = palette.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = oldPwd,
                    onValueChange = { oldPwd = it.take(128); err = null },
                    label = { Text(solTr("当前原密码", "Current Password")) },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                    colors = orbitLoginFieldColors(palette),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newPwd,
                    onValueChange = { newPwd = it.take(128); err = null },
                    label = { Text(solTr("新密码（至少 6 位）", "New Password (min 6 chars)")) },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        PasswordEyeButton(showPwd, palette.ink2) { showPwd = !showPwd }
                    },
                    colors = orbitLoginFieldColors(palette),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirmPwd,
                    onValueChange = { confirmPwd = it.take(128); err = null },
                    label = { Text(solTr("确认新密码", "Confirm New Password")) },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                    colors = orbitLoginFieldColors(palette),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!err.isNullOrBlank()) {
                    Text(err.orEmpty(), style = SolType.Micro.copy(fontSize = 12.sp), color = palette.red)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(solTr("取消", "Cancel"), color = palette.ink2) }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        val res = authManager.changePassword(oldPwd, newPwd, confirmPwd)
                        busy = false
                        if (res.ok) onChanged(res.message) else err = res.message
                    }
                },
            ) {
                Text(if (busy) solTr("提交中…", "Submitting…") else solTr("确认修改", "Update Password"), fontWeight = FontWeight.SemiBold, color = palette.blue)
            }
        },
    )
}

@Composable
private fun DeleteAccountConfirmDialog(
    palette: OrbitPalette,
    authManager: SolAccountAuthManager,
    requirePassword: Boolean,
    onDismiss: () -> Unit,
    onDeleted: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pwd by remember { mutableStateOf("") }
    var showPwd by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = if (palette.isDark) palette.surface else Color.White,
        title = { Text(solTr("确认永久注销账号？", "Permanently Delete Account?"), style = SolType.Title.copy(fontSize = 18.sp), color = palette.red) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = solTr(
                        "注销后将立即永久删除您的云端账号资料与全部登录会话，并清除本机加密登录凭证。此操作不可恢复。",
                        "Deleting your account permanently erases your cloud profile, all active sessions, and local encrypted credentials. This action cannot be undone.",
                    ),
                    style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = palette.ink2,
                )
                if (requirePassword) {
                    OutlinedTextField(
                        value = pwd,
                        onValueChange = { pwd = it.take(128); err = null },
                        label = { Text(solTr("输入当前登录密码确认注销", "Enter current password to confirm")) },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            PasswordEyeButton(showPwd, palette.ink2) { showPwd = !showPwd }
                        },
                        colors = orbitLoginFieldColors(palette),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (!err.isNullOrBlank()) {
                    Text(err.orEmpty(), style = SolType.Micro.copy(fontSize = 12.sp), color = palette.red)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(solTr("保留账号", "Keep Account"), color = palette.ink2) }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        val res = authManager.deleteAccount(pwd)
                        busy = false
                        if (res.ok) onDeleted(res.message) else err = res.message
                    }
                },
            ) {
                Text(if (busy) solTr("正在注销…", "Deleting…") else solTr("确认永久注销", "Delete Permanently"), fontWeight = FontWeight.SemiBold, color = palette.red)
            }
        },
    )
}

@Composable
private fun orbitLoginFieldColors(palette: OrbitPalette) = OutlinedTextFieldDefaults.colors(
    focusedTextColor = palette.ink,
    unfocusedTextColor = palette.ink,
    focusedBorderColor = palette.blue,
    unfocusedBorderColor = palette.border,
    focusedLabelColor = palette.blue,
    unfocusedLabelColor = palette.ink2,
    focusedPlaceholderColor = palette.ink3,
    unfocusedPlaceholderColor = palette.ink3,
    cursorColor = palette.blue,
    focusedContainerColor = palette.surface,
    unfocusedContainerColor = palette.surface,
)

private fun providerAccent(provider: SolAccountAuthManager.AuthProvider): Color = when (provider) {
    SolAccountAuthManager.AuthProvider.PHONE -> Color(0xFF1A73E8)
    SolAccountAuthManager.AuthProvider.EMAIL -> Color(0xFF5F6368)
    SolAccountAuthManager.AuthProvider.USERNAME -> Color(0xFF1F6FEB)
    SolAccountAuthManager.AuthProvider.PASSCODE -> Color(0xFF238636)
    SolAccountAuthManager.AuthProvider.WECHAT -> Color(0xFF07C160)
    SolAccountAuthManager.AuthProvider.QQ -> Color(0xFF12B7F5)
    SolAccountAuthManager.AuthProvider.FEISHU -> Color(0xFF00B8A9)
    SolAccountAuthManager.AuthProvider.GOOGLE -> Color(0xFF4285F4)
    SolAccountAuthManager.AuthProvider.GITHUB -> Color(0xFF373E47)
}

@Composable
internal fun SolPasscodeBackupDialog(
    app: ai.sol.next.SolNextApp,
    codeToSave: String,
    isDark: Boolean,
) {
    var copied by remember(codeToSave) { mutableStateOf(false) }
    val palette = rememberOrbitPalette(isDark)
    AlertDialog(
        onDismissRequest = {},
        containerColor = palette.sheetBg,
        title = {
            Text(
                solTr("请保存你的专属通行码", "Save your recovery passcode"),
                style = SolType.Title.copy(fontSize = 17.sp),
                color = palette.ink,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    solTr(
                        "已为你一键创建真实云端账号！下方通行码仅展示这一次，请复制或截图保存，换机或重装后可凭通行码直接恢复登录：",
                        "Your cloud account is ready! This recovery passcode is shown only once — copy or save it so you can sign back in on any device:",
                    ),
                    style = SolType.Caption.copy(lineHeight = 18.sp),
                    color = palette.ink2,
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = palette.surfaceHigh,
                    border = BorderStroke(1.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = codeToSave,
                        style = SolType.BodyStrong.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 15.sp,
                            letterSpacing = 0.6.sp,
                        ),
                        color = palette.ink,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp, horizontal = 10.dp),
                    )
                }
                if (copied) {
                    Text(
                        solTr("✓ 已复制到剪贴板（系统已自动标记为敏感内容）", "✓ Copied to clipboard (marked sensitive)"),
                        style = SolType.Caption,
                        color = palette.green,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { app.auth.clearPendingPasscodeBackup() }) {
                Text(solTr("我已保存，继续", "Saved, continue"), color = palette.blue)
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    runCatching {
                        val cm = app.getSystemService(android.content.ClipboardManager::class.java)
                        val clip = android.content.ClipData.newPlainText("codex-go-passcode", codeToSave).apply {
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                description.extras = android.os.PersistableBundle().apply {
                                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                }
                            }
                        }
                        cm?.setPrimaryClip(clip)
                        copied = true
                    }
                },
            ) {
                Text(solTr("复制通行码", "Copy passcode"), color = palette.ink)
            }
        },
    )
}

@Composable
internal fun WeChatBrandLogo(size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val green = Color(0xFF07C160)
        // Rear larger chat bubble
        drawOval(
            color = green,
            topLeft = Offset(w * 0.06f, h * 0.12f),
            size = Size(w * 0.62f, h * 0.50f),
        )
        drawCircle(Color.White, w * 0.045f, Offset(w * 0.27f, h * 0.34f))
        drawCircle(Color.White, w * 0.045f, Offset(w * 0.47f, h * 0.34f))
        // Front overlapping bubble
        drawOval(
            color = Color.White,
            topLeft = Offset(w * 0.36f, h * 0.40f),
            size = Size(w * 0.58f, h * 0.46f),
        )
        drawOval(
            color = green,
            topLeft = Offset(w * 0.39f, h * 0.43f),
            size = Size(w * 0.52f, h * 0.40f),
        )
        drawCircle(Color.White, w * 0.04f, Offset(w * 0.56f, h * 0.61f))
        drawCircle(Color.White, w * 0.04f, Offset(w * 0.74f, h * 0.61f))
    }
}

@Composable
internal fun QqBrandLogo(size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val blue = Color(0xFF12B7F5)
        val dark = Color(0xFF1D2129)
        // Iconic streamlined penguin silhouette
        drawOval(color = dark, topLeft = Offset(w * 0.24f, h * 0.08f), size = Size(w * 0.52f, h * 0.44f))
        drawOval(color = dark, topLeft = Offset(w * 0.16f, h * 0.36f), size = Size(w * 0.68f, h * 0.50f))
        drawOval(color = Color.White, topLeft = Offset(w * 0.31f, h * 0.45f), size = Size(w * 0.38f, h * 0.36f))
        // Eyes
        drawCircle(Color.White, w * 0.055f, Offset(w * 0.41f, h * 0.26f))
        drawCircle(Color.White, w * 0.055f, Offset(w * 0.59f, h * 0.26f))
        drawCircle(dark, w * 0.025f, Offset(w * 0.42f, h * 0.26f))
        drawCircle(dark, w * 0.025f, Offset(w * 0.58f, h * 0.26f))
        // Beak + signature bright scarf
        drawOval(color = Color(0xFFFFB200), topLeft = Offset(w * 0.37f, h * 0.31f), size = Size(w * 0.26f, h * 0.11f))
        drawRoundRect(
            color = blue,
            topLeft = Offset(w * 0.24f, h * 0.42f),
            size = Size(w * 0.52f, h * 0.11f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.06f, w * 0.06f),
        )
        // Feet
        drawOval(color = Color(0xFFFFB200), topLeft = Offset(w * 0.22f, h * 0.80f), size = Size(w * 0.22f, h * 0.12f))
        drawOval(color = Color(0xFFFFB200), topLeft = Offset(w * 0.56f, h * 0.80f), size = Size(w * 0.22f, h * 0.12f))
    }
}

@Composable
internal fun FeishuBrandLogo(size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val upperWing = Path().apply {
            moveTo(w * 0.14f, h * 0.22f)
            lineTo(w * 0.86f, h * 0.48f)
            lineTo(w * 0.42f, h * 0.56f)
            close()
        }
        val lowerWing = Path().apply {
            moveTo(w * 0.14f, h * 0.22f)
            lineTo(w * 0.42f, h * 0.56f)
            lineTo(w * 0.32f, h * 0.86f)
            close()
        }
        val accentTail = Path().apply {
            moveTo(w * 0.42f, h * 0.56f)
            lineTo(w * 0.86f, h * 0.48f)
            lineTo(w * 0.32f, h * 0.86f)
            close()
        }
        drawPath(upperWing, Color(0xFF00D6B9))
        drawPath(lowerWing, Color(0xFF3370FF))
        drawPath(accentTail, Color(0xFF1456F0))
    }
}

@Composable
internal fun GoogleBrandLogo(size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = w * 0.19f
        val pad = sw * 0.65f
        val arcSize = Size(w - pad * 2, h - pad * 2)
        val topLeft = Offset(pad, pad)
        val st = Stroke(width = sw, cap = StrokeCap.Butt)
        drawArc(Color(0xFFEA4335), 215f, 105f, false, topLeft, arcSize, style = st)
        drawArc(Color(0xFFFBBC05), 145f, 72f, false, topLeft, arcSize, style = st)
        drawArc(Color(0xFF34A853), 42f, 105f, false, topLeft, arcSize, style = st)
        drawArc(Color(0xFF4285F4), -10f, 55f, false, topLeft, arcSize, style = st)
        drawLine(Color(0xFF4285F4), Offset(w * 0.50f, h * 0.50f), Offset(w - pad * 0.45f, h * 0.50f), sw * 0.92f)
    }
}
