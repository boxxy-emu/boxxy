package com.boxxy.mods

import android.util.Log
import com.boxxy.NativeInterface

/**
 * Applies a running game's enabled mods, and keeps them applied: a game's
 * code is in memory only once it has loaded, and loading a save state or
 * rebooting puts the original bytes back.  So every [PERIOD_MS] each mod is
 * checked: if all its original bytes are there it is applied, whole; if any
 * patch finds other bytes, the mod waits (the game is not there yet, or this
 * is another version of it).
 *
 * Each check stops the emulated CPU between instructions for a moment (a few
 * microseconds); a mod has a handful of patches.
 */
class ModRunner(private val mods: List<Mod>) {
    enum class State { WAITING, ACTIVE }

    @Volatile private var running = false
    private var thread: Thread? = null
    private val state = HashMap<String, State>()

    fun start() {
        if (running || mods.isEmpty()) return
        running = true
        Log.i(TAG, "mods on: " + mods.joinToString { "${it.id} (${it.patches.size} patches)" })
        thread = Thread({ loop() }, "boxxy-mods").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt(); thread = null
    }

    private fun loop() {
        while (running) {
            try {
                for (m in mods) {
                    val now = tick(m)
                    if (now != state[m.id]) {
                        Log.i(TAG, "${m.id}: ${now.name.lowercase()}")
                        state[m.id] = now
                    }
                }
                Thread.sleep(PERIOD_MS)
            } catch (_: InterruptedException) {
                return
            } catch (e: RuntimeException) {
                Log.w(TAG, "mod check failed", e)
            }
        }
    }

    /** Check [m]; apply it if all its original bytes are there. */
    private fun tick(m: Mod): State {
        var allApplied = true
        for (p in m.patches) {
            when (NativeInterface.patchGuest(p.address, p.original, p.patched, true, null)) {
                PatchResult.ALREADY -> {}
                PatchResult.READY -> allApplied = false
                else -> return State.WAITING
            }
        }
        if (allApplied) return State.ACTIVE
        for (p in m.patches) {
            val r = NativeInterface.patchGuest(p.address, p.original, p.patched, false, null)
            if (r != PatchResult.APPLIED && r != PatchResult.ALREADY) {
                Log.w(TAG, "${m.id}: patch at 0x%x did not apply (%d)".format(p.address, r))
                return State.WAITING
            }
        }
        Log.i(TAG, "${m.id}: applied ${m.patches.size} patches")
        return State.ACTIVE
    }

    private companion object {
        const val TAG = "boxxy-mods"
        const val PERIOD_MS = 1000L
    }
}
