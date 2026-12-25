// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale

/** The illustrations use a 100-unit square. Their adjacent text supplies the accessible name. */
@Composable
internal fun MobileTipsArt(id: String, modifier: Modifier) {
    Canvas(modifier) {
        scale(size.minDimension / 100f, pivot = Offset.Zero) {
            val (start, end) = when (id) {
                "talk", "control", "terminal" -> Color(0xFF55CFBD) to Color(0xFF067973)
                "connect", "system", "export" -> Color(0xFF95A9FF) to Color(0xFF5A46C8)
                "skydive", "community" -> Color(0xFFBD91FF) to Color(0xFF7140C5)
                "packs", "models" -> Color(0xFFFFB658) to Color(0xFFD54833)
                else -> Color(0xFF68C8FF) to Color(0xFF1654CA)
            }
            val white = Color.White
            val yellow = Color(0xFFFFD466)
            val navy = Color(0xFF183366)
            val aqua = Color(0xFF71FFE3)
            val shadow = navy.copy(alpha = .21f)
            fun box(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color) =
                drawRoundRect(color, Offset(x,y), Size(w,h), CornerRadius(r))
            fun line(x: Float, y: Float, xx: Float, yy: Float, color: Color, width: Float = 4f) =
                drawLine(color, Offset(x,y), Offset(xx,yy), width, StrokeCap.Round)
            fun wave(x: Float, y: Float, color: Color) {
                listOf(5f,11f,18f,9f,14f,6f).forEachIndexed { i,h -> line(x+7*i,y-h,x+7*i,y+h,color,4f) }
            }
            fun phone() {
                box(27f,15f,48f,76f,11f,shadow)
                box(25f,11f,48f,76f,11f,white)
                box(29f,15f,40f,68f,8f,navy)
                line(44f,20f,54f,20f,white.copy(alpha = .46f),3f)
                line(42f,78f,56f,78f,white,2.5f)
            }
            fun check(x: Float, y: Float) {
                drawCircle(shadow,16f,Offset(x+1f,y+3f))
                drawCircle(aqua,16f,Offset(x,y))
                line(x-7f,y,x-2f,y+5f,navy)
                line(x-2f,y+5f,x+7f,y-5f,navy)
            }
            if (id != "featured") {
                drawRoundRect(Brush.linearGradient(listOf(start, end), Offset(15f,2f), Offset(78f,92f)),
                    Offset(2f,2f), Size(96f,96f), CornerRadius(25f))
                drawCircle(white.copy(alpha=.11f),32f,Offset(39f,37f))
            }
            when (id) {
                "featured" -> {
                    drawCircle(white.copy(alpha=.13f),41f,Offset(50f,53f))
                    rotate(9f, Offset(50f,50f)) {
                        phone()
                        wave(31f,48f,aqua)
                    }
                    check(71f,75f)
                    sparkle(18f,32f,10f,yellow)
                    sparkle(85f,24f,6f,white)
                    sparkle(16f,74f,5f,white)
                }
                "desktop", "terminal" -> {
                    box(13f,22f,74f,52f,8f,shadow)
                    box(12f,19f,74f,52f,8f,white)
                    box(16f,23f,66f,44f,5f,navy)
                    if (id == "terminal") {
                        line(26f,35f,36f,44f,aqua)
                        line(36f,44f,26f,53f,aqua)
                        line(46f,53f,61f,53f,white)
                    } else {
                        box(20f,27f,17f,36f,3f,end)
                        line(44f,35f,68f,35f,white)
                        line(44f,44f,59f,44f,aqua)
                        box(44f,53f,33f,7f,3f,white.copy(alpha=.45f))
                    }
                    line(49f,71f,49f,79f,white,6f)
                    line(35f,80f,63f,80f,white)
                }
                "export" -> {
                    box(19f,30f,63f,47f,7f,shadow)
                    box(17f,24f,30f,19f,5f,yellow)
                    box(17f,32f,66f,43f,7f,white)
                    line(50f,40f,50f,63f,navy)
                    line(39f,53f,50f,64f,navy)
                    line(50f,64f,61f,53f,navy)
                }
                "chat", "result" -> {
                    box(25f,36f,58f,39f,13f,shadow)
                    box(24f,33f,58f,39f,13f,navy)
                    drawPath(polygon(62f,70f,76f,81f,76f,65f),navy)
                    box(15f,21f,60f,40f,13f,white)
                    drawPath(polygon(22f,55f,22f,70f,38f,57f),white)
                    if (id == "chat") {
                        for (i in 0..2) drawCircle(end,4f,Offset(31f+14*i,41f))
                        sparkle(79f,19f,10f,yellow)
                    } else {
                        line(27f,34f,58f,34f,end)
                        line(27f,46f,48f,46f,end)
                        check(72f,68f)
                    }
                }
                "task", "control", "skydive" -> {
                    phone()
                    if (id == "skydive") {
                        box(39f,32f,48f,34f,10f,shadow)
                        box(37f,29f,48f,34f,10f,white)
                        drawCircle(end,10f,Offset(61f,46f))
                        drawCircle(aqua,5f,Offset(61f,46f))
                        line(37f,69f,46f,69f,aqua)
                        line(41.5f,64.5f,41.5f,73.5f,aqua)
                        sparkle(18f,32f,7f,yellow)
                    } else {
                        box(35f,30f,28f,14f,5f,start)
                        line(37f,52f,56f,52f,white,3f)
                        line(37f,59f,49f,59f,white,3f)
                        if (id == "control") {
                            val pointer = polygon(48f,47f,84f,62f,71f,66f,80f,80f,71f,85f,62f,71f,54f,82f)
                            drawPath(pointer,white,style=Stroke(4f,join=StrokeJoin.Round))
                            drawPath(pointer,yellow)
                        } else check(70f,66f)
                    }
                }
                "talk" -> {
                    drawCircle(navy.copy(alpha=.5f),31f,Offset(50f,50f))
                    wave(32f,50f,white)
                    sparkle(75f,21f,8f,yellow)
                }
                "connect" -> {
                    for (i in 0..2) {
                        val r = 14f+13f*i
                        drawArc(white,215f,110f,false,Offset(50f-r,66f-r),Size(2*r,2*r),
                            style=Stroke(7f, cap=StrokeCap.Round))
                    }
                    drawCircle(aqua,6f,Offset(50f,68f))
                }
                "system" -> {
                    val shield = Path().apply {
                        moveTo(50f,16f)
                        quadraticTo(64f,25f,78f,26f)
                        lineTo(78f,45f)
                        quadraticTo(78f,70f,50f,84f)
                        quadraticTo(22f,70f,22f,45f)
                        lineTo(22f,26f)
                        quadraticTo(36f,25f,50f,16f)
                        close()
                    }
                    drawPath(shield, white)
                    drawCircle(end,16f,Offset(50f,48f))
                    line(43f,48f,48f,53f,white)
                    line(48f,53f,57f,43f,white)
                }
                "models", "tools" -> {
                    for (i in 0..2) {
                        val y = 31f+19f*i
                        val x = listOf(39f,64f,47f)[i]
                        line(22f,y,78f,y,white,5f)
                        drawCircle(shadow,10f,Offset(x,y+2f))
                        drawCircle(white,9f,Offset(x,y))
                        drawCircle(navy,4f,Offset(x,y))
                    }
                }
                "packs" -> {
                    drawPath(polygon(20f,35f,50f,19f,80f,35f,50f,51f),white)
                    drawPath(polygon(20f,39f,48f,54f,48f,83f,20f,67f),yellow)
                    drawPath(polygon(52f,54f,80f,39f,80f,67f,52f,83f),Color(0xFFFFF3C0))
                    line(36f,27f,63f,42f,end,3f)
                    sparkle(79f,20f,9f,white)
                }
                else -> {
                    for ((x,c) in listOf(30f to aqua,70f to yellow,50f to white)) {
                        val top = if (x == 50f) 31f else 40f
                        drawCircle(c,11f,Offset(x,top))
                        box(x-15f,top+14f,30f,23f,11f,c)
                    }
                }
            }
        }
    }
}

private fun polygon(vararg points: Float) = Path().apply {
    moveTo(points[0],points[1])
    for (i in 2 until points.size step 2) lineTo(points[i],points[i+1])
    close()
}

private fun DrawScope.sparkle(x: Float, y: Float, r: Float, color: Color) {
    drawPath(polygon(x,y-r, x+.25f*r,y-.25f*r, x+r,y, x+.25f*r,y+.25f*r,
        x,y+r, x-.25f*r,y+.25f*r, x-r,y, x-.25f*r,y-.25f*r),color)
}
