package com.boxxy.companion.halo

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What of a section is explored and drawn: its edges and its faces, by number. */
internal class Explored(val edges: IntArray, val faces: IntArray)

/**
 * The explored rooms of a level's other sections, around the loaded one.
 *
 * Halo keeps one section of a level in RAM and swaps them in a corridor, all
 * in the same world coordinates; the map shows them as the one place they are.
 * Sections overlap, though: a corridor at a join is in both, and The Library's
 * four are mostly the same building.  So what the loaded section already shows
 * is left out here: its very faces and edges one by one, and a room as a whole
 * once the floor shown covers most of its own (built apart, its faces differ).
 * The sections last visited win among themselves the same way.
 *
 * Fixed while a section is loaded; [lists] is what to draw as it is explored.
 */
internal class HaloElsewhere(loaded: HaloSection, others: List<Pair<HaloSection, Explored>>) {
    val verts: FloatArray
    /** Corners of the edges and faces, in [verts]. */
    private val line: IntArray; private val face: IntArray
    val faceUp: IntArray
    /** The room of each, in one numbering for all sections. */
    private val lineRoom: IntArray; private val faceRoom: IntArray
    /** The loaded section's edge or face that is the same, or -1. */
    private val lineTwin: IntArray; private val faceTwin: IntArray
    /** For each room, the loaded section's faces under points across its floor (-1: none). */
    private val under: Array<IntArray>

    val faces get() = faceUp.size
    val corners get() = face

    class Lists(val lines: IntArray, val walls: IntArray, val floors: IntArray)

    init {
        val v = Floats(); val l = Ints(); val f = Ints(); val up = Ints(); val lr = Ints(); val fr = Ints()
        val lt = Ints(); val ft = Ints(); val rooms = ArrayList<IntArray>()
        val loadedLines = Lookup(loaded.edges); val loadedFaces = Lookup(loaded.tris); val loadedFloor = Lookup(loaded.tris * 4)
        for (e in 0 until loaded.edges) loadedLines.put(lineKey(loaded.verts, loaded.eidx, e), e)
        for (t in 0 until loaded.tris) {
            loadedFaces.put(faceKey(loaded.verts, loaded.tri, t), t)
            if (loaded.triUp[t] >= FLOOR && loaded.triMat[t] < HaloSection.WATER)
                points(loaded.verts, loaded.tri, t) { x, y, z -> loadedFloor.put(place(x, y, z), t) }
        }
        val lines = Lookup(1024); val faces = Lookup(1024); val floors = Lookup(1024)
        for ((sec, seen) in others) {
            val at = HashMap<Int, ArrayList<Long>>()                // points of floor, by room
            for (t in seen.faces) if (sec.triUp[t] >= FLOOR) {
                val of = at.getOrPut(roomOf(sec, sec.triCl[t])) { ArrayList() }
                points(sec.verts, sec.tri, t) { x, y, z -> of.add(place(x, y, z)) }
            }
            // Rooms another section already put here are left out whole.
            val number = HashMap<Int, Int>()
            fun room(set: Int): Int = roomOf(sec, set).let { r -> number.getOrPut(r) {
                val p = at[r]
                if (p != null && p.count { floors.near(it) >= 0 } > p.size * COVERED) GONE
                else { rooms.add(IntArray(p?.size ?: 0) { loadedFloor.near(p!![it]) }); rooms.size - 1 }
            } }
            val moved = IntArray(sec.verts.size / 3) { -1 }
            fun corner(i: Int): Int {
                if (moved[i] < 0) { moved[i] = v.size / 3; for (k in 0..2) v.add(sec.verts[3 * i + k]) }
                return moved[i]
            }
            for (t in seen.faces) {
                val key = faceKey(sec.verts, sec.tri, t)
                val r = room(sec.triCl[t])
                if (r == GONE || faces[key] >= 0) continue
                faces.put(key, 1)
                for (k in 0..2) f.add(corner(sec.tri[3 * t + k]))
                up.add(sec.triUp[t]); fr.add(r); ft.add(loadedFaces[key])
            }
            for (e in seen.edges) {
                val key = lineKey(sec.verts, sec.eidx, e)
                val a = sec.ecl[2 * e]
                val r = room(if (a >= 0) a else sec.ecl[2 * e + 1])
                if (r == GONE || lines[key] >= 0) continue
                lines.put(key, 1)
                l.add(corner(sec.eidx[2 * e])); l.add(corner(sec.eidx[2 * e + 1]))
                lr.add(r); lt.add(loadedLines[key])
            }
            for ((r, p) in at) if (number[r] != GONE) for (q in p) floors.put(q, 1)
        }
        verts = v.toArray(); line = l.toArray(); face = f.toArray(); faceUp = up.toArray()
        lineRoom = lr.toArray(); faceRoom = fr.toArray(); lineTwin = lt.toArray(); faceTwin = ft.toArray()
        under = rooms.toTypedArray()
    }

    /** What to draw beside [shown], the loaded section's own; corners count from [base]. */
    fun lists(shown: Explored, edges: Int, tris: Int, base: Int): Lists {
        val lineOn = BooleanArray(edges); for (e in shown.edges) lineOn[e] = true
        val faceOn = BooleanArray(tris); for (t in shown.faces) faceOn[t] = true
        val gone = BooleanArray(under.size) { r -> under[r].let { u ->
            u.isNotEmpty() && u.count { it >= 0 && faceOn[it] } > u.size * COVERED } }
        val l = Ints(); val w = Ints(); val f = Ints()
        for (i in lineRoom.indices) {
            if (gone[lineRoom[i]] || lineTwin[i].let { it >= 0 && lineOn[it] }) continue
            l.add(base + line[2 * i]); l.add(base + line[2 * i + 1])
        }
        for (i in faceRoom.indices) {
            if (gone[faceRoom[i]] || faceTwin[i].let { it >= 0 && faceOn[it] }) continue
            val to = if (faceUp[i] > FLOOR) f else w
            for (k in 0..2) to.add(base + face[3 * i + k])
        }
        return Lists(l.toArray(), w.toArray(), f.toArray())
    }

    /** Numbers by 64-bit key; the first put stays. */
    private class Lookup(expect: Int) {
        private var keys = LongArray(Integer.highestOneBit(max(16, expect)) * 4)
        private var values = IntArray(keys.size) { -1 }
        private var used = 0
        private fun slot(k: Long): Int {
            var h = k * -0x61c8864680b583ebL; h = h xor (h ushr 32)
            var i = h.toInt() and (keys.size - 1)
            while (values[i] >= 0 && keys[i] != k) i = (i + 1) and (keys.size - 1)
            return i
        }
        operator fun get(k: Long): Int = values[slot(k)]
        fun put(k: Long, v: Int) {
            val i = slot(k)
            if (values[i] >= 0) return
            keys[i] = k; values[i] = v
            if (++used * 2 > keys.size) {
                val ok = keys; val ov = values
                keys = LongArray(ok.size * 2); values = IntArray(ov.size * 2) { -1 }
                for (j in ok.indices) if (ov[j] >= 0) slot(ok[j]).let { keys[it] = ok[j]; values[it] = ov[j] }
            }
        }
        /** At a [place], or just above or below it. */
        fun near(k: Long): Int { for (d in NEAR) this[k + d].let { if (it >= 0) return it }; return -1 }
    }

    private companion object {
        const val GONE = -2
        const val FLOOR = 70                     // face normal z x100, as HaloCompanion's
        /** This much of a room's floor already shown: it is the same place. */
        const val COVERED = 0.6f
        val NEAR = longArrayOf(0, 1, -1)

        fun roomOf(sec: HaloSection, set: Int): Int = sec.roomSets.getOrNull(set)?.firstOrNull() ?: -1

        fun corner(v: FloatArray, i: Int): Long {
            var h = 17L
            for (k in 0..2) h = h * 1000003L + (v[3 * i + k] * 64f).roundToInt()
            h = h xor (h ushr 29); h *= -0x4b47d0c5a1b2c3d5L
            return h xor (h ushr 32)
        }
        /* Sums, so the order of the corners does not matter. */
        fun lineKey(v: FloatArray, at: IntArray, e: Int) = corner(v, at[2 * e]) + corner(v, at[2 * e + 1])
        fun faceKey(v: FloatArray, at: IntArray, t: Int) = corner(v, at[3 * t]) + corner(v, at[3 * t + 1]) + corner(v, at[3 * t + 2])

        /** A point of floor, to half a unit across and in height; the next number is half a unit higher. */
        fun place(x: Int, y: Int, z: Float): Long =
            ((x + 0x80000).toLong() shl 40) or ((y + 0x80000).toLong() shl 16) or ((z * 2f).roundToInt() + 0x8000).toLong()

        /** The points of a half-unit grid on face [t]. */
        inline fun points(v: FloatArray, tri: IntArray, t: Int, f: (Int, Int, Float) -> Unit) {
            val a = tri[3 * t] * 3; val b = tri[3 * t + 1] * 3; val c = tri[3 * t + 2] * 3
            val ax = v[a] * 2; val ay = v[a + 1] * 2; val bx = v[b] * 2; val by = v[b + 1] * 2; val cx = v[c] * 2; val cy = v[c + 1] * 2
            val area = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
            if (abs(area) < 1e-6f) return
            for (y in ceil(min(ay, min(by, cy))).toInt()..floor(max(ay, max(by, cy))).toInt())
                for (x in ceil(min(ax, min(bx, cx))).toInt()..floor(max(ax, max(bx, cx))).toInt()) {
                    val l = ((by - cy) * (x - cx) + (cx - bx) * (y - cy)) / area
                    val m = ((cy - ay) * (x - cx) + (ax - cx) * (y - cy)) / area
                    if (l >= 0 && m >= 0 && l + m <= 1) f(x, y, l * v[a + 2] + m * v[b + 2] + (1 - l - m) * v[c + 2])
                }
        }
    }
}
