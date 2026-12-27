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
 * Loading a save state does not wait for the next check: the native side has
 * the same list ([sendMods]) and applies it before the console runs again.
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

    /** The native side's copy, which it applies as a save state is loaded:
     *  sent again whenever a mod is switched on or off. */
    private var sent: List<Boolean>? = null

    private fun sendMods() {
        val on = mods.map(wanted)
        if (on == sent) return
        val all = mods.flatMapIndexed { i, m -> m.patches.map { i to it } }
        fun join(bytes: (Patch) -> ByteArray) =
            java.io.ByteArrayOutputStream().apply { all.forEach { write(bytes(it.second)) } }.toByteArray()
        NativeInterface.setMods(
            IntArray(all.size) { all[it].first }, BooleanArray(all.size) { on[all[it].first] },
            LongArray(all.size) { all[it].second.address },
            IntArray(all.size) { all[it].second.patched.size },
            join { it.original }, join { it.patched })
        sent = on
    }

    private fun loop() {
        while (running) {
            try {
                sendMods()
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

    /** Put the original bytes back wherever [m]'s are in place.  Not always
     *  everywhere: a save state from an older version of the mod has only the
     *  patches that version had. */
    private fun takeOut(m: Mod) {
        var found = 0
        for (p in m.patches) {
            when (NativeInterface.patchGuest(p.address, p.patched, p.original, true, null)) {
                PatchResult.READY -> found++
                PatchResult.ALREADY -> {}
                else -> return                               // not this game, or not loaded
            }
        }
        if (found == 0) return
        for (p in m.patches.asReversed()) {
            val r = NativeInterface.patchGuest(p.address, p.patched, p.original, false, null)
            if (r != PatchResult.APPLIED && r != PatchResult.ALREADY) {
                Log.w(TAG, "${m.id}: patch at 0x%x did not come out (%d)".format(p.address, r))
                return
            }
        }
        Log.i(TAG, "${m.id}: switched off, so took its $found patches out")
    }

    private companion object {
        const val TAG = "boxxy-mods"
        const val PERIOD_MS = 1000L
    }
}
