package com.boxxy.companion.halo

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Halo 2's own HUD, along the bottom of the map: grenades and the shield bar on
 * the left, the weapon on the right with a mark for each round in it, as the
 * game has them.  Its panels are upright with two opposite corners cut off,
 * and there is no health bar: Halo 2 does not show one.  The weapon's name
 * stands where the game draws its outline.
 */
@Composable
internal fun Halo2Hud(v: HaloVitals?, vehicle: HaloVehicle?, speed: String, altitude: String, hud: TextStyle) {
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density * SCALE, d.fontScale)) { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween) {
        Column {
            if (v != null) {
                // With a weapon in each hand the left one takes the grenades' place, as in the game: none can be thrown.
                if (v.second != null) Weapon(v.second, hud, left = true)
                else Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Grenades(v.plasmas, v.plasmaNext) { c -> drawCircle(c, size.height * 0.21f, Offset(size.width * 0.75f, size.height * 0.5f)) }
                    Grenades(v.frags, !v.plasmaNext) { c -> frag(c) }
                }
                Spacer(Modifier.height(6.dp))
                Shield(v.shield)
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            if (vehicle != null) {
                Text(vehicle.name, style = hud.copy(fontSize = 13.sp, letterSpacing = 0.5.sp, color = LIGHT), maxLines = 1)
                Row(Modifier.padding(top = 3.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Measure(speed, hud); if (altitude.isNotEmpty()) Measure(altitude, hud)
                }
            }
            val w = v?.weapon
            if (w != null) {
                if (vehicle != null) Spacer(Modifier.height(6.dp))
                Weapon(w, hud)
            }
        }
    } }
}

@Composable
private fun Weapon(w: HaloWeapon, hud: TextStyle, left: Boolean = false) {
    val low = if (w.battery != null) w.battery <= 10 else w.reserve == 0
    Box(contentAlignment = Alignment.CenterEnd) {
        Panel(WEAPON, low = low, mirrored = left) {
            digits("${(w.battery ?: w.reserve).coerceAtMost(999)}", size.width * SPLIT / 2, LIGHT)
            val x = size.width * SPLIT
            drawLine(EDGE, Offset(x, 0f), Offset(x, size.height), 1.3.dp.toPx())
        }
        Text(w.name, style = hud.copy(fontSize = 12.sp, letterSpacing = 0.2.sp, color = LIGHT, textAlign = TextAlign.Center),
             maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(WEAPON * (1 - SPLIT)).padding(horizontal = 5.dp))
    }
    Spacer(Modifier.height(4.dp))
    Canvas(Modifier.width(WEAPON - 8.dp).height(20.dp)) { if (w.battery != null) heat(w.heat) else rounds(w.loaded, w.size) }
}

/** "12 m/s": the figure, and the unit beside it. */
@Composable
private fun Measure(s: String, hud: TextStyle) {
    Box(contentAlignment = Alignment.CenterEnd) {
        Panel(86.dp) { digits(s.substringBefore(' '), size.width * 0.34f, LIGHT) }
        Text(s.substringAfter(' '), style = hud.copy(fontSize = 12.sp, letterSpacing = 0.2.sp, color = LIGHT), modifier = Modifier.width(31.dp))
    }
}

@Composable
private fun Grenades(n: Int, next: Boolean, icon: DrawScope.(Color) -> Unit) =
    Panel(66.dp, if (next && n > 0) 1f else 0.55f, mirrored = true) {
        val c = LIGHT.copy(alpha = if (next && n > 0) 1f else 0.6f)
        digits("$n", size.width * 0.24f, c)
        val s = size.height * 0.1f; val o = Offset(size.width * 0.48f, size.height * 0.52f)
        drawLine(c, o + Offset(-s, -s), o + Offset(s, s), 2.dp.toPx()); drawLine(c, o + Offset(-s, s), o + Offset(s, -s), 2.dp.toPx())
        icon(c)
    }

private fun DrawScope.frag(c: Color) {
    val h = size.height; val o = Offset(size.width * 0.75f, h * 0.57f)
    drawCircle(c, h * 0.2f, o)
    drawRect(c, Offset(o.x - h * 0.08f, h * 0.22f), Size(h * 0.16f, h * 0.18f))
    drawLine(c, Offset(o.x + h * 0.04f, h * 0.24f), Offset(o.x + h * 0.27f, h * 0.44f), 2.dp.toPx())
}

/** A panel with its bottom left and top right corners cut off, or the other two if [mirrored]. */
@Composable
private fun Panel(width: Dp, strength: Float = 1f, low: Boolean = false, mirrored: Boolean = false, content: DrawScope.() -> Unit) =
    Canvas(Modifier.width(width).height(27.dp)) {
        val w = size.width; val h = size.height; val c = h * 0.26f
        val p = Path().apply {
            if (mirrored) { moveTo(c, 0f); lineTo(w, 0f); lineTo(w, h - c); lineTo(w - c, h); lineTo(0f, h); lineTo(0f, c) }
            else { moveTo(0f, 0f); lineTo(w - c, 0f); lineTo(w, c); lineTo(w, h); lineTo(c, h); lineTo(0f, h - c) }
            close()
        }
        val top = if (low) LOW_TOP else PANEL_TOP; val bottom = if (low) LOW_BOTTOM else PANEL_BOTTOM
        drawPath(p, Brush.verticalGradient(listOf(top.copy(alpha = 0.95f * strength), bottom.copy(alpha = 0.95f * strength))))
        drawPath(p, EDGE.copy(alpha = 0.9f * strength), style = Stroke(1.3.dp.toPx()))
        content()
    }

/** Upright squared figures, centred on [centre]. */
private fun DrawScope.digits(s: String, centre: Float, c: Color) {
    val h = size.height * 0.52f; val w = h * 0.56f; val top = (size.height - h) / 2; val gap = h * 0.34f
    var at = centre - (s.length * w + (s.length - 1) * gap) / 2
    val p = Path()                              // one shape, so that crossings do not show when it is dimmed
    for (d in s) {
        val seg = SEGMENTS.getOrNull(d - '0') ?: 0
        for ((i, l) in LINES.withIndex()) if (((seg shr i) and 1) != 0)
            { p.moveTo(at + l[0] * w, top + l[1] * h); p.lineTo(at + l[2] * w, top + l[3] * h) }
        at += w + gap
    }
    drawPath(p, c, style = Stroke(h * 0.16f, cap = StrokeCap.Square))
}

/** A bullet for every round the magazine holds, the spent ones hollow and first, as Halo 2 empties them. */
private fun DrawScope.rounds(loaded: Int, of: Int) {
    if (of !in 1..200) return
    val rows = if (of > 20) 2 else 1; val per = (of + rows - 1) / rows
    val gap = 3.dp.toPx(); val h = if (rows == 2) (size.height - gap) / 2 else size.height * 0.62f
    val step = (size.width / per).coerceAtMost(h * 1.1f); val w = step * 0.68f
    val left = size.width - per * step
    val spent = of - loaded.coerceIn(0, of); val low = loaded * 4 <= of
    for (i in 0 until of) {
        val x = left + i % per * step; val y = i / per * (h + gap)
        val p = Path().apply {
            moveTo(x, y + h); lineTo(x, y + h * 0.36f); lineTo(x + w * 0.3f, y); lineTo(x + w * 0.7f, y); lineTo(x + w, y + h * 0.36f); lineTo(x + w, y + h); close()
        }
        val c = if (low) RED else ROUND
        if (i >= spent) drawPath(p, c) else { drawPath(p, c.copy(alpha = 0.15f)); drawPath(p, c.copy(alpha = 0.45f), style = Stroke(0.8.dp.toPx())) }
    }
}

/** A plasma weapon's heat: a bar under the panel. */
private fun DrawScope.heat(part: Float) {
    val h = size.height * 0.4f; val r = CornerRadius(1.5.dp.toPx())
    drawRoundRect(ROUND.copy(alpha = 0.15f), size = Size(size.width, h), cornerRadius = r)
    drawRoundRect(if (part > 0.75f) RED else ROUND, size = Size(size.width * part, h), cornerRadius = r)
    drawRoundRect(EDGE.copy(alpha = 0.7f), size = Size(size.width, h), cornerRadius = r, style = Stroke(1.dp.toPx()))
}

/** The shield bar that sits over Halo 2's motion tracker: its underside is hollowed for the circle. */
@Composable
private fun Shield(value: Float) {
    /* The game's values come ten times a second: slide between them. */
    val shield by animateFloatAsState(value, tween(100, easing = LinearEasing), label = "shield")
    Canvas(Modifier.size(196.dp, 30.dp)) {
        val i = 1.dp.toPx(); val w = size.width - 2 * i; val h = size.height - 2 * i
        fun x(f: Float) = i + f * w
        fun y(f: Float) = i + f * h
        val bar = Path().apply {
            moveTo(x(0.07f), y(0f)); lineTo(x(0.93f), y(0f)); lineTo(x(1f), y(0.32f)); lineTo(x(1f), y(0.58f)); lineTo(x(0.875f), y(1f))
            quadraticBezierTo(x(0.5f), y(0.28f), x(0.125f), y(1f))
            lineTo(x(0f), y(0.58f)); lineTo(x(0f), y(0.32f)); close()
        }
        val low = shield < 0.25f; val from = 0.235f
        val fill = if (low) Brush.verticalGradient(listOf(RED, RED)) else Brush.verticalGradient(listOf(SHIELD_TOP, SHIELD_BOTTOM))
        drawPath(bar, PANEL_BOTTOM.copy(alpha = 0.3f))
        clipPath(bar) {
            clipRect(right = x(from)) { drawPath(bar, fill) }
            clipRect(left = x(from), right = x(from + (1 - from) * shield.coerceIn(0f, 1f))) { drawPath(bar, fill) }
            if (shield > 1f) clipRect(left = x(from), right = x(from + (1 - from) * ((shield - 1f) / 2f).coerceAtMost(1f))) { drawPath(bar, OVERSHIELD) }
            drawPath(Path().apply { moveTo(x(from - 0.035f), y(0f)); lineTo(x(from), y(0.16f)); lineTo(x(from), y(1f)) }, EDGE, style = Stroke(1.3.dp.toPx()))
        }
        drawPath(bar, if (low) RED else EDGE, style = Stroke(1.3.dp.toPx()))
        val cx = x(0.115f); val s = h * 0.19f; val cy = y(0.42f)                      // the badge
        drawPath(Path().apply {
            moveTo(cx - s, cy - s); lineTo(cx, cy - s * 0.75f); lineTo(cx + s, cy - s); lineTo(cx + s, cy + s * 0.2f); lineTo(cx, cy + s * 1.35f); lineTo(cx - s, cy + s * 0.2f); close()
        }, LIGHT)
    }
}

/** Seven-segment figures: which of [LINES] each one has. */
private val SEGMENTS = intArrayOf(0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F)
private val LINES = arrayOf(floatArrayOf(0f, 0f, 1f, 0f), floatArrayOf(1f, 0f, 1f, 0.5f), floatArrayOf(1f, 0.5f, 1f, 1f),
                            floatArrayOf(0f, 1f, 1f, 1f), floatArrayOf(0f, 0.5f, 0f, 1f), floatArrayOf(0f, 0f, 0f, 0.5f),
                            floatArrayOf(0f, 0.5f, 1f, 0.5f))

/** Of the sizes given here, so the map keeps its room. */
private const val SCALE = 0.85f
private val WEAPON = 190.dp
/** Where the weapon's panel is divided. */
private const val SPLIT = 0.37f
private val LIGHT = Color(0xFFB4D8FF)
private val EDGE = Color(0xFF86BCFA)
private val PANEL_TOP = Color(0xFF0B55A8)
private val PANEL_BOTTOM = Color(0xFF1C74D0)
private val SHIELD_TOP = Color(0xFF3B95F2)
private val SHIELD_BOTTOM = Color(0xFF1B78DC)
private val ROUND = Color(0xFF58A4F2)
private val LOW_TOP = Color(0xFF8E2A20)
private val LOW_BOTTOM = Color(0xFFC0452F)
private val RED = Color(0xFFFF4A3A)
private val OVERSHIELD = Color(0xFF8CFF9E)
