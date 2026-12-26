/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolGlobalCopy
import ai.sol.next.i18n.SolGlobalEqualityCopy
import ai.sol.next.i18n.SolLanguage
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Compact 1-tap Global Language Switcher Pill shown on both Login and Home screens
 * so users from any country can switch among all 67 languages immediately.
 */
@Composable
internal fun OrbitLanguageQuickPill(
    palette: OrbitPalette,
    currentLanguage: SolLanguage,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = palette.surface.copy(alpha = if (palette.isDark) 0.92f else 0.96f),
        border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.28f)),
        modifier = modifier.testTag("orbit-global-language-pill"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = "🌐",
                fontSize = 12.5.sp,
            )
            Text(
                text = currentLanguage.nativeName,
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
                maxLines = 1,
                softWrap = false,
            )
            OrbitIcon(OrbitIconKind.CHEVRON_DOWN, palette.blue, 11.dp)
        }
    }
}

/**
 * Warm, serene World Equality · Unity · Inclusion banner for Login and Home screens.
 */
@Composable
internal fun OrbitEqualityHarmonyCard(
    palette: OrbitPalette,
    globalCopy: SolGlobalCopy,
    compact: Boolean = false,
    onOpenLanguagePicker: (() -> Unit)? = null,
    onApplyWelfareEmail: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val activeLang = LocalSolLanguage.current
    val warmGradient = Brush.horizontalGradient(
        colors = if (palette.isDark) {
            listOf(Color(0xFF39192A), Color(0xFF2D192D))
        } else {
            listOf(Color(0xFFFFEBF1), Color(0xFFFFF1E8))
        },
    )
    Surface(
        shape = RoundedCornerShape(if (compact) 18.dp else 20.dp),
        color = Color.Transparent,
        border = BorderStroke(0.85.dp, palette.blue.copy(alpha = if (palette.isDark) 0.34f else 0.24f)),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(if (compact) 18.dp else 20.dp))
            .background(warmGradient)
            .testTag("orbit-equality-harmony-card"),
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = if (compact) 14.dp else 16.dp,
                vertical = if (compact) 11.dp else 13.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(palette.blue.copy(alpha = if (palette.isDark) 0.28f else 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("🌍", fontSize = 13.sp)
                    }
                    Text(
                        text = globalCopy.equalityTitle,
                        style = SolType.BodyStrong.copy(fontSize = if (compact) 13.sp else 14.sp),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (onOpenLanguagePicker != null) {
                    OrbitLanguageQuickPill(
                        palette = palette,
                        currentLanguage = activeLang,
                        onClick = onOpenLanguagePicker,
                    )
                }
            }
            Text(
                text = globalCopy.equalitySubtitle,
                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.5.sp),
                color = palette.ink2,
            )
            if (onApplyWelfareEmail != null) {
                // U+203A ('›') is Unicode Bidi_Mirrored=Yes; Compose/Android RTL BiDi mirrors it ONCE to visual '‹'.
                val chevron = "›"
                val useFullWidthParens = activeLang == SolLanguage.ZH_CN || activeLang == SolLanguage.ZH_TW || activeLang == SolLanguage.ZH_HK || activeLang == SolLanguage.JA
                val openParen = if (useFullWidthParens) "（" else " ("
                val closeParen = if (useFullWidthParens) "）" else ")"
                Surface(
                    onClick = onApplyWelfareEmail,
                    shape = SolShapes.Pill,
                    color = if (palette.isDark) palette.surfaceHigh else Color.White.copy(alpha = 0.85f),
                    border = BorderStroke(0.65.dp, palette.blue.copy(alpha = 0.28f)),
                    modifier = Modifier.testTag("orbit-login-welfare-apply-pill"),
                ) {
                    Text(
                        text = "✉ ${globalCopy.grantTitle}$openParen${globalCopy.grantGroupChild} · ${globalCopy.grantGroupTeacher} · ${globalCopy.grantGroupStudent}$closeParen $chevron",
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

/**
 * Built-in UNICEF (联合国儿童基金会) Home-Page Advocacy Card encouraging users
 * to care for every child worldwide, plus direct link to public-welfare AI credits.
 */
@Composable
internal fun OrbitUnicefChildCareCard(
    palette: OrbitPalette,
    globalCopy: SolGlobalCopy,
    onOpenUnicef: () -> Unit,
    onOpenWelfareQuota: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // U+203A ('›') is Unicode Bidi_Mirrored=Yes; Compose/Android RTL BiDi mirrors it ONCE to visual '‹'.
    val chevron = "›"
    val unicefCyan = if (palette.isDark) Color(0xFF5FD0FF) else Color(0xFF006EA3)
    val unicefOnCyan = if (palette.isDark) Color(0xFF041B29) else Color.White
    val unicefSoft = if (palette.isDark) Color(0xFF173342) else Color(0xFFE7F7FD)
    Sol3DSpatialCard(
        shape = RoundedCornerShape(20.dp),
        containerColor = if (palette.isDark) palette.surface.copy(alpha = 0.94f) else Color.White.copy(alpha = 0.94f),
        borderColor = palette.blue.copy(alpha = if (palette.isDark) 0.30f else 0.22f),
        isDark = palette.isDark,
        accentTint = palette.blue,
        elevation = if (palette.isDark) 3.dp else 5.dp,
        contentPadding = PaddingValues(14.dp),
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbit-home-unicef-card"),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(unicefSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("❤️", fontSize = 17.sp)
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = globalCopy.unicefTitle,
                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = globalCopy.unicefSubtitle,
                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.5.sp),
                        color = palette.ink2,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    onClick = onOpenUnicef,
                    shape = SolShapes.Pill,
                    color = unicefCyan,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("orbit-home-unicef-btn"),
                ) {
                    Text(
                        text = "${globalCopy.unicefCta} $chevron",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = unicefOnCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.5.dp),
                    )
                }
                Surface(
                    onClick = onOpenWelfareQuota,
                    shape = SolShapes.Pill,
                    color = palette.blueContainer,
                    border = BorderStroke(0.6.dp, palette.blue.copy(alpha = 0.25f)),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("orbit-home-welfare-btn"),
                ) {
                    Text(
                        text = "${globalCopy.grantTitle} $chevron",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.onBlueContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.5.dp),
                    )
                }
            }
        }
    }
}

/**
 * Searchable 67-Language Global Picker Dialog accessible directly from Login & Home.
 */
@Composable
internal fun OrbitGlobalLanguagePickerDialog(
    palette: OrbitPalette,
    savedLanguageCode: String,
    onSelectLanguage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val activeLang = LocalSolLanguage.current
    val globalCopy = remember(activeLang) { SolGlobalEqualityCopy.forLanguage(activeLang) }
    var query by remember { mutableStateOf("") }
    val filtered = remember(query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) SolLanguage.entries
        else SolLanguage.entries.filter {
            it.nativeName.lowercase().contains(q) ||
                it.englishName.lowercase().contains(q) ||
                it.code.lowercase().contains(q)
        }
    }
    val isAuto = savedLanguageCode.isBlank() || savedLanguageCode.equals(SolLanguage.AUTO_CODE, ignoreCase = true)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.sheetBg,
        titleContentColor = palette.ink,
        textContentColor = palette.ink2,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = globalCopy.languagePickerTitle,
                style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(globalCopy.languageSearchHint, fontSize = 12.5.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (query.isBlank()) {
                        item(key = "lang_auto") {
                            LanguageOptionRow(
                                palette = palette,
                                title = globalCopy.followSystemLang,
                                subtitle = "Auto · ${SolLanguage.resolveSystemLanguage(context = context).nativeName}",
                                selected = isAuto,
                                onClick = {
                                    onSelectLanguage(SolLanguage.AUTO_CODE)
                                    onDismiss()
                                },
                            )
                        }
                    }
                    items(filtered, key = { it.code }) { lang ->
                        val selected = !isAuto && activeLang == lang
                        val subtitle = if (lang.isRtl) "${lang.englishName} · RTL" else lang.englishName
                        LanguageOptionRow(
                            palette = palette,
                            title = lang.nativeName,
                            subtitle = subtitle,
                            selected = selected,
                            onClick = {
                                onSelectLanguage(lang.code)
                                onDismiss()
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(ai.sol.next.i18n.LocalSolStrings.current.close, color = palette.blue)
            }
        },
    )
}

@Composable
private fun LanguageOptionRow(
    palette: OrbitPalette,
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) palette.blueContainer else palette.surface,
        border = BorderStroke(0.7.dp, if (selected) palette.blue.copy(alpha = 0.4f) else palette.hairline),
        // LazyColumn places each item in a layer already. Keep the Surface clip,
        // border and ripple without another RenderNode around every moving row.
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                    color = if (selected) palette.onBlueContainer else palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = if (selected) palette.onBlueContainer.copy(alpha = 0.8f) else palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (selected) {
                OrbitIcon(OrbitIconKind.CHECK, palette.blue, 15.dp)
            }
        }
    }
}

/**
 * 3-Choice Public-Welfare Quota Grant Selector Dialog:
 * Lets underprivileged children (<16), teachers, and students explicitly choose their own
 * eligibility category before launching the pre-addressed email to the author.
 */
@Composable
internal fun OrbitWelfareGrantSelectorDialog(
    isDark: Boolean,
    onDismiss: () -> Unit,
) {
    val palette = rememberOrbitPalette(isDark)
    val context = LocalContext.current
    val activeLang = LocalSolLanguage.current
    val globalCopy = remember(activeLang) { SolGlobalEqualityCopy.forLanguage(activeLang) }
    var selectedGroup by remember { mutableIntStateOf(0) }
    val groups = remember(globalCopy) {
        listOf(
            0 to globalCopy.grantGroupChild,
            1 to globalCopy.grantGroupTeacher,
            2 to globalCopy.grantGroupStudent,
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.sheetBg,
        titleContentColor = palette.ink,
        textContentColor = palette.ink2,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                text = globalCopy.grantTitle,
                style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-welfare-grant-selector-dialog"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = globalCopy.grantSubtitle,
                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = palette.ink2,
                )
                groups.forEach { (idx, label) ->
                    val selected = selectedGroup == idx
                    Surface(
                        onClick = { selectedGroup = idx },
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) palette.blueContainer else palette.surface,
                        border = BorderStroke(
                            width = if (selected) 1.dp else 0.7.dp,
                            color = if (selected) palette.blue else palette.border,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("orbit-welfare-group-$idx"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = label,
                                style = SolType.BodyStrong.copy(
                                    fontSize = 13.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (selected) palette.onBlueContainer else palette.ink,
                                modifier = Modifier.weight(1f),
                            )
                            if (selected) {
                                OrbitIcon(OrbitIconKind.CHECK, palette.blue, 16.dp)
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = { SolGlobalEqualityCopy.copyAuthorEmail(context, activeLang) },
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.8.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(globalCopy.grantCopyEmailBtn, fontSize = 12.5.sp, color = palette.ink)
                }
                Text(
                    text = globalCopy.grantAnyLangHint,
                    style = SolType.Micro.copy(fontSize = 11.sp),
                    color = palette.ink3,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(ai.sol.next.i18n.LocalSolStrings.current.close, color = palette.ink2)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    SolGlobalEqualityCopy.launchWelfareGrantEmail(context, activeLang, selectedGroup)
                    onDismiss()
                },
                shape = SolShapes.Pill,
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.blue,
                    contentColor = palette.onBlue,
                ),
            ) {
                Text(globalCopy.grantSendEmailBtn, fontSize = 13.sp)
            }
        },
    )
}
