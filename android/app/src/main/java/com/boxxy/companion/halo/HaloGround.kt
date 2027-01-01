package com.boxxy.companion.halo

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The height of the floor at every point of a section, as reached from one
 * place: what the map's cutaway is measured from.  Floors are followed
 * outwards from the player, so a slope or a ramp stays whole, and where
 * storeys overlap the one nearest by foot wins.  Points that cannot be
 * walked to take the nearest such floor's height, but no more than the
 * player's own unless they are right beside it: a balcony must not raise the
 * cut over the hall next to it.
 */
class HaloGround(
    val x0: Float, val y0: Float, val cell: Float, val w: Int, val h: Int,
    /** Row by row from ([x0], [y0]); never empty. */
    val heights: FloatArray,
    /** How far above those the walls are cut (see [HaloFloors.rise]). */
    val rises: FloatArray,
    /** The player's floor when this was worked out. */
    val level: Float,
) {
    /** For the shader: height and rise, point by point. */
    fun pairs() = FloatArray(heights.size * 2) { if (it and 1 == 0) heights[it / 2] else rises[it / 2] }

    fun at(x: Float, y: Float): Float {
        val i = ((x - x0) / cell + 0.5f).toInt().coerceIn(0, w - 1)
        val j = ((y - y0) / cell + 0.5f).toInt().coerceIn(0, h - 1)
        return heights[j * w + i]
    }

    /** The height to look at for a player at [pos]: their floor, or, in flight or on a lift, themselves. */
    fun view(pos: FloatArray): Float =
        at(pos[0], pos[1]).let { if (pos[2] > it - JUMP && pos[2] < it + JUMP) it else pos[2] }

    companion object {
        /** Feet up to this far above a floor are over it: a jump. */
        const val JUMP = 1.2f
        /** World units (about 3 m each) of wall shown at least: a storey's, no ceiling. */
        const val RISE = 0.9f
    }
}

/**
 * Every walkable surface of a section, and of the explored rooms around it, on a grid (several heights to a column
 * where storeys overlap), and the [HaloGround] for where the player is.  All
 * on the map thread.
 */
internal class HaloFloors(private val sec: HaloSection, around: HaloElsewhere?) {
    /* Both as one: the section's faces, then those around it. */
    private val v = if (around == null) sec.verts else sec.verts + around.verts
    private val tri = if (around == null) sec.tri else
        sec.tri + IntArray(around.corners.size) { around.corners[it] + sec.verts.size / 3 }
    private val up = if (around == null) sec.triUp else sec.triUp + around.faceUp
    private val tris = up.size
    private fun material(t: Int) = if (t < sec.tris) sec.triMat[t] else HaloSection.OTHER
    private var x0 = 0f; private var y0 = 0f; private var cell = CELL
    private var w = 0; private var h = 0
    /** Column c's heights are z[first[c] until first[c + 1]]. */
    private var first = IntArray(1)
    private var z = FloatArray(0)

    private var ground: HaloGround? = null
    private var wrongSince = 0L

    init { rasterise() }

    private fun walkable(t: Int): Boolean {
        val m = material(t)
        return up[t] >= WALKABLE && m != HaloSection.WATER && m != HaloSection.INVISIBLE &&
            (t >= sec.tris || sec.anyRoom(sec.triCl[t]) { !sec.boundary[it] })
    }

    private fun rasterise() {
        var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        x0 = Float.MAX_VALUE; y0 = Float.MAX_VALUE
        val faces = (0 until tris).filter { walkable(it) }
        for (t in faces) for (k in 0..2) {
            val i = tri[3 * t + k] * 3
            x0 = min(x0, v[i]); x1 = max(x1, v[i]); y0 = min(y0, v[i + 1]); y1 = max(y1, v[i + 1])
        }
        if (faces.isEmpty()) return
        x0 -= MARGIN; y0 -= MARGIN; x1 += MARGIN; y1 += MARGIN
        cell = max(CELL, max(max(x1 - x0, y1 - y0) / (MAX_SIDE - 1), kotlin.math.sqrt((x1 - x0) * (y1 - y0) / MAX_POINTS)))
        w = ceil((x1 - x0) / cell).toInt() + 1; h = ceil((y1 - y0) / cell).toInt() + 1
        // Count each column's surfaces, then place them.
        first = IntArray(w * h + 1)
        for (t in faces) samples(t) { c, _ -> first[c + 1]++ }
        for (c in 0 until w * h) first[c + 1] += first[c]
        z = FloatArray(first[w * h])
        val next = first.copyOf()
        for (t in faces) samples(t) { c, height -> z[next[c]++] = height }
    }

    /** The grid points on face [t], or within a quarter cell of it, so narrow floors are not missed. */
    private inline fun samples(t: Int, f: (Int, Float) -> Unit) {
        val a = tri[3 * t] * 3; val b = tri[3 * t + 1] * 3; val c = tri[3 * t + 2] * 3
        val ax = v[a]; val ay = v[a + 1]; val bx = v[b]; val by = v[b + 1]; val cx = v[c]; val cy = v[c + 1]
        val area = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
        if (abs(area) < 1e-6f) return
        val slack = cell * 0.25f / abs(area)
        val sa = -slack * hypot(bx - cx, by - cy); val sb = -slack * hypot(ax - cx, ay - cy)
        val sc = -slack * hypot(ax - bx, ay - by)
        val low = min(v[a + 2], min(v[b + 2], v[c + 2])); val high = max(v[a + 2], max(v[b + 2], v[c + 2]))
        val i0 = max(0, floor((min(ax, min(bx, cx)) - x0) / cell).toInt())
        val i1 = min(w - 1, ceil((max(ax, max(bx, cx)) - x0) / cell).toInt())
        val j0 = max(0, floor((min(ay, min(by, cy)) - y0) / cell).toInt())
        val j1 = min(h - 1, ceil((max(ay, max(by, cy)) - y0) / cell).toInt())
        for (j in j0..j1) for (i in i0..i1) {
            val x = x0 + i * cell; val y = y0 + j * cell
            val l = ((by - cy) * (x - cx) + (cx - bx) * (y - cy)) / area
            val m = ((cy - ay) * (x - cx) + (ax - cx) * (y - cy)) / area
            val n = 1f - l - m
            if (l >= sa && m >= sb && n >= sc)
                f(j * w + i, (l * v[a + 2] + m * v[b + 2] + n * v[c + 2]).coerceIn(low, high))
        }
    }

    /**
     * The ground to cut by with the player at [pos].  The last one is kept
     * while the player stands on it -- a jump changes nothing -- and worked
     * out afresh once they have been on another floor, or well up or down a
     * slope, for [SETTLE_MS].  Null until there is a floor to start from.
     */
    fun update(pos: FloatArray, now: Long): HaloGround? {
        if (z.isEmpty()) return null
        val old = ground
        val seed = seed(pos) ?: return old
        val (c, height) = seed
        if (old != null) {
            if (abs(old.heights[c] - height) < SAME_FLOOR && abs(old.level - height) < SAME_LEVEL) { wrongSince = 0; return old }
            if (wrongSince == 0L) wrongSince = now
            if (now - wrongSince < SETTLE_MS) return old
        }
        wrongSince = 0
        return follow(c, height).also { ground = it }
    }

    /**
     * Where to start: the floor under the player's feet.  Without one (on a
     * lift or a light bridge, which are not part of the level's geometry, or
     * in flight) the nearest floor level with them; failing that, only if
     * there is no ground yet, whatever is below.
     */
    private fun seed(pos: FloatArray): Pair<Int, Float>? {
        val pi = ((pos[0] - x0) / cell + 0.5f).toInt(); val pj = ((pos[1] - y0) / cell + 0.5f).toInt()
        fun level(c: Int): Float? {
            var best: Float? = null
            for (k in first[c] until first[c + 1])
                if (z[k] < pos[2] + STEP && z[k] > pos[2] - JUMP && (best == null || z[k] > best)) best = z[k]
            return best
        }
        for (r in 0..(NEAR / cell).toInt()) {
            var bestD = Int.MAX_VALUE; var found: Pair<Int, Float>? = null
            for (j in pj - r..pj + r) for (i in pi - r..pi + r) {
                if (max(abs(i - pi), abs(j - pj)) != r || i !in 0 until w || j !in 0 until h) continue
                val d = (i - pi) * (i - pi) + (j - pj) * (j - pj)
                if (d < bestD) level(j * w + i)?.let { bestD = d; found = (j * w + i) to it }
            }
            if (found != null) return found
        }
        if (ground != null || pi !in 0 until w || pj !in 0 until h) return null
        val c = pj * w + pi
        var below: Float? = null
        for (k in first[c] until first[c + 1])
            if (z[k] < pos[2] && (below == null || z[k] > below)) below = z[k]
        return below?.let { c to it }
    }

    /**
     * The height of whatever is straight below [pos], or null.  From the faces
     * themselves, not the grid, which only has floors one can walk on: over a
     * steep slope that had no height, or that of a floor beneath it.
     */
    fun under(pos: FloatArray): Float? {
        val x = pos[0]; val y = pos[1]
        var best: Float? = null
        for (t in 0 until tris) {
            if (up[t] <= 0 || material(t) == HaloSection.INVISIBLE) continue
            val a = tri[3 * t] * 3; val b = tri[3 * t + 1] * 3; val c = tri[3 * t + 2] * 3
            val ax = v[a]; val bx = v[b]; val cx = v[c]
            if (x < min(ax, min(bx, cx)) || x > max(ax, max(bx, cx))) continue
            val ay = v[a + 1]; val by = v[b + 1]; val cy = v[c + 1]
            if (y < min(ay, min(by, cy)) || y > max(ay, max(by, cy))) continue
            val area = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
            if (abs(area) < 1e-6f) continue
            val l = ((by - cy) * (x - cx) + (cx - bx) * (y - cy)) / area
            val m = ((cy - ay) * (x - cx) + (ax - cx) * (y - cy)) / area
            val n = 1f - l - m
            if (l < -EDGE || m < -EDGE || n < -EDGE) continue
            val z = l * v[a + 2] + m * v[b + 2] + n * v[c + 2]
            if (z < pos[2] + STEP && (best == null || z > best)) best = z
        }
        return best
    }

    /** Spread from column [start] at height [height] over floors within a step of each other, then fill the rest. */
    private fun follow(start: Int, height: Float): HaloGround {
        val out = FloatArray(w * h); val done = BooleanArray(w * h)
        val queue = IntArray(w * h); var head = 0; var tail = 0
        out[start] = height; done[start] = true; queue[tail++] = start
        while (head < tail) {
            val c = queue[head++]; val i = c % w; val j = c / w
            for (d in 0..3) for (reach in 1..2) {              // over a gap of one column too: a door sill, a seam
                val ni = i + DX[d] * reach; val nj = j + DY[d] * reach
                if (ni !in 0 until w || nj !in 0 until h) break
                val n = nj * w + ni
                if (done[n]) break
                var best = 0f; var off = STEP * max(1f, cell / CELL)
                var hit = false
                for (k in first[n] until first[n + 1]) {
                    val o = abs(z[k] - out[c])
                    if (o <= off) { off = o; best = z[k]; hit = true }
                }
                if (hit) { out[n] = best; done[n] = true; queue[tail++] = n; break }
            }
        }
        // [reached]: columns walked to; the rest copy the nearest, [far] steps away.
        head = 0
        val reached = tail
        val far = IntArray(w * h)
        while (head < tail) {
            val c = queue[head++]; val i = c % w; val j = c / w
            for (d in 0..3) {
                val ni = i + DX[d]; val nj = j + DY[d]
                if (ni !in 0 until w || nj !in 0 until h) continue
                val n = nj * w + ni
                if (!done[n]) { out[n] = out[c]; far[n] = far[c] + 1; done[n] = true; queue[tail++] = n }
            }
        }
        val beside = (BESIDE / cell).toInt()
        for (k in reached until tail) {
            val c = queue[k]
            if (far[c] > beside) out[c] = min(out[c], height)
        }
        return HaloGround(x0, y0, cell, w, h, out, rise(out, queue, reached), height)
    }

    /**
     * How much of the walls to show above each point: a storey in rooms and
     * corridors, more the wider and the higher the space is, so a canyon
     * looks like one.  Not more, or walls would hide the floor behind them
     * and the storey above would show.  [queue] has the points in the order
     * they were filled, the first [reached] of them floors.
     */
    private fun rise(ground: FloatArray, queue: IntArray, reached: Int): FloatArray {
        // The way up to a ceiling or another storey.
        val clear = FloatArray(w * h) { Float.MAX_VALUE }
        for (t in 0 until tris) {
            if (abs(up[t]) < LEVEL || material(t) == HaloSection.INVISIBLE) continue
            samples(t) { c, z -> val over = z - ground[c]; if (over > HaloGround.RISE && over < clear[c]) clear[c] = over }
        }
        // The way to the nearest edge of the floor; then the widest near each point, less with distance.
        val wide = FloatArray(w * h)
        for (k in 0 until reached) wide[queue[k]] = 1e6f
        sweep { c, n -> if (wide[n] + cell < wide[c]) wide[c] = wide[n] + cell }
        for (c in wide.indices) if (wide[c] >= 1e6f) wide[c] = 0f
        sweep { c, n -> if (wide[n] - cell * 0.5f > wide[c]) wide[c] = wide[n] - cell * 0.5f }
        val rise = FloatArray(w * h)
        for (k in 0 until reached) {
            val c = queue[k]
            rise[c] = HaloGround.RISE + min(MORE, min((clear[c] - HaloGround.RISE - 0.2f) * 0.4f, wide[c] * 0.4f)).coerceAtLeast(0f)
        }
        // The walls take it from the floor beside them.
        for (k in reached until w * h) {
            val c = queue[k]; val i = c % w; val j = c / w
            for (d in 0..3) {
                val ni = i + DX[d]; val nj = j + DY[d]
                if (ni in 0 until w && nj in 0 until h) rise[c] = max(rise[c], rise[nj * w + ni])
            }
        }
        // Without steps where a doorway meets a hall: no steeper than a gentle slope.
        sweep { c, n -> if (rise[n] + cell * 0.4f < rise[c]) rise[c] = rise[n] + cell * 0.4f }
        return rise
    }

    /** [f] on every point with each neighbour, forwards and then backwards over the grid. */
    private inline fun sweep(f: (Int, Int) -> Unit) {
        for (c in 0 until w * h) { if (c % w > 0) f(c, c - 1); if (c >= w) f(c, c - w) }
        for (c in w * h - 1 downTo 0) { if (c % w < w - 1) f(c, c + 1); if (c < w * (h - 1)) f(c, c + w) }
    }

    private companion object {
        /** Grid spacing in world units (about 3 m each), and the most points a side and in all. */
        const val CELL = 0.5f; const val MAX_SIDE = 3072; const val MAX_POINTS = 1.5e6f
        const val MARGIN = 2f
        /** Face normal z x100 from which a surface counts as floor (about 50 degrees:
         *  a little over what can be walked, but not the skirting along a wall). */
        const val WALKABLE = 64
        /** Face normal z x100, up or down, of what counts as overhead: not a canyon's own walls. */
        const val LEVEL = 50
        /** The most wall shown over [HaloGround.RISE], in the open. */
        const val MORE = 4.1f
        /** So that a point on the seam of two faces is on one of them. */
        private const val EDGE = 1e-3f
        /** Floors this close in height, from one column to the next, are connected. */
        const val STEP = 0.7f
        const val JUMP = HaloGround.JUMP
        /** How far around to look for a floor level with the player. */
        const val NEAR = 12f
        const val SAME_FLOOR = 0.8f
        /** Up or down a slope by this much, the parts out of reach are levelled with the player again. */
        const val SAME_LEVEL = 2f
        /** This close to a floor that can be walked to, its height counts (the walls around it). */
        const val BESIDE = 2f
        const val SETTLE_MS = 400L
        val DX = intArrayOf(1, -1, 0, 0); val DY = intArrayOf(0, 0, 1, -1)
    }
}
