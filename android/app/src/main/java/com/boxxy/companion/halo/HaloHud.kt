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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Halo's own HUD, along the bottom of the map: the weapon and grenade panels
 * with a tick for each round in the magazine, and the shield bar over the
 * health bar.  The shapes and colours are drawn after the game's.  In a
 * vehicle, its name and condition take the weapon's place as they do there,
 * with its speed and height, which Halo does not show.
 */
@Composable
internal fun HaloHud(v: HaloVitals?, vehicle: HaloVehicle?, speed: String, altitude: String, hud: TextStyle) {
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(d.density * SCALE, d.fontScale)) { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween) {
        Column {
            if (vehicle != null) {
                Label(vehicle.name, hud)
                Canvas(Modifier.padding(bottom = 7.dp).width(196.dp).height(15.dp)) { condition(vehicle.health) }
                Row(horizontalArrangement = Arrangement.spacedBy(CELL_GAP)) {
                    Measure(speed, hud, 118.dp); if (altitude.isNotEmpty()) Measure(altitude, hud, 118.dp)
                }
            }
            val w = v?.weapon
            if (w != null) {
                if (vehicle != null) Spacer(Modifier.height(8.dp))
                Label(w.name, hud)
                Row(horizontalArrangement = Arrangement.spacedBy(CELL_GAP)) {
                    val low = if (w.battery != null) w.battery <= 10 else w.reserve == 0
                    Cell(122.dp, low = low) {
                        val x = digits("%03d".format((w.battery ?: w.reserve).coerceAtMost(999)), size.width * 0.19f, INK)
                        if (w.battery != null) percent(x, INK) else { times(x, INK); bullet(x + size.height * 0.52f, INK) }
                    }
                    Grenades(v.frags, !v.plasmaNext) { c -> frag(c) }
                    Grenades(v.plasmas, v.plasmaNext) { c -> plasma(c) }
                }
                Spacer(Modifier.height(5.dp))
                Canvas(Modifier.width(196.dp).height(18.dp).offset(x = (-6).dp)) { if (w.battery != null) heat(w.heat) else rounds(w.loaded, w.size) }
            }
        }
        if (v != null) Shield(v)
    } }
}

@Composable
private fun Label(s: String, hud: TextStyle) =
    Text(s.uppercase(), style = hud.copy(fontSize = 13.sp, letterSpacing = 1.sp, fontStyle = FontStyle.Italic, color = NAME), maxLines = 1, modifier = Modifier.padding(start = 12.dp, bottom = 3.dp))

/** "12 m/s": the figure as Halo writes them, the unit beside it. */
@Composable
private fun Measure(s: String, hud: TextStyle, width: Dp) {
    Box(contentAlignment = Alignment.CenterEnd) {
        Cell(width) { digits(s.substringBefore(' ').padStart(3, ' '), size.width * 0.17f, INK) }
        Text(s.substringAfter(' '), style = hud.copy(fontSize = 12.sp, letterSpacing = 0.5.sp, color = INK),
             modifier = Modifier.width(50.dp))
    }
}

@Composable
private fun Grenades(n: Int, next: Boolean, icon: DrawScope.(Color) -> Unit) =
    Cell(58.dp, if (next && n > 0) 1f else 0.45f) {
        val c = if (n == 0) INK.copy(alpha = 0.4f) else INK
        icon(c); digits("$n", size.width * 0.56f, c)
    }

/** One of Halo's slanted panels. */
@Composable
private fun Cell(width: Dp, strength: Float = 1f, low: Boolean = false, content: DrawScope.() -> Unit) = Canvas(Modifier.width(width).height(30.dp)) {
    val p = leaning(Rect(1.dp.toPx(), 1.dp.toPx(), size.width - 1.dp.toPx(), size.height - 1.dp.toPx()), SLANT * size.height)
    val round = PathEffect.cornerPathEffect(4.dp.toPx())
    drawPath(p, Brush.verticalGradient(listOf((if (low) LOW_TOP else PANEL_TOP).copy(alpha = 0.95f * strength),
                                               (if (low) LOW_BOTTOM else PANEL_BOTTOM).copy(alpha = 0.95f * strength))))
    drawPath(p, EDGE.copy(alpha = strength), style = Stroke(1.6.dp.toPx(), pathEffect = round))
    content()
}

/** A box whose top is [lean] further right than its bottom (or left, if negative). */
private fun leaning(r: Rect, lean: Float) = Path().apply {
    val a = lean.coerceAtLeast(0f); val b = (-lean).coerceAtLeast(0f)
    moveTo(r.left + a, r.top); lineTo(r.right - b, r.top); lineTo(r.right - a, r.bottom); lineTo(r.left + b, r.bottom); close()
}

/** Halo's angular figures, from [x]; returns where the next thing goes. */
private fun DrawScope.digits(s: String, x: Float, c: Color): Float {
    val h = size.height * 0.56f; val w = h * 0.52f; val top = (size.height - h) / 2
    val stroke = h * 0.15f; var at = x
    fun p(px: Float, py: Float) = Offset(at + px * w + (1 - py) * h * SLANT, top + py * h)
    for (d in s) {
        val seg = SEGMENTS.getOrNull(d - '0') ?: 0
        for ((i, l) in LINES.withIndex()) if (((seg shr i) and 1) != 0)
            drawLine(c, p(l[0], l[1]), p(l[2], l[3]), stroke, StrokeCap.Square)
        at += w + h * 0.3f
    }
    return at
}

private fun DrawScope.times(x: Float, c: Color) {
    val s = size.height * 0.2f; val y = size.height * 0.58f; val o = x + size.height * 0.12f
    drawLine(c, Offset(o + s * 0.3f, y), Offset(o + s, y + s), 1.8.dp.toPx())
    drawLine(c, Offset(o + s * 1.3f, y), Offset(o, y + s), 1.8.dp.toPx())
}

private fun DrawScope.bullet(x: Float, c: Color) {
    val h = size.height; val b = h * 0.77f; val t = h * 0.23f
    drawPath(Path().apply {
        moveTo(x, b); lineTo(x + h * 0.27f, b); lineTo(x + h * 0.44f, h * 0.42f); lineTo(x + h * 0.44f, t)
        lineTo(x + h * 0.2f, h * 0.46f); close()
    }, c)
}

private fun DrawScope.percent(x: Float, c: Color) {
    val h = size.height; val o = x + h * 0.1f; val r = h * 0.07f
    drawLine(c, Offset(o + h * 0.05f, h * 0.74f), Offset(o + h * 0.42f, h * 0.28f), 1.8.dp.toPx())
    drawCircle(c, r, Offset(o + h * 0.12f, h * 0.36f)); drawCircle(c, r, Offset(o + h * 0.38f, h * 0.67f))
}

private fun DrawScope.frag(c: Color) {
    val h = size.height; val o = Offset(size.width * 0.38f, h * 0.55f)
    drawCircle(c, h * 0.2f, o)
    drawRect(c, Offset(o.x - h * 0.07f, h * 0.22f), Size(h * 0.14f, h * 0.14f))
    drawLine(c, Offset(o.x + h * 0.05f, h * 0.26f), Offset(o.x + h * 0.24f, h * 0.38f), 1.5.dp.toPx())
}

/** The glow Halo shows for a plasma grenade. */
private fun DrawScope.plasma(c: Color) {
    val h = size.height; val o = Offset(size.width * 0.38f, h * 0.5f); val r = h * 0.36f
    drawCircle(Brush.radialGradient(0f to c, 0.5f to c, 1f to c.copy(alpha = 0f), center = o, radius = r), r, o)
}

/** A slanted tick for every round the magazine holds, those left lit; a big magazine takes two rows. */
private fun DrawScope.rounds(loaded: Int, of: Int) {
    if (of !in 1..200) return
    if (of <= 4) { longRounds(loaded, of); return }
    val rows = if (of > 30) 2 else 1; val per = (of + rows - 1) / rows
    val gap = 2.dp.toPx(); val h = (size.height - gap * (rows - 1)) / rows; val lean = h * SLANT
    val step = ((size.width - lean) / per).coerceAtMost(24.dp.toPx())
    val low = loaded * 4 <= of
    for (i in 0 until of) {
        val x = i % per * step + (rows - 1 - i / per) * (h + gap) * SLANT; val y = i / per * (h + gap)
        drawPath(leaning(Rect(x, y, x + step * 0.72f + lean, y + h), lean),
                 if (i >= loaded) LIT.copy(alpha = 0.18f) else if (low) RED else LIT)
    }
}

/** The sniper rifle's and the rocket launcher's few rounds, drawn as such. */
private fun DrawScope.longRounds(loaded: Int, of: Int) {
    val h = size.height * 0.4f; val w = size.width * 0.4f
    for (i in 0 until of) {
        val row = i / 2; val x = i % 2 * w * 1.12f + (1 - row) * h * SLANT * 2; val y = row * size.height * 0.56f
        val c = if (i < loaded) LIT else LIT.copy(alpha = 0.18f)
        drawRect(c, Offset(x, y), Size(w * 0.5f, h))
        drawPath(Path().apply {
            moveTo(x + w * 0.54f, y); lineTo(x + w * 0.7f, y + h * 0.1f); lineTo(x + w, y + h / 2)
            lineTo(x + w * 0.7f, y + h * 0.9f); lineTo(x + w * 0.54f, y + h); close()
        }, c)
    }
}

/** A row of slanted segments, as Halo draws health, a wrench after it. */
private fun DrawScope.condition(health: Float) {
    val lit = (health * PIPS).toInt().coerceIn(0, PIPS); val c = pipColour(lit)
    val h = size.height; val lean = h * SLANT; val step = 17.dp.toPx()
    for (i in 0 until PIPS) pip(Rect(i * step, 0f, i * step + step * 0.66f + lean, h), lean, c, i < lit)
    val x = PIPS * step + 6.dp.toPx(); val m = h / 2; val r = h * 0.24f; val s = h * 0.17f; val l = h * 1.05f     // the wrench
    drawLine(c, Offset(x + r, m), Offset(x + r + l, m), s)
    for ((o, a) in listOf(x + r to 135f + 90f, x + r + l to -45f)) drawArc(c, a, -270f, false, Offset(o - r, m - r), Size(r * 2, r * 2), style = Stroke(s))
}

private fun pipColour(lit: Int) = if (lit <= 2) RED else if (lit <= 4) YELLOW else LIT

private fun DrawScope.pip(r: Rect, lean: Float, c: Color, on: Boolean) {
    val p = leaning(r, lean)
    drawPath(p, c.copy(alpha = if (on) 0.6f else 0.08f))
    drawPath(p, c.copy(alpha = if (on) 1f else 0.25f), style = Stroke(1.2.dp.toPx()))
}

/** A plasma weapon's heat. */
private fun DrawScope.heat(part: Float) {
    val h = size.height * 0.6f; val p = leaning(Rect(0f, 0f, size.width, h), h * SLANT)
    drawPath(p, LIT.copy(alpha = 0.18f))
    clipRect(right = size.width * part) { drawPath(p, if (part > 0.75f) RED else LIT) }
    drawPath(p, LIT.copy(alpha = 0.7f), style = Stroke(1.dp.toPx()))
}

/** The shield bar, bent round the end of the health bar.  Both empty from the left, as Halo's health does. */
@Composable
private fun Shield(v: HaloVitals) {
    /* The game's values come ten times a second: slide between them. */
    val shield by animateFloatAsState(v.shield, tween(100, easing = LinearEasing), label = "shield")
    Canvas(Modifier.size(208.dp, 50.dp)) {
        val ox = size.width * 0.1f; val w = size.width - ox - 1.dp.toPx(); val h = size.height - 2.dp.toPx(); val oy = 1.dp.toPx()
        fun x(f: Float) = ox + f * w
        fun y(f: Float) = oy + f * h
        val bar = Path().apply {
            moveTo(x(0f), y(0f)); lineTo(x(0.89f), y(0f)); lineTo(x(1f), y(1f)); lineTo(x(0.78f), y(1f))
            lineTo(x(0.71f), y(0.47f)); lineTo(x(0.05f), y(0.47f)); close()
        }
        val low = shield < 0.25f
        val edge = if (low) RED else EDGE
        val round = Stroke(1.6.dp.toPx(), pathEffect = PathEffect.cornerPathEffect(4.dp.toPx()))
        drawPath(bar, PANEL_BOTTOM.copy(alpha = 0.25f))
        clipPath(bar) {
            clipRect(left = x(1f - shield.coerceIn(0f, 1f))) {
                drawPath(bar, if (low) Brush.verticalGradient(listOf(RED, RED)) else Brush.verticalGradient(listOf(SHIELD_TOP, PANEL_BOTTOM)))
            }
            if (shield > 1f) clipRect(left = x(1f - (shield - 1f) / 2f)) { drawPath(bar, OVERSHIELD) }
        }
        drawPath(bar, edge, style = round)
        drawPath(Path().apply {                                     // the shield beside it
            moveTo(0f, y(0.08f)); lineTo(ox * 0.8f, y(0.08f)); lineTo(ox * 0.85f, y(0.5f)); lineTo(ox * 0.35f, y(0.34f)); close()
        }, edge, style = round)

        val lit = (v.health * PIPS).toInt().coerceAtLeast(1)
        val c = pipColour(lit)
        val ph = h * 0.41f; val lean = ph * SLANT; val step = w * 0.081f; val left = x(0.685f) + lean - step * PIPS
        for (i in 0 until PIPS) {
            val at = left + i * step
            pip(Rect(at, y(0.59f), at + step * 0.62f + lean, y(0.59f) + ph), -lean, c, i >= PIPS - lit)
        }
        val cx = left - step * 0.9f; val cy = y(0.79f); val a = h * 0.17f     // the cross
        drawLine(c, Offset(cx - a, cy), Offset(cx + a, cy), a * 0.75f); drawLine(c, Offset(cx - a * 0.3f, cy - a), Offset(cx + a * 0.3f, cy + a), a * 0.75f)
    }
}

/** Seven-segment figures: which of [LINES] each one has. */
private val SEGMENTS = intArrayOf(0x3F, 0x06, 0x5B, 0x4F, 0x66, 0x6D, 0x7D, 0x07, 0x7F, 0x6F)
private val LINES = arrayOf(floatArrayOf(0f, 0f, 1f, 0f), floatArrayOf(1f, 0f, 1f, 0.5f), floatArrayOf(1f, 0.5f, 1f, 1f),
                            floatArrayOf(0f, 1f, 1f, 1f), floatArrayOf(0f, 0.5f, 0f, 1f), floatArrayOf(0f, 0f, 0f, 0.5f),
                            floatArrayOf(0f, 0.5f, 1f, 0.5f))

/** Of the sizes given here, so the map keeps its room. */
private const val SCALE = 0.8f
private const val SLANT = 0.43f
private const val PIPS = 8          // as on Halo's own health bar
private val CELL_GAP = (-9).dp      // the slanted ends sit side by side
private val INK = Color(0xFFE8F1FF)
private val EDGE = Color(0xFFBCD6FA)
private val NAME = Color(0xFFA9C8F4)
private val PANEL_TOP = Color(0xFF3F76CC)
private val PANEL_BOTTOM = Color(0xFF335C9F)
private val LOW_TOP = Color(0xFFC4503A)
private val LOW_BOTTOM = Color(0xFF9E3A2A)
private val SHIELD_TOP = Color(0xFF5289D8)
private val LIT = Color(0xFF5AA6F8)
private val RED = Color(0xFFFF4A3A)
private val YELLOW = Color(0xFFFFD04A)
private val OVERSHIELD = Color(0xFF8CFF9E)
