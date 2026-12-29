package com.boxxy.companion.halo

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The Covenant ship and the sky behind Halo 2's main menu, read from the
 * player's own disc and drawn in the menu's dark blue (Halo2Scene shows them).
 * They belong to the game, so the app has neither: they are made on the
 * device, once.
 *
 * mainmenu.map is an uncompressed Halo 2 Xbox map (header version 8).  Header:
 * tag index offset +0x10, its size +0x14, tag data size +0x18 (right after the
 * index); tag names +0x2C4 (count +0x2C0), where each starts +0x2CC.
 * Reflexives are (count, address).  Used here:
 *
 *   mode (model)   +20 bounds of the packed positions and texture coordinates;
 *                  +36 sections (92 B: vertices +4, data offset +56, size +60,
 *                  size less its header +68, resources +72); +96 materials
 *                  (32 B, shader id +12)
 *   resource       16 B: type, .., what it holds +4 and +6, size +8, offset +12
 *   part           72 B: material +4, first index +6, indices +8 (a strip)
 *   bitm (texture) +68 images (116 B: width +4, height +6, format +12, data
 *                  offset +28, size +52)
 *
 * Data offsets are into the map; the top two bits would name another file.
 * No Android here, so that it can be run on a computer.  Anything unexpected
 * throws IOException or a RuntimeException.
 */
internal class Halo2Ship(private val file: FileChannel, private val start: Long, private val size: Long) {
    /** ARGB, [WIDTH] x [HEIGHT]. */
    class Layers(val sky: IntArray, val ship: IntArray)

    private class Tag(val kind: Int, val name: String, val at: Int)
    private class Texture(val w: Int, val h: Int, val rgb: IntArray)
    /** x y z, normal, u v per corner, three corners per triangle. */
    private class Part(val material: String, val corners: FloatArray)

    private val data: ByteBuffer
    private val base: Int
    private val tags = HashMap<Int, Tag>()

    init {
        val h = read(0, 2048)
        if (h.getInt(0) != 0x68656164 || h.getInt(4) != 8) throw IOException("not a Halo 2 map")
        val indexAt = h.getInt(0x10); val indexSize = h.getInt(0x14)
        val index = read(indexAt.toLong(), indexSize)
        data = read(indexAt.toLong() + indexSize, h.getInt(0x18))
        val names = read(h.getInt(0x2C4).toLong(), h.getInt(0x2C8))
        val nameAt = read(h.getInt(0x2CC).toLong(), h.getInt(0x2C0) * 4)
        val first = index.getInt(8) - (index.getInt(0) - 32)
        base = index.getInt(first + 8)
        for (i in 0 until index.getInt(24)) {
            val o = first + 16 * i
            val id = index.getInt(o + 4); val kind = index.getInt(o)
            if (kind != MODE && kind != BITM && kind != SHAD) continue
            var n = nameAt.getInt((id and 0xFFFF) * 4)
            val name = StringBuilder()
            while (names.get(n) != 0.toByte()) name.append(names.get(n++).toInt().toChar())
            tags[id] = Tag(kind, name.toString().substringAfterLast('\\'), index.getInt(o + 8) - base)
        }
    }

    fun draw(): Layers {
        val sky = model("cinematic_newmombasa").filter { it.material == "bridge_sky_dome" }
        val ship = model("capital_ship", section = 2)
        if (sky.isEmpty() || ship.isEmpty()) throw IOException("no sky or ship")
        return Layers(Picture(floatArrayOf(0f, 0f, 18f), floatArrayOf(-60f, 100f, 48f), 62f, false).draw(sky),
                      Picture(floatArrayOf(-225f, 212f, -122f), floatArrayOf(-72f, 0f, -56f), 57f, true).draw(ship))
    }

    private fun read(at: Long, n: Int): ByteBuffer {
        if (at < 0 || n <= 0 || n > MOST || at + n > size) throw IOException("outside the map: $at + $n")
        val b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        while (b.hasRemaining()) if (file.read(b, start + at + b.position()) <= 0) throw IOException("cut short")
        b.rewind()
        return b
    }

    /** What a tag's pointer leads to; only this map's own. */
    private fun raw(at: Int, n: Int): ByteBuffer {
        if (at ushr 30 != 0) throw IOException("in another file")
        return read(at.toLong(), n)
    }

    private fun find(kind: Int, name: String) =
        tags.values.firstOrNull { it.kind == kind && it.name == name } ?: throw IOException("no $name")

    private fun block(o: Int, i: Int, each: Int): Int {
        if (i !in 0 until data.getInt(o)) throw IOException("no item $i")
        return data.getInt(o + 4) - base + i * each
    }

    private fun model(name: String, section: Int? = null): List<Part> {
        val m = find(MODE, name).at
        val bounds = block(m + 20, 0, 56).let { o -> FloatArray(10) { data.getFloat(o + 4 * it) } }
        val sections = if (section != null) listOf(section) else (0 until data.getInt(m + 36)).toList()
        return sections.flatMap { section(m, block(m + 36, it, 92), bounds) }
    }

    private fun section(m: Int, o: Int, bounds: FloatArray): List<Part> {
        val count = data.getShort(o + 4).toInt() and 0xFFFF
        val total = data.getInt(o + 60)
        val all = raw(data.getInt(o + 56), total)
        val from = total - data.getInt(o + 68) - 4
        var parts = 0 to 0; var strip = 0; var pos = 0 to 0; var uv = 0 to 0; var normals = 0 to 0
        for (i in 0 until data.getInt(o + 72)) {
            val r = block(o + 72, i, 16)
            val here = from + data.getInt(r + 12) to data.getInt(r + 8)
            val what = data.getShort(r + 4).toInt(); val which = data.getShort(r + 6).toInt()
            if (data.get(r).toInt() == 2) when (which) { 0 -> pos = here; 1 -> uv = here; 2 -> normals = here }
            else when (what) { 0 -> parts = here; 32 -> strip = here.first }
        }
        if (count == 0 || pos.second < 6 * count || uv.second < 4 * count || normals.second < 12 * count) throw IOException("vertices")
        val stride = pos.second / count
        val v = FloatArray(count * 8)
        fun packed(at: Int, k: Int) = bounds[2 * k] + (all.getShort(at) + 32768) / 65535f * (bounds[2 * k + 1] - bounds[2 * k])
        for (i in 0 until count) {
            for (k in 0..2) v[8 * i + k] = packed(pos.first + i * stride + 2 * k, k)
            val n = all.getInt(normals.first + i * 12)          // 11, 11 and 10 bits
            v[8 * i + 3] = (n shl 21 shr 21) / 1023f; v[8 * i + 4] = (n shl 10 shr 21) / 1023f; v[8 * i + 5] = (n shr 22) / 511f
            for (k in 0..1) v[8 * i + 6 + k] = packed(uv.first + i * 4 + 2 * k, 3 + k)
        }
        return (0 until parts.second / 72).map { p ->
            val q = parts.first + 72 * p
            val a = all.getShort(q + 6).toInt() and 0xFFFF; val n = all.getShort(q + 8).toInt() and 0xFFFF
            fun corner(i: Int) = all.getShort(strip + 2 * i).toInt() and 0xFFFF
            var used = 0; val out = FloatArray(max(0, n - 2) * 24)
            for (i in a until a + n - 2) {
                val x = corner(i); val y = corner(i + 1); val z = corner(i + 2)
                if (x == y || y == z || x == z) continue
                for (c in intArrayOf(x, y, z)) { v.copyInto(out, used, 8 * c, 8 * c + 8); used += 8 }
            }
            val shader = data.getInt(block(m + 96, all.getShort(q + 4).toInt(), 32) + 12)
            Part(tags[shader]?.name ?: "", out.copyOf(used))
        }
    }

    private fun texture(name: String): Texture {
        val o = block(find(BITM, name).at + 68, 0, 116)
        val w = data.getShort(o + 4).toInt(); val h = data.getShort(o + 6).toInt(); val format = data.getShort(o + 12).toInt()
        if (w !in 4..2048 || h !in 4..2048) throw IOException("$name is $w x $h")
        val b = raw(data.getInt(o + 28), data.getInt(o + 52))
        val out = IntArray(w * h)
        when (format) {
            Y8 -> for (y in 0 until h) for (x in 0 until w) out[y * w + x] = (b.get(swizzled(w, h, x, y)).toInt() and 0xFF) * 0x10101
            DXT1, DXT5 -> {                                     // the colours; what DXT5 adds is not needed
                val each = if (format == DXT1) 8 else 16
                val four = IntArray(4)
                for (k in 0 until (w / 4) * (h / 4)) {
                    val at = k * each + each - 8
                    four[0] = rgb(b.getShort(at).toInt()); four[1] = rgb(b.getShort(at + 2).toInt())
                    four[2] = third(four[0], four[1]); four[3] = third(four[1], four[0])
                    val bits = b.getInt(at + 4); val x = k % (w / 4) * 4; val y = k / (w / 4) * 4
                    for (j in 0..15) out[(y + j / 4) * w + x + j % 4] = four[bits ushr 2 * j and 3]
                }
            }
            else -> throw IOException("$name has format $format")
        }
        return Texture(w, h, out)
    }

    private fun rgb(c: Int) = ((c shr 11 and 31) * 255 / 31 shl 16) or ((c shr 5 and 63) * 255 / 63 shl 8) or ((c and 31) * 255 / 31)
    private fun third(a: Int, b: Int): Int {
        var o = 0
        for (s in intArrayOf(0, 8, 16)) o = o or ((2 * (a shr s and 255) + (b shr s and 255)) / 3 shl s)
        return o
    }
    /** Where the Xbox keeps a pixel of an uncompressed texture: the bits of x and y in turn. */
    private fun swizzled(w: Int, h: Int, x: Int, y: Int): Int {
        var o = 0; var bit = 0; var i = 1
        while (i < max(w, h)) {
            if (i < w) { if (x and i != 0) o = o or (1 shl bit); bit++ }
            if (i < h) { if (y and i != 0) o = o or (1 shl bit); bit++ }
            i = i shl 1
        }
        return o
    }

    /** One layer, seen from [eye]: the ship with nothing behind it, or the sky. */
    private inner class Picture(private val eye: FloatArray, at: FloatArray, fov: Float, private val ship: Boolean) {
        private val w = WIDTH * 2; private val h = HEIGHT * 2                    // two by two for each pixel shown
        private val ahead = unit(at[0] - eye[0], at[1] - eye[1], at[2] - eye[2])
        private val right = unit(ahead[1], -ahead[0], 0f)
        private val up = floatArrayOf(right[1] * ahead[2], -right[0] * ahead[2], right[0] * ahead[1] - right[1] * ahead[0])
        private val lens = tan(fov * PI.toFloat() / 360)
        // A band of the picture at a time, to need little memory.
        private val depth = FloatArray(w * BAND); private val colour = FloatArray(w * BAND * 3); private val cover = FloatArray(w * BAND)
        private val c = FloatArray(3)

        fun draw(parts: List<Part>): IntArray {
            val textures = HashMap<String, Texture>()
            // Light last: it lies over the rest.
            val ready = parts.sortedBy { it.material.startsWith(LIGHT) }.map { p ->
                val name = TEXTURES[p.material] ?: throw IOException("material ${p.material}")
                Triple(projected(p.corners), textures.getOrPut(name) { texture(name) }, p.material.startsWith(LIGHT))
            }
            val out = IntArray(WIDTH * HEIGHT)
            for (top in 0 until h step BAND) {
                depth.fill(Float.MAX_VALUE); colour.fill(0f); cover.fill(if (ship) 0f else 1f)
                for ((t, texture, light) in ready) for (i in t.indices step 24) triangle(t, i, texture, light, top)
                for (y in top / 2 until min(h, top + BAND) / 2) for (x in 0 until WIDTH) {
                    var a = 0f; c.fill(0f)
                    for (k in 0..3) {
                        val o = (y * 2 - top + k / 2) * w + x * 2 + k % 2
                        a += cover[o]; for (j in 0..2) c[j] += colour[3 * o + j]
                    }
                    if (a <= 0f) continue
                    fun byte(v: Float) = min(255f, v * 255 + 0.5f).toInt()
                    out[y * WIDTH + x] = (byte(a / 4) shl 24) or (byte(c[0] / a) shl 16) or (byte(c[1] / a) shl 8) or byte(c[2] / a)
                }
            }
            return out
        }

        /** Per corner: x, y on the screen, 1/depth, u and v over depth, normal.  Cut where it passes the eye. */
        private fun projected(v: FloatArray): FloatArray {
            var out = FloatArray(v.size + 24); var used = 0
            val poly = Array(4) { FloatArray(8) }
            fun far(o: Int) = (v[o] - eye[0]) * ahead[0] + (v[o + 1] - eye[1]) * ahead[1] + (v[o + 2] - eye[2]) * ahead[2]
            for (t in v.indices step 24) {
                var n = 0
                for (j in 0..2) {
                    val a = t + 8 * j; val b = t + 8 * ((j + 1) % 3); val da = far(a); val db = far(b)
                    if (da > NEAR) { v.copyInto(poly[n++], 0, a, a + 8) }
                    if (da > NEAR != db > NEAR) { val s = (NEAR - da) / (db - da); val p = poly[n++]; for (k in 0..7) p[k] = v[a + k] + (v[b + k] - v[a + k]) * s }
                }
                for (k in 1 until n - 1) {
                    if (used + 24 > out.size) out = out.copyOf(out.size * 2)
                    for (p in arrayOf(poly[0], poly[k], poly[k + 1])) {
                        val x = p[0] - eye[0]; val y = p[1] - eye[1]; val z = p[2] - eye[2]
                        val q = 1 / (x * ahead[0] + y * ahead[1] + z * ahead[2])
                        out[used] = w / 2f + (x * right[0] + y * right[1] + z * right[2]) * q / lens * h / 2
                        out[used + 1] = h / 2f - (x * up[0] + y * up[1] + z * up[2]) * q / lens * h / 2
                        out[used + 2] = q; out[used + 3] = p[6] * q; out[used + 4] = p[7] * q
                        out[used + 5] = p[3]; out[used + 6] = p[4]; out[used + 7] = p[5]
                        used += 8
                    }
                }
            }
            return out.copyOf(used)
        }

        private fun triangle(t: FloatArray, i: Int, texture: Texture, light: Boolean, top: Int) {
            val ax = t[i]; val ay = t[i + 1]; val bx = t[i + 8]; val by = t[i + 9]; val cx = t[i + 16]; val cy = t[i + 17]
            val y0 = max(top, floor(min(ay, min(by, cy))).toInt()); val y1 = min(min(top + BAND, h) - 1, ceil(max(ay, max(by, cy))).toInt())
            if (y0 > y1) return
            val x0 = max(0, floor(min(ax, min(bx, cx))).toInt()); val x1 = min(w - 1, ceil(max(ax, max(bx, cx))).toInt())
            val area = (bx - ax) * (cy - ay) - (cx - ax) * (by - ay)
            if (area > -1e-6f && area < 1e-6f) return
            for (y in y0..y1) for (x in x0..x1) {
                val px = x + 0.5f - ax; val py = y + 0.5f - ay
                val b = (px * (cy - ay) - (cx - ax) * py) / area; val g = ((bx - ax) * py - px * (by - ay)) / area; val a = 1 - b - g
                if (a < 0 || b < 0 || g < 0) continue
                fun mix(k: Int) = a * t[i + k] + b * t[i + 8 + k] + g * t[i + 16 + k]
                val far = 1 / mix(2); val o = (y - top) * w + x
                if (far >= depth[o]) continue
                sample(texture, mix(3) * far, mix(4) * far)
                val sx = ((x + 0.5f) / w - 0.5f) * 2 * lens * w / h; val sy = (0.5f - (y + 0.5f) / h) * 2 * lens
                if (light) light(o, eye[2] + far * (ahead[2] + right[2] * sx + up[2] * sy))
                else {
                    depth[o] = far
                    val bright = c[0] * 0.35f + c[1] * 0.45f + c[2] * 0.2f
                    if (ship) { cover[o] = 1f; hull(o, bright, mix(5), mix(6), mix(7), sx, sy) }
                    else { val k = bright.pow(1.35f); put(o, 0.028f + 0.36f * k, 0.036f + 0.46f * k, 0.085f + 0.90f * k) }
                }
            }
        }

        private fun put(o: Int, r: Float, g: Float, b: Float) { colour[3 * o] = r; colour[3 * o + 1] = g; colour[3 * o + 2] = b }

        /** Lit from above and behind, with a rim of the sky's light. */
        private fun hull(o: Int, bright: Float, nx: Float, ny: Float, nz: Float, sx: Float, sy: Float) {
            val n = max(1e-6f, sqrt(nx * nx + ny * ny + nz * nz))
            var along = 0f; var l = 0f
            for (k in 0..2) { val v = ahead[k] + right[k] * sx + up[k] * sy; along += v * (if (k == 0) nx else if (k == 1) ny else nz) / n; l += v * v }
            val over = max(0f, (nx * SUN[0] + ny * SUN[1] + nz * SUN[2]) / n)
            val rim = (1 + along / sqrt(l)).coerceIn(0f, 1f).let { it * it * it }
            val k = (0.25f + 1.5f * bright) * (0.16f + 0.46f * over + 0.15f * (0.5f - 0.5f * nz / n)) + 0.24f * rim
            put(o, 0.012f + 0.42f * k, 0.016f + 0.55f * k, 0.036f + 1.12f * k)
        }

        /** The beam beneath the ship, fading downwards; [z] is how high it is here. */
        private fun light(o: Int, z: Float) {
            var s = max(c[0], max(c[1], c[2]))
            val fade = if (z < -12) ((z + 146) / 125).coerceIn(0f, 1f) else 1f
            s = min(1f, s * s * 0.62f * fade * fade)
            put(o, colour[3 * o] * (1 - s) + 0.42f * s, colour[3 * o + 1] * (1 - s) + 0.62f * s, colour[3 * o + 2] * (1 - s) + 1.25f * s)
            cover[o] = cover[o] * (1 - s) + s
        }

        /** The texture at u, v into [c], smoothed between its pixels. */
        private fun sample(t: Texture, u: Float, v: Float) {
            val x = (u - floor(u)) * t.w - 0.5f; val y = (v - floor(v)) * t.h - 0.5f
            val i = floor(x).toInt(); val j = floor(y).toInt(); val fx = x - i; val fy = y - j
            c.fill(0f)
            for (k in 0..3) {
                val p = t.rgb[((j + k / 2 + t.h) % t.h) * t.w + (i + k % 2 + t.w) % t.w]
                val s = (if (k % 2 == 1) fx else 1 - fx) * (if (k > 1) fy else 1 - fy) / 255
                c[0] += (p shr 16 and 255) * s; c[1] += (p shr 8 and 255) * s; c[2] += (p and 255) * s
            }
        }
    }

    companion object {
        const val WIDTH = 1240; const val HEIGHT = 1080
        private const val BAND = 120
        private const val NEAR = 0.05f
        /** More than anything here needs, in case a size is nonsense. */
        private const val MOST = 8 shl 20
        private const val MODE = 0x6D6F6465; private const val BITM = 0x6269746D; private const val SHAD = 0x73686164
        private const val Y8 = 1; private const val DXT1 = 14; private const val DXT5 = 16
        private const val LIGHT = "antigrav"
        /** What each material's shader mainly shows. */
        private val TEXTURES = mapOf(
            "bridge_sky_dome" to "bridge_sky_dome",
            "capital_ship_a" to "capital_ship_a", "capital_ship_b" to "capital_ship_b", "capital_ship_c" to "capital_ship_a",
            "antigrav_effects" to "capital_ship_anitgrav", "antigrav_effects2" to "capital_ship_anitgrav_particles",
        )
        private val SUN = unit(-0.35f, -0.25f, 0.9f)
        private fun unit(x: Float, y: Float, z: Float): FloatArray { val l = sqrt(x * x + y * y + z * z); return floatArrayOf(x / l, y / l, z / l) }
    }
}
