// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolAccountAuthManager.SolUserAccount
import ai.sol.next.i18n.solTr
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class DotShape { ROUND, SQUARE, DROP, BLOOM }
internal enum class DotTint(val base: Long, val light: Long) {
    BLUE(0xff2552ba, 0xff5188ed),
    JADE(0xff08644e, 0xff1b9c82),
    VIOLET(0xff6740a9, 0xffad78e8),
    CORAL(0xffac3d34, 0xffec795e),
}

internal data class DotAppearance(
    val shape: DotShape = DotShape.ROUND,
    val tint: DotTint = DotTint.BLUE,
    val home: Boolean = false,
    val paused: Boolean = false,
) {
    fun encode() = if (paused) "2/${shape.name}/${tint.name}/${if (home) 1 else 0}/1" else "1/${shape.name}/${tint.name}/${if (home) 1 else 0}"

    companion object {
        fun decode(record: String?): DotAppearance {
            val fields = record?.takeIf { it.length <= 40 }?.split('/') ?: return DotAppearance()
            val paused = fields.size == 5 && fields[0] == "2" && fields[4] == "1"
            if (!paused && (fields.size != 4 || fields[0] != "1")) return DotAppearance()
            if (fields[3] !in listOf("0", "1")) return DotAppearance()
            val shape = DotShape.entries.find { it.name == fields[1] } ?: return DotAppearance()
            val tint = DotTint.entries.find { it.name == fields[2] } ?: return DotAppearance()
            return DotAppearance(shape, tint, fields[3] == "1", paused)
        }
    }
}

// Only the local salt, a derived account key and fixed choice IDs ever reach disk.
// A login refresh keeps the same settings, but old UI callbacks cannot edit a new session.
internal fun dotAppearanceKey(salt: String, uid: String): String {
    require(salt.isNotBlank() && uid.isNotBlank())
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("codex-go-dot-v1\u0000$salt\u0000".toByteArray())
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(uid.toByteArray()))
}

internal fun dotAppearanceCurrent(owner: SolUserAccount?, current: SolUserAccount?) =
    owner != null && owner === current && owner.uid.isNotBlank() && owner.loggedInAtMs > 0L &&
        owner.sessionToken.length in 1..8192 && owner.sessionToken.all { it.code in 33..126 }

private class DotAppearanceStore(private val app: SolNextApp, private val owner: SolUserAccount) {
    private val prefs get() = app.getSharedPreferences("codex_go_dot_appearance", Context.MODE_PRIVATE)
    fun current() = dotAppearanceCurrent(owner, app.auth.account.value)
    fun read(): DotAppearance? {
        if (!current()) return null
        val storage = prefs
        val salt = storage.getString("salt", null)
        val encoded = salt?.let { storage.getString(dotAppearanceKey(it, owner.uid), null) }
        return DotAppearance.decode(encoded).takeIf { current() }
    }

    fun save(value: DotAppearance): Boolean {
        if (!current()) return false
        val storage = prefs
        val salt = storage.getString("salt", null) ?: UUID.randomUUID().toString()
        val key = dotAppearanceKey(salt, owner.uid)
        if (!current()) return false
        storage.edit().putString("salt", salt).putString(key, value.encode()).apply()
        return current()
    }
}

/** Only changes which screen opens. Reading a workspace or sending a message still requires a user action. */
internal fun dotHomeEnabled(app: SolNextApp): Boolean {
    val owner = app.auth.account.value ?: return false
    return runCatching { DotAppearanceStore(app, owner).read()?.home == true }.getOrDefault(false)
}

private val dotLookRevision = mutableIntStateOf(0)

@Composable
internal fun dotActiveLook(app: SolNextApp): DotAppearance {
    val owner by app.auth.account.collectAsState()
    val active = owner ?: return DotAppearance()
    val revision = dotLookRevision.intValue
    return key(app, active) {
        val style by produceState(DotAppearance(), revision) {
            val store = DotAppearanceStore(app, active)
            val saved = withContext(Dispatchers.IO) { runCatching { store.read() }.getOrNull() }
            if (store.current() && saved != null) value = saved
        }
        style
    }
}

@Composable
internal fun DotAppearanceForAccount(
    app: SolNextApp,
    avatarOnly: Boolean = false,
    content: @Composable (DotAppearance, (DotAppearance) -> Unit) -> Unit,
) {
    val owner by app.auth.account.collectAsState()
    val active = owner ?: return
    key(app, active) {
        val store = remember(app, active) { DotAppearanceStore(app, active) }
        var look by remember { mutableStateOf<DotAppearance?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(store) {
            val value = withContext(Dispatchers.IO) { runCatching { store.read() }.getOrNull() }
            if (store.current()) {
                look = value
                failed = value == null
            }
        }
        if (store.current()) {
            val style = look
            if (style != null) {
                content(style) { next ->
                    if (next == style) return@content
                    val saved = runCatching { store.save(next) }.getOrDefault(false)
                    if (saved) {
                        look = next
                        dotLookRevision.intValue++
                    }
                    failed = !saved
                }
            } else if (avatarOnly) {
                // A fixed placeholder avoids showing a different account while preferences load.
                DotPortrait(DotAppearance(), Modifier.size(36.dp))
            } else if (!failed) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            if (failed && !avatarOnly) Text(solTr("本机外观设置暂不可用", "Local appearance unavailable"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun DotShape.label() = when (this) {
    DotShape.ROUND -> solTr("圆形", "Circle")
    DotShape.SQUARE -> solTr("圆角方形", "Soft square")
    DotShape.DROP -> solTr("水滴", "Drop")
    DotShape.BLOOM -> solTr("花朵", "Bloom")
}

@Composable
private fun DotTint.label() = when (this) {
    DotTint.BLUE -> solTr("海蓝", "Ocean blue")
    DotTint.JADE -> solTr("翡翠绿", "Jade green")
    DotTint.VIOLET -> solTr("紫罗兰", "Violet")
    DotTint.CORAL -> solTr("珊瑚红", "Coral")
}

@Composable
internal fun DotPortrait(look: DotAppearance, modifier: Modifier) {
    val paint = remember(look.tint) { Brush.linearGradient(listOf(Color(look.tint.light), Color(look.tint.base))) }
    Canvas(modifier) {
        val d = size.minDimension
        when (look.shape) {
            DotShape.ROUND -> drawCircle(paint)
            DotShape.SQUARE -> drawRoundRect(paint, cornerRadius = CornerRadius(d * .29f))
            DotShape.DROP -> drawPath(Path().apply {
                moveTo(d * .5f, 0f)
                cubicTo(d * .78f, 0f, d, d * .21f, d, d * .51f)
                lineTo(d, d * .92f)
                quadraticTo(d, d, d * .92f, d)
                lineTo(d * .5f, d)
                cubicTo(-d * .16f, d, -d * .16f, 0f, d * .5f, 0f)
                close()
            }, paint)
            DotShape.BLOOM -> {
                for (x in listOf(.29f, .71f)) for (y in listOf(.29f, .71f)) {
                    drawCircle(paint, d * .29f, Offset(d * x, d * y))
                }
                drawCircle(paint, d * .3f)
            }
        }
        val eye = Size(d * .09f, d * .2f)
        drawRoundRect(Color.White, Offset(d * .325f, d * .4f), eye, CornerRadius(d * .045f))
        drawRoundRect(Color.White, Offset(d * .585f, d * .4f), eye, CornerRadius(d * .045f))
    }
}

@Composable
internal fun DotChatAvatar(app: SolNextApp, enabled: Boolean, personalize: () -> Unit) {
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        DotAppearanceForAccount(app, avatarOnly = true) { look, _ ->
            val description = solTr("自定义外观", "Customize appearance") + " · " +
                look.shape.label() + " · " + look.tint.label()
            IconButton(personalize, enabled = enabled, modifier = Modifier.semantics { contentDescription = description }) {
                DotPortrait(look, Modifier.size(36.dp))
            }
        }
    }
}

@Composable
internal fun DotAppearanceSettings(app: SolNextApp, enabled: Boolean) {
    DotAppearanceForAccount(app) { look, save ->
        val colors = MaterialTheme.colorScheme
        val type = MaterialTheme.typography
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                DotPortrait(look, Modifier.size(48.dp))
                Column(Modifier.weight(1f)) {
                    Text(solTr("外观与启动", "Appearance and startup"), style = type.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(solTr("仅此设备和当前账号，选择后自动保存。", "Saved instantly for this account on this phone."),
                        style = type.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            val shape = solTr("形状", "Shape")
            Text(shape + "  ·  " + look.shape.label(), style = type.labelLarge)
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DotShape.entries.forEach { option ->
                    DotChoice(shape + " · " + option.label(), look.shape == option, enabled, { save(look.copy(shape = option)) }) {
                        DotPortrait(look.copy(shape = option), Modifier.size(28.dp))
                    }
                }
            }
            val color = solTr("颜色", "Color")
            Text(color + "  ·  " + look.tint.label(), style = type.labelLarge)
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DotTint.entries.forEach { option ->
                    DotChoice(color + " · " + option.label(), look.tint == option, enabled, { save(look.copy(tint = option)) }) {
                        Box(Modifier.size(28.dp).background(Color(option.base), CircleShape))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                .toggleable(look.home, enabled = enabled, role = Role.Switch, onValueChange = { save(look.copy(home = it)) })
                .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(solTr("启动时打开我的 Dot", "Open My Dot on launch"), fontWeight = FontWeight.Medium)
                    Text(solTr("只打开页面，工作区仍需你同意后才读取。", "Opens the page only. Loading your workspace still requires consent."),
                        style = type.bodySmall, color = colors.onSurfaceVariant)
                }
                Switch(checked = look.home, onCheckedChange = null, enabled = enabled)
            }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                .toggleable(look.paused, enabled = enabled, role = Role.Switch, onValueChange = { save(look.copy(paused = it)) })
                .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(solTr("暂停 Dot 对话", "Pause Dot chat"), fontWeight = FontWeight.Medium)
                    Text(solTr("在本机暂停发送，保留记录。定时提醒、主动消息和其他任务各自管理。",
                        "Pause sending on this phone and keep history. Scheduled reminders, alerts and other tasks are managed separately."),
                        style = type.bodySmall, color = colors.onSurfaceVariant)
                }
                Switch(checked = look.paused, onCheckedChange = null, enabled = enabled)
            }
        }
    }
}

@Composable
private fun RowScope.DotChoice(
    label: String, chosen: Boolean, enabled: Boolean, select: () -> Unit, draw: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Box(Modifier.weight(1f).height(54.dp).clip(shape)
        .background(if (chosen) colors.primaryContainer else colors.surfaceContainer)
        .border(if (chosen) 2.dp else 1.dp, if (chosen) colors.primary else colors.outlineVariant, shape)
        .selectable(chosen, enabled = enabled, role = Role.RadioButton, onClick = select)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        draw()
        if (chosen) Icon(Icons.Rounded.Check, null, tint = colors.onPrimaryContainer,
            modifier = Modifier.align(Alignment.TopEnd).padding(3.dp).size(13.dp))
    }
}
