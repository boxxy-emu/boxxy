package com.boxxy.companion.halo

import android.graphics.RuntimeShader
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.min
import kotlin.random.Random

/** A player profile as Halo keeps it: its name, the campaign levels finished
 *  (in the game's order) and the one played last, or -1. */
internal data class HaloProfile(val name: String, val done: List<Boolean>, val last: Int) {
    /** The same profile with all that [o] has finished, and more. */
    fun ahead(o: HaloProfile) = name == o.name && done != o.done && o.done.indices.all { !o.done[it] || done.getOrElse(it) { false } }
}

/**
 * The profile last seen, for the main menu: Halo itself has none loaded there
 * until the player picks one.
 */
internal class ProfileStore(private val file: File) {
    fun load(): HaloProfile? = try {
        if (!file.isFile) null
        else DataInputStream(file.inputStream().buffered()).use { inp ->
            HaloProfile(inp.readUTF(), List(inp.readInt().coerceIn(0, 64)) { inp.readBoolean() }, inp.readInt())
        }
    } catch (e: IOException) { null }

    fun save(p: HaloProfile) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeUTF(p.name); out.writeInt(p.done.size); p.done.forEach { out.writeBoolean(it) }; out.writeInt(p.last)
            }
            tmp.renameTo(file)
        } catch (_: IOException) {}
    }
}

/**
 * What the map's place shows outside a level (starting up, the main menu,
 * loading, a cutscene): the game's own [scene], and, once a profile is known,
 * its way through the campaign, in the right-hand [listWidth] of the screen.
 */
@Composable
internal fun HaloIdle(profile: HaloProfile?, levels: List<String>, hud: TextStyle, cyan: Color, background: Color,
                      listWidth: Float, scene: @Composable (centred: Boolean) -> Unit) {
    Box(Modifier.fillMaxSize().background(background)) {
        scene(profile == null)
        if (profile != null) {
            Column(Modifier.align(Alignment.CenterEnd).fillMaxWidth(listWidth).padding(end = 14.dp)) {
                Text(profile.name, style = hud.copy(fontSize = 17.sp, color = cyan), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val done = profile.done.count { it }
                Text("$done of ${levels.size} levels completed",
                     style = hud.copy(fontSize = 12.sp, letterSpacing = 0.5.sp, color = cyan.copy(alpha = 0.7f)))
                Spacer(Modifier.height(9.dp))
                levels.forEachIndexed { i, name -> Level(name, profile.done.getOrElse(i) { false }, i == profile.last, hud, cyan) }
            }
        }
    }
}

/** Halo's ring turning among stars: in the middle, or to the left, beside the campaign. */
@Composable
internal fun HaloRing(centred: Boolean) {
    var ms by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        val start = withFrameMillis { it }
        while (true) withFrameMillis { if (it - start - ms >= FRAME_MS) ms = it - start }     // 30 a second is plenty
    }
    val ring = remember { try { RuntimeShader(RING) } catch (e: IllegalArgumentException) { Log.e("halo-map", "ring", e); null } }
    val stars = remember {
        val r = Random(12)
        List(90) { floatArrayOf(r.nextFloat(), r.nextFloat(), 0.12f + 0.45f * r.nextFloat() * r.nextFloat(), 0.6f + r.nextFloat()) }
    }
    Canvas(Modifier.fillMaxSize()) {
        for (s in stars) drawCircle(Color.White.copy(alpha = s[2]), s[3] * density * 0.6f, Offset(s[0] * size.width, s[1] * size.height))
        val centre = if (centred) Offset(size.width / 2, size.height / 2) else Offset(size.width * 0.255f, size.height / 2)
        if (ring != null) {
            val s = ms / 1000f
            ring.setFloatUniform("centre", centre.x, centre.y)
            ring.setFloatUniform("radius", min(size.height * 0.38f, size.width * (if (centred) 0.36f else 0.21f)))
            ring.setFloatUniform("turn", 0.7f + s * TURN)
            ring.setFloatUniform("roll", s * ROLL)
            ring.setFloatUniform("time", s)
            drawRect(ShaderBrush(ring))
        }
    }
}

@Composable
private fun Level(name: String, done: Boolean, last: Boolean, hud: TextStyle, cyan: Color) {
    val orange = Color(0xFFFF9466)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.5.dp)) {
        // A diamond, as the waypoints are: full when finished, orange where the player was last.
        Canvas(Modifier.size(9.dp)) {
            val c = size.width / 2
            val p = Path().apply { moveTo(c, 0f); lineTo(size.width, c); lineTo(c, size.height); lineTo(0f, c); close() }
            val ink = if (last) orange else cyan.copy(alpha = if (done) 1f else 0.35f)
            if (done) drawPath(p, ink) else drawPath(p, ink, style = Stroke(1.dp.toPx()))
        }
        Spacer(Modifier.width(9.dp))
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis,
             style = hud.copy(fontSize = 13.sp, letterSpacing = 0.4.sp,
                              color = if (last) orange else Color(0xFFDCEFF7).copy(alpha = if (done) 1f else 0.4f)))
    }
}

/**
 * The ring, worked out per pixel: a plated metal band standing upright and
 * leaning a little, with seas, land and cloud on its inside, turning like a
 * coin on its edge and, slower, like a wheel.  A ray from the eye is taken into the ring's own space
 * (its axis is z), where the band is two cylinders and the flat rims between.
 */
private const val RING = """
uniform float2 centre; uniform float radius; uniform float turn; uniform float roll; uniform float time;

const float EYE = 3.4;      // from the centre, in ring radii
const float BAND = 0.105;   // half the width
const float OUT = 1.028;    // the outer face
const float LEAN_BACK = 0.22; const float LEAN_SIDE = 0.3;

float hash(float3 p) { p = fract(p * float3(0.1031, 0.1030, 0.0973)); p += dot(p, p.yzx + 33.33); return fract((p.x + p.y) * p.z); }
float noise(float3 p) {
    float3 i = floor(p); float3 f = fract(p); f = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(hash(i), hash(i + float3(1,0,0)), f.x), mix(hash(i + float3(0,1,0)), hash(i + float3(1,1,0)), f.x), f.y),
               mix(mix(hash(i + float3(0,0,1)), hash(i + float3(1,0,1)), f.x), mix(hash(i + float3(0,1,1)), hash(i + float3(1,1,1)), f.x), f.y), f.z);
}
float fbm(float3 p) {
    float s = 0.0; float a = 0.5;
    for (int i = 0; i < 5; i++) { s += a * noise(p); p = p * 2.07 + 17.3; a *= 0.5; }
    return s;
}
// View to ring space; the light, fixed in view, goes the same way.
float3 toRing(float3 v) {
    float c = cos(LEAN_SIDE); float s = sin(LEAN_SIDE); v = float3(c * v.x - s * v.y, s * v.x + c * v.y, v.z);
    c = cos(LEAN_BACK); s = sin(LEAN_BACK); v = float3(v.x, c * v.y + s * v.z, c * v.z - s * v.y);
    c = cos(turn); s = sin(turn); v = float3(c * v.x - s * v.z, v.y, s * v.x + c * v.z);
    c = cos(roll); s = sin(roll); return float3(c * v.x - s * v.y, s * v.x + c * v.y, v.z);
}
float3 land(float3 p, float3 sun) {
    float across = abs(p.z) / BAND;
    float lit = 0.36 + 0.85 * max(0.0, dot(normalize(float3(-p.xy, 0.0)), sun));
    if (across > 0.93) return float3(0.50, 0.57, 0.63) * lit;                       // the walls that hold the air in
    float h = fbm(p * 5.5 + 3.0) + 0.05 * (1.0 - across);
    float fine = fbm(p * 26.0);
    float3 sea = mix(float3(0.02, 0.10, 0.24), float3(0.07, 0.34, 0.48), smoothstep(0.36, 0.50, h));
    float3 ground = mix(float3(0.16, 0.30, 0.13), float3(0.42, 0.37, 0.24), smoothstep(0.42, 0.62, fine));
    ground = mix(ground, float3(0.78, 0.82, 0.85), smoothstep(0.64, 0.72, h + 0.12 * (fine - 0.5)));
    float3 c = mix(sea, ground, smoothstep(0.500, 0.512, h));
    float cloud = smoothstep(0.50, 0.80, fbm(p * float3(9.0, 9.0, 24.0) + 1.6 * fbm(p * 12.0 + 40.0) + float3(time * 0.02, 0.0, 9.0)));
    c = mix(c, float3(0.92, 0.96, 1.0), 0.75 * cloud);
    c = mix(c, float3(0.35, 0.62, 0.85), 0.12);                                     // air
    return c * lit;
}
float3 hull(float3 p, float3 sun, float3 dir) {
    float3 n = normalize(float3(p.xy, 0.0));
    float a = atan(p.y, p.x) / 6.2831853 + 0.5; float w = p.z / BAND;
    float3 c = float3(0.27, 0.32, 0.37);
    float2 big = float2(a * 48.0, (w * 0.5 + 0.5) * 3.0);
    float2 small = float2(a * 240.0, (w * 0.5 + 0.5) * 12.0);
    c *= 0.72 + 0.35 * hash(float3(floor(big), 1.0)) + 0.28 * hash(float3(floor(small), 2.0));
    float2 e = min(fract(big), 1.0 - fract(big)); float2 f = min(fract(small), 1.0 - fract(small));
    c *= mix(0.35, 1.0, smoothstep(0.0, 0.05, min(e.x, e.y * 0.6)));                // plates, and the seams between
    c *= mix(0.75, 1.0, smoothstep(0.0, 0.16, min(f.x, f.y)));
    c *= mix(0.45, 1.0, smoothstep(0.05, 0.09, abs(w)));                            // a trench round the middle
    float d = max(0.0, dot(n, sun));
    c *= 0.42 + 0.95 * d;
    c += float3(0.45, 0.55, 0.62) * 0.35 * pow(max(0.0, dot(reflect(dir, n), sun)), 18.0);
    if (hash(float3(floor(small), 5.0)) > 0.972) c += float3(0.18, 0.55, 0.70) * smoothstep(0.2, 0.4, min(f.x, f.y));   // lights
    return c;
}
float4 trace(float2 px) {
    float2 q = (px - centre) / radius;
    float3 o = toRing(float3(0.0, 0.0, EYE));
    float3 d = toRing(normalize(float3(q.x, -q.y, -EYE)));
    float3 sun = toRing(normalize(float3(-0.50, 0.50, 0.71)));
    float a = dot(d.xy, d.xy); float b = dot(o.xy, d.xy); float oo = dot(o.xy, o.xy);
    float best = 1e9; float3 c = float3(0.0);
    float k = b * b - a * (oo - OUT * OUT);
    if (k <= 0.0) return float4(0.0);
    float s = (-b - sqrt(k)) / a; float3 p = o + s * d;
    if (abs(p.z) < BAND) { best = s; c = hull(p, sun, d); }
    // The rim that faces the eye.
    float side = o.z > 0.0 ? 1.0 : -1.0;
    s = (side * BAND - o.z) / d.z; p = o + s * d; float rr = dot(p.xy, p.xy);
    if (s > 0.0 && s < best && rr > 1.0 && rr < OUT * OUT) {
        best = s; c = float3(0.55, 0.63, 0.69) * (0.38 + 0.6 * max(0.0, side * sun.z)) * (0.85 + 0.15 * step(0.12, fract(atan(p.y, p.x) * 38.197)));
    }
    k = b * b - a * (oo - 1.0);
    if (k > 0.0) { s = (-b + sqrt(k)) / a; p = o + s * d; if (s < best && abs(p.z) < BAND) { best = s; c = land(p, sun); } }
    return best < 1e8 ? float4(c, 1.0) : float4(0.0);
}
half4 main(float2 px) {
    float2 q = (px - centre) / radius;
    if (dot(q, q) > 1.7) return half4(0.0);
    float4 c = trace(px + float2(-0.375, -0.125)) + trace(px + float2(0.125, -0.375))
             + trace(px + float2(0.375, 0.125)) + trace(px + float2(-0.125, 0.375));
    return half4(c * 0.25);
}
"""

private const val FRAME_MS = 30L
/** The turn a second, in radians: once round in about 50 s. */
private const val TURN = 0.125f
/** And like a wheel: once a minute. */
private const val ROLL = 0.10472f
