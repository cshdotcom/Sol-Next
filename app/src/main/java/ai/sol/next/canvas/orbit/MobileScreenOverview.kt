// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.bg.SlotPreviewPolicy
import ai.sol.next.bg.SolMultiVirtualScreenPool
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.bg.isStandbyInstruction
import ai.sol.next.bg.matchesTarget
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** This holder owns only the focus it requested. The pool may also be controlled by the CLI. */
internal class MobileScreenFocus(private val pool: SolMultiVirtualScreenPool) {
    private var held: String? = null
    fun select(next: String?) {
        if (next == held) return
        val previous = held
        held = next
        if (next != null) {
            pool.focusSlot(next)
        } else if (previous != null && pool.snapshot.value.focusedSlotId == previous) {
            pool.focusSlot(null)
            pool.setWallVisible(false)
        }
    }
}

private val stepNumber = Regex("""^第 (\d+)/(\d+) 步 · """)

/** Only numeric progress belongs on thumbnails. The step body may contain typed text. */
internal fun SlotView.overviewStatus(): String {
    if (displayId <= 0 || backendMode != "shell_vd") return "重连中"
    if (isSecureProtected) return "系统保护"
    if (!humanTakeover && status == "running") {
        stepNumber.find(lastStep)?.let { return "第 ${it.groupValues[1]} 步" }
    }
    return statusLabel()
}

internal fun SlotView.overviewTitle(): String =
    task.take(120).lineSequence().firstOrNull()?.trim()?.takeUnless { it.isBlank() || isStandbyInstruction(it) }
        ?: appPkg.ifBlank { "待命" }

internal fun SlotView.allowOverviewFrame(current: SlotView?): Boolean =
    current != null && current.matchesTarget(this) && displayId > 0 && backendMode == "shell_vd" &&
        current.backendMode == backendMode && contentReady && current.contentReady &&
        !isSecureProtected && !current.isSecureProtected &&
        frameWidth == current.frameWidth && frameHeight == current.frameHeight

/** No grid tile sends pointer events. Users first pick the exact display to interact with. */
@Composable
internal fun MobileScreenOverview(
    pool: SolMultiVirtualScreenPool, slots: List<SlotView>, selected: SlotView, p: OrbitPalette,
    enabled: Boolean, onChoose: (SlotView) -> Unit, modifier: Modifier,
) {
    Row(modifier.testTag("codex-screen-grid"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // Keep 1/2 in their original order. A third screen shares the right-hand column.
        val columns = if (slots.size == 3) listOf(slots.take(1), slots.drop(1))
            else listOf(slots.filterIndexed { i, _ -> i % 2 == 0 }, slots.filterIndexed { i, _ -> i % 2 != 0 })
        for (column in columns) {
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (slot in column) key(slot.id) {
                    OverviewTile(pool, slot, slot.id == selected.id, p, enabled, onChoose, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun OverviewTile(
    pool: SolMultiVirtualScreenPool, slot: SlotView, selected: Boolean, p: OrbitPalette,
    enabled: Boolean, onChoose: (SlotView) -> Unit, modifier: Modifier,
) {
    // Only the tile needs the worker's step counter. Leave the editor and other tiles alone.
    val progress = remember(pool, slot.id, slot.controlEpoch) {
        pool.snapshot.map { state -> state.slots.find { it.id == slot.id }?.overviewStatus() }
            .distinctUntilChanged()
    }
    val status by progress.collectAsState(initial = slot.overviewStatus())
    val shape = RoundedCornerShape(11.dp)
    val title = remember(slot.task, slot.appPkg) { slot.overviewTitle() }
    val color = if (selected) p.blue else p.hairline
    BoxWithConstraints(modifier.fillMaxWidth().clip(shape).background(p.surfaceHigh)
        .border(if (selected) 1.5.dp else 1.dp, color, shape)
        .testTag("codex-grid-${slot.index}")
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = "查看虚拟屏 ${slot.index}") {
            onChoose(slot)
        }.padding(6.dp)) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val hasTitle = maxHeight >= 44.dp * scale
        val hasImage = maxHeight >= 78.dp * scale
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("屏 ${slot.index}", color = if (selected) p.blue else p.ink,
                    fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Spacer(Modifier.width(5.dp))
                Text(status.orEmpty(), color = slot.statusColor(p), fontSize = 11.sp, lineHeight = 16.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (hasImage) Box(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(5.dp)),
                contentAlignment = Alignment.Center) {
                val notice = slot.displayNotice(true)
                if (notice != null) Text(notice, color = p.ink2, fontSize = 11.sp, lineHeight = 14.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                else key(slot.displayId, slot.previewEpoch) { OverviewFrame(pool, slot, p) }
            }
            if (hasTitle) Text(title, color = p.ink2, fontSize = 11.sp, lineHeight = 15.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Draw the latest upright frame without making JPEGs, bitmap copies or interactive surfaces.
 * A running worker already produces these frames. Request visibility only for passive slots
 * while their thumbnails are actually mounted. A static display never starts a polling loop. */
@Composable
private fun OverviewFrame(pool: SolMultiVirtualScreenPool, slot: SlotView, p: OrbitPalette) {
    val source = remember(pool, slot.id, slot.displayId, slot.previewEpoch) { pool.pipSource(slot) } ?: return
    val agentFrames = slot.taskActive && !slot.humanTakeover && slot.status == "running"
    val frames = remember(source, agentFrames) {
        if (agentFrames) source.frames else pool.slotLiveFramesFlow(slot.id)
    } ?: return
    val state by source.content.collectAsState()
    val direct by source.directActive.collectAsState()
    if (!SlotPreviewPolicy.ready(state) || direct) return
    var available by remember(source) { mutableStateOf(false) }
    val redraw = remember(source) { mutableIntStateOf(0) }
    LaunchedEffect(source, frames) {
        frames.collect { frame ->
            available = frame != null && !frame.isRecycled &&
                SlotPreviewPolicy.matches(frame.width, frame.height, slot.frameWidth, slot.frameHeight)
            redraw.intValue++
            if (available) delay(90L) // conflate moving thumbnails only, never delay controls
        }
    }
    if (!available) {
        Text("等待画面", color = p.ink3, fontSize = 11.sp, maxLines = 1)
        return
    }
    Canvas(Modifier.fillMaxSize()) {
        // The draw pass alone observes this tick. Never retain a borrowed preview-ring bitmap.
        if (redraw.intValue == 0 || !SlotPreviewPolicy.ready(source.content.value) ||
            source.directActive.value || !slot.allowOverviewFrame(pool.snapshot.value.slots.find { it.id == slot.id })) return@Canvas
        val frame = frames.value ?: return@Canvas
        if (frame.isRecycled || !SlotPreviewPolicy.matches(frame.width, frame.height, slot.frameWidth, slot.frameHeight)) return@Canvas
        val factor = minOf(size.width / frame.width, size.height / frame.height)
        val w = (frame.width * factor).toInt()
        val h = (frame.height * factor).toInt()
        if (w > 0 && h > 0) drawImage(frame.asImageBitmap(),
            dstOffset = IntOffset((size.width.toInt() - w) / 2, (size.height.toInt() - h) / 2),
            dstSize = IntSize(w, h), filterQuality = FilterQuality.Low)
    }
}
