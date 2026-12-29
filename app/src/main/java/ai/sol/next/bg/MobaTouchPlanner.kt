// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.kernel.SolNativeKernel.MobaServoObservation
import kotlin.math.hypot
import kotlin.math.sin

/** One monotonically timed, explicit DOWN/MOVE/UP stream per thumb. No Android IO. */
internal class MobaTouchPlanner(
    private val layout: SolVisualServoEngine.MobaLayout,
    private val move: Boolean,
    private val attack: Boolean,
) {
    companion object {
        const val DOWN = 0
        const val MOVE = 1
        const val UP = 2

        fun permitted(expected: String, current: String, hudAt: Long, checkedAt: Long, now: Long): Boolean =
            expected.isNotBlank() && expected.equals(current.trim(), true) &&
                hudAt >= 0L && now - hudAt in 0L..850L &&
                checkedAt >= 0L && now - checkedAt in 0L..280L

        private val controls = Regex(
            """^(?:普攻|攻击|回城|治疗|恢复|闪现|惩击|疾跑|冲刺|大招|技能[一二三四1-4]?|attack|recall|heal|dash|ultimate|skill[1-4]?)$""",
            RegexOption.IGNORE_CASE,
        )

        fun actionLabel(text: String, xFraction: Float, yFraction: Float): Boolean =
            xFraction in 0.36f..1f && yFraction in 0.44f..1f &&
                controls.matches(text.trim().replace(" ", ""))

        // Geometry alone can also describe a menu or a controller overlay.
        private val practice = Regex(
            """训练营|训练模式|训练场|练习模式|单人训练|\b(?:training|practice)\b""", RegexOption.IGNORE_CASE,
        )
        fun allowsIconLayout(hud: SolVisualServoEngine.HudSnapshot, complete: Boolean): Boolean =
            complete && !blocked(hud) && practice.containsMatchIn(hud.rawText)

        fun blocked(hud: SolVisualServoEngine.HudSnapshot): Boolean =
            hud.pauseMenu || hud.respawning || hud.matchedStopKeyword != null ||
                hud.retryX >= 0 || hud.nextDialogueX >= 0 ||
                blockedText.containsMatchIn(hud.rawText)

        private val blockedText = Regex(
            """暂停|继续游戏|返回大厅|退出游戏|设置界面|投降确认|重新连接|确认购买|战斗结束|失败结算|匹配中|\b(?:paused?|resume|settings|game over|defeat|reconnecting)\b""",
            RegexOption.IGNORE_CASE,
        )
    }

    private enum class Right { FREE, BASIC, SKILL }
    private var right = Right.FREE
    private var rightDown = 0L
    private var aimed = false
    private var nextAction = 0L
    private var nextSkill = 0L
    private var skillIndex = 0
    private var skillX = 0f
    private var skillY = 0f
    private var auxUntil = 0L
    private var nextDash = 0L
    private var nextHeal = 0L
    private var smoothX = 0f
    private var smoothY = 0f
    private var lockedAt = -1L
    private var identity = -1L
    private var aimX = 0f
    private var aimY = 0f
    private var turnPerMs = 0f
    private var lastAimCorrection = 0f
    private var started = -1L
    private var previous = -1L
    private var held = 0
    private val lastX = FloatArray(3)
    private val lastY = FloatArray(3)
    val ids = IntArray(3)
    val xs = FloatArray(3)
    val ys = FloatArray(3)
    val states = IntArray(3)
    var count = 0
        private set
    var cast = false
        private set
    var dodge = false
        private set
    var healing = false
        private set
    var locked = false
        private set
    val touching get() = held != 0

    /** Caller sends ACTION_CANCEL, never a release-to-cast, when an observation becomes invalid. */
    fun cancel() {
        held = 0
        count = 0
        right = Right.FREE
        started = -1L
        previous = -1L
        lockedAt = -1L
        turnPerMs = 0f
        lastAimCorrection = 0f
        locked = false
        auxUntil = 0L
    }

    private fun pointer(id: Int, down: Boolean, x: Float = 0f, y: Float = 0f) {
        val bit = 1 shl id
        val wasHeld = held and bit != 0
        if (!down && !wasHeld) return
        if (down) {
            val vp = layout.vp
            lastX[id] = x.coerceIn(vp.left + 5f, vp.right - 5f)
            lastY[id] = y.coerceIn(vp.top + 5f, vp.bottom - 5f)
            held = held or bit
        } else held = held and bit.inv()
        ids[count] = id
        states[count] = if (!down) UP else if (wasHeld) MOVE else DOWN
        xs[count] = lastX[id]
        ys[count] = lastY[id]
        count++
    }

    /** A change of identity is a lost lock even when the new target is on the same bearing. */
    fun stepTracked(now: Long, obs: MobaServoObservation, aspect: Float, generation: Long): Boolean =
        stepVisible(now, obs, aspect, generation, true)

    fun stepVisible(
        now: Long, obs: MobaServoObservation, aspect: Float, generation: Long, reliable: Boolean,
    ): Boolean {
        if (generation != identity) {
            identity = generation
            lockedAt = -1L
            locked = false
            cast = false
            count = 0
            if (right != Right.FREE) return false
        }
        return advance(now, obs, aspect, reliable)
    }

    /** False means the current gesture must be cancelled, even if the next frame is valid. */
    fun step(now: Long, obs: MobaServoObservation, aspect: Float): Boolean =
        advance(now, obs, aspect, true)

    private fun advance(now: Long, obs: MobaServoObservation, aspect: Float, reliable: Boolean): Boolean {
        count = 0
        cast = false
        healing = false
        dodge = false
        if (now < 0L || !aspect.isFinite() || aspect <= 0f || !obs.enemyWeight.isFinite() ||
            !obs.enemyWeightedX.isFinite() || !obs.enemyWeightedY.isFinite() ||
            !obs.hazardX.isFinite() || !obs.hazardY.isFinite() || !obs.hazardScore.isFinite() ||
            (previous >= 0L && now - previous !in 0L..150L)) return false
        val dt = if (previous < 0L) 16L else (now - previous).coerceAtLeast(1L)
        previous = now
        if (started < 0L) started = now
        val elapsed = now - started
        val orbit = if ((elapsed / 2400L) % 2 == 0L) 1f else -1f
        val ex = obs.enemyWeightedX / obs.enemyWeight.coerceAtLeast(0.01f) * aspect
        val ey = obs.enemyWeightedY / obs.enemyWeight.coerceAtLeast(0.01f)
        val dist = hypot(ex, ey)
        val detected = obs.enemyWeight >= 3.2f && dist in 0.025f..2f
        if (detected) {
            val nx = ex / dist
            val ny = ey / dist
            val dot = nx * aimX + ny * aimY
            if (lockedAt < 0L || dot < 0.50f) {
                lockedAt = now
                aimX = nx
                aimY = ny
                turnPerMs = 0f
                lastAimCorrection = 0f
            } else {
                val cross = aimX * ny - aimY * nx
                val blend = dt.toFloat() / (dt + 25f)
                aimX += (nx - aimX) * blend
                aimY += (ny - aimY) * blend
                val norm = hypot(aimX, aimY).coerceAtLeast(0.01f)
                aimX /= norm
                aimY /= norm
                // The signed turn between smoothed headings is stable across
                // refresh rates. Suppress lead on reversals, jumps and slow frames.
                val rate = cross * blend / (norm * dt)
                if (dt > 50L || dot < 0.90f || rate * turnPerMs < 0f) turnPerMs = 0f
                else turnPerMs += (rate - turnPerMs) * dt / (dt + 24f)
                lastAimCorrection = cross
            }
        } else {
            lockedAt = -1L
            turnPerMs = 0f
        }
        locked = reliable && detected && now - lockedAt >= 48L
        // Android cancels the entire pointer group. Never synthesize an UP
        // during occlusion, including when an auxiliary skill is in progress.
        if (!reliable && held and 4 != 0) return false
        // UP may trigger a basic attack too. Cancel before switching targets.
        if (!locked && right != Right.FREE) return false

        val hx = obs.hazardX * aspect
        val hy = obs.hazardY
        val hazard = obs.hazardScore >= 2f && hypot(hx, hy) > 0.001f
        // The native probe counts green sample points. Zero also means no health bar was found.
        val lowHp = obs.heroHpRatio > 0f && obs.heroHpRatio < 0.28f && elapsed >= 1000L
        // Normalised coordinates have different scales on the two axes.
        // Trace a circle in display pixels, even in a letterboxed viewport.
        val displayAspect = aspect * layout.vp.height / layout.vp.width
        val radiusY = minOf(layout.joyRy, layout.joyRx * displayAspect)
        val radiusX = radiusY / displayAspect
        if (move) {
            var dx: Float
            var dy: Float
            when {
                hazard -> {
                    dx = -hx * 0.75f - hy * 0.65f * orbit
                    dy = -hy * 0.75f + hx * 0.65f * orbit
                    dodge = true
                }
                lowHp -> { dx = -0.78f; dy = 0.62f }
                locked && dist < 0.20f -> {
                    dx = -aimY * orbit * 0.85f - aimX * 0.35f
                    dy = aimX * orbit * 0.85f - aimY * 0.35f
                }
                locked -> { dx = aimX; dy = aimY }
                else -> { dx = 0.72f; dy = -0.45f + sin(elapsed / 1400.0).toFloat() * 0.35f }
            }
            val len = hypot(dx, dy).coerceAtLeast(0.001f)
            val blend = if (elapsed == 0L) 1f else dt.toFloat() / (dt + if (hazard) 8f else 33f)
            smoothX += (dx / len - smoothX) * blend
            smoothY += (dy / len - smoothY) * blend
            // Floating joysticks take their origin from DOWN. Begin at the centre and never lift during combat.
            val ramp = (elapsed / 55f).coerceAtMost(1f)
            pointer(0, true, layout.joyX + smoothX * ramp * radiusX, layout.joyY + smoothY * ramp * radiusY)
        }
        if (!attack || !reliable) return true
        when (right) {
            Right.FREE -> if (locked && now >= nextAction) {
                rightDown = now
                if (layout.skills.isNotEmpty() && now >= nextSkill) {
                    val skill = layout.skills[skillIndex % layout.skills.size]
                    skillX = skill.first
                    skillY = skill.second
                    right = Right.SKILL
                    aimed = false
                    pointer(1, true, skillX, skillY)
                } else {
                    right = Right.BASIC
                    pointer(1, true, layout.attackX, layout.attackY)
                }
            }
            Right.BASIC -> if (!locked || now - rightDown >= 92L) {
                pointer(1, false)
                right = Right.FREE
                nextAction = now + 55L
            } else pointer(1, true, lastX[1], lastY[1])
            Right.SKILL -> {
                val age = now - rightDown
                if (age >= 152L && aimed) {
                    // Release uses the previous MOVE. Never cast along an old
                    // direction after a stall or a sharp turn just before UP.
                    if (dt > 120L || kotlin.math.abs(lastAimCorrection) > 0.40f) return false
                    pointer(1, false)
                    cast = true
                    skillIndex++
                    nextSkill = now + 1050L
                    nextAction = now + 55L
                    right = Right.FREE
                } else {
                    // Skill direction tracks the target independently of evasive movement.
                    val reach = ((age - 25L) / 65f).coerceIn(0f, 1f)
                    // Compensate for the filter and one pending input frame,
                    // bounded to about twelve degrees. Movement stays independent.
                    val lead = (turnPerMs * (25f + dt.coerceAtMost(24L))).coerceIn(-0.21f, 0.21f)
                    val scale = reach * 0.8f / hypot(1f, lead)
                    pointer(1, true, skillX + (aimX - aimY * lead) * radiusX * scale,
                        skillY + (aimY + aimX * lead) * radiusY * scale)
                    aimed = reach == 1f
                }
            }
        }
        if (held and 4 != 0) {
            pointer(2, now < auxUntil, lastX[2], lastY[2])
        } else if (hazard && now >= nextDash) {
            pointer(2, true, layout.dashX, layout.dashY)
            auxUntil = now + 65L
            nextDash = now + 2500L
        } else if (lowHp && now >= nextHeal) {
            pointer(2, true, layout.healX, layout.healY)
            auxUntil = now + 65L
            nextHeal = now + 3500L
            healing = true
        }
        return true
    }
}
