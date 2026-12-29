package com.boxxy.companion.halo

import java.nio.ByteBuffer
import kotlin.math.abs

/** A piece of machinery's own shape, about its own origin: vertices, and index lists as in [HaloMapScene]. */
class HaloShape(val verts: FloatArray, val lines: IntArray, val walls: IntArray, val floors: IntArray,
                /** The height of its main floor. */ val floor: Float)

/**
 * A part of the level that moves -- a lift, a gondola -- where it is now.
 * [at] is where in guest RAM its place is, to read it again for every drawn
 * frame: [PLACE] bytes, the scale, forward, left, up and position.
 */
class HaloMover(val shape: HaloShape, val at: Long, val place: FloatArray, /** The room it is in. */ val room: Int) {
    companion object {
        const val PLACE = 52
        /** The place at the start of [b], or null if it is not one. */
        fun place(b: ByteBuffer): FloatArray? {
            val f = FloatArray(13) { b.getFloat(4 * it) }
            if (!(f[0] > 0.01f && f[0] < 100f)) return null
            for (k in 0..2) {
                val x = f[1 + 3 * k]; val y = f[2 + 3 * k]; val z = f[3 + 3 * k]
                if (!(abs(x * x + y * y + z * z - 1f) < 0.02f)) return null      // so not NaN either
            }
            return f.takeIf { (10..12).all { abs(f[it]) < 1e5f } }
        }
    }
}
