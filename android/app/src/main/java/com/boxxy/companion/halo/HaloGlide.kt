package com.boxxy.companion.halo

import com.boxxy.NativeInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp

/**
 * The player's place and heading for one drawn frame.  The companion's thread
 * looks ten times a second, and later when it has work to do: drawn as they
 * came, those positions made a fast vehicle's marker hop.  This reads them
 * again for every frame, and smooths out the game's own steps (30 a second).
 * GL thread only.
 */
internal class HaloGlide {
    val pos = FloatArray(3)
    /** Degrees, counter-clockwise from x. */
    var heading = 0f; private set
    /** Since the last frame, in seconds. */
    var dt = 0f; private set
    /** Still under way: draw again. */
    var moving = false; private set

    private val vel = FloatArray(3)
    private var frameAt = 0L
    private var placed = false
    private val buf = ByteBuffer.allocateDirect(0x3C).order(ByteOrder.LITTLE_ENDIAN)

    fun reset() { placed = false }

    /** Moves on to now; false with no player. */
    fun step(model: HaloMapModel): Boolean {
        val now = System.nanoTime()
        dt = ((now - frameAt) / 1e9f).let { if (it > 0.1f) 1 / 60f else it }      // the first after a rest
        frameAt = now
        val seen = model.pos ?: run { placed = false; moving = false; return false }
        var at = seen; var fwd = model.fwd
        val body = model.body
        if (body != null && NativeInterface.readGuestRam(body.addr, buf, buf.capacity())) {
            val p = FloatArray(3) { buf.getFloat(0x0C + 4 * it) }
            /* The object can be gone since: only a place near the one checked will do. */
            if ((0..2).all { abs(p[it] - seen[it]) < JUMP }) { at = p; fwd = HaloLive.heading(buf, body.vehicle) }
        }
        val to = if (fwd != null && abs(fwd[0]) + abs(fwd[1]) > 0.01f)
            (atan2(fwd[1], fwd[0]) * 180 / PI).toFloat() else heading
        if (!placed || (0..2).any { abs(at[it] - pos[it]) > JUMP }) {
            at.copyInto(pos); vel.fill(0f); heading = to; placed = true; moving = false
            return true
        }
        moving = false
        /* A critically damped spring: no overshoot, about 0.1 s behind. */
        val e = exp(-SPRING * dt)
        for (k in 0..2) {
            val x = pos[k] - at[k]
            val c = (vel[k] + SPRING * x) * dt
            pos[k] = at[k] + (x + c) * e
            vel[k] = (vel[k] - SPRING * c) * e
            if (abs(pos[k] - at[k]) > 0.005f || abs(vel[k]) > 0.05f) moving = true
            else { pos[k] = at[k]; vel[k] = 0f }
        }
        val turn = ((to - heading) % 360f + 540f) % 360f - 180f
        if (abs(turn) > 0.3f) { heading += turn * (1 - exp(-TURN * dt)); moving = true } else heading = to
        return true
    }

    private companion object {
        const val SPRING = 20f
        const val TURN = 14f
        /** Further than this in a frame is not movement (world units). */
        const val JUMP = 10f
    }
}
