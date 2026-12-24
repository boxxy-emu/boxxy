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
 * A mod that is switched off is checked too, and taken back out wherever
 * all its patched bytes are found: a save state made while it was on brings
 * them back.  Patches come out in reverse order, so a jump into new code goes
 * before the code it jumps to.
 *
 * Each check stops the emulated CPU between instructions for a moment (a few
 * microseconds); a mod has a handful of patches.
 */
class ModRunner(
    private val mods: List<Mod>,
    /** Asked on every check, so a mod can come and go while the game runs
     *  (a widescreen mod follows the in-game 4:3 / 16:9 switch). */
    private val wanted: (Mod) -> Boolean,
) {
    enum class State { WAITING, ACTIVE }

    @Volatile private var running = false
    private var thread: Thread? = null
    private val state = HashMap<String, State>()

    fun start() {
        if (running || mods.isEmpty()) return
        running = true
        Log.i(TAG, "mods: " + mods.joinToString {
            "${it.id} (${it.patches.size} patches, ${if (wanted(it)) "on" else "off"})" })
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
                    if (!wanted(m)) { takeOut(m); state.remove(m.id); continue }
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

    /** If all of [m]'s patched bytes are in place, put the original ones back. */
    private fun takeOut(m: Mod) {
        for (p in m.patches) {
            val r = NativeInterface.patchGuest(p.address, p.patched, p.original, true, null)
            if (r != PatchResult.READY) return               // not (all) there: nothing to take out
        }
        for (p in m.patches.asReversed()) {
            val r = NativeInterface.patchGuest(p.address, p.patched, p.original, false, null)
            if (r != PatchResult.APPLIED && r != PatchResult.ALREADY) {
                Log.w(TAG, "${m.id}: patch at 0x%x did not come out (%d)".format(p.address, r))
                return
            }
        }
        Log.i(TAG, "${m.id}: switched off, so took its ${m.patches.size} patches out")
    }

    private companion object {
        const val TAG = "boxxy-mods"
        const val PERIOD_MS = 1000L
    }
}
