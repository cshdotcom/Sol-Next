// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The desktop startup surface has to appear before the local CLI can serve its
 * first HTML document. Use its 56 px mark, 180 ms ease-out and 2200 ms shimmer
 * (112deg, 220% background, origin 140% to -105%). Keep a single surface through
 * the first editor paint. No spin-up timer, second WebView or progress spinner.
 */
@Composable
internal fun CodexLaunchMark(visible: Boolean) {
    val owner = LocalLifecycleOwner.current
    val motion = visible && ValueAnimator.areAnimatorsEnabled()
    val fade = remember(motion) { Animatable(if (motion) 0f else 1f) }
    val phase = remember(motion) { Animatable(0f) }
    LaunchedEffect(owner, motion) {
        if (!motion) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { fade.animateTo(1f, tween(180, 60, CubicBezierEasing(0f, 0f, .58f, 1f))) }
            while (isActive && ValueAnimator.areAnimatorsEnabled()) {
                phase.snapTo(0f)
                phase.animateTo(1f, tween(2200, easing = FastOutSlowInEasing))
            }
        }
    }
    Image(painterResource(ai.sol.next.R.drawable.codex_go), contentDescription = null,
        modifier = Modifier.size(56.dp).graphicsLayer {
            compositingStrategy = CompositingStrategy.Offscreen
            shape = RoundedCornerShape(27)
            clip = true
            alpha = fade.value
        }.drawWithCache {
            val light = Brush.linearGradient(
                .22f to Color.Transparent, .38f to Color.White.copy(alpha = .04f),
                .49f to Color.White.copy(alpha = .48f), .56f to Color.White.copy(alpha = .08f),
                .74f to Color.Transparent, start = Offset(-.02f * size.width, .047f * size.height),
                end = Offset(2.22f * size.width, .953f * size.height)
            )
            onDrawWithContent {
                drawContent()
                if (motion) {
                    translate(left = size.width * (-1.68f + phase.value * 2.94f)) {
                        drawRect(light, size = size.copy(width = size.width * 2.2f),
                            blendMode = BlendMode.SrcAtop)
                    }
                }
            }
        })
}
