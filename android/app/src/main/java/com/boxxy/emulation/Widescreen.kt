package com.boxxy.emulation

import android.content.Context
import com.boxxy.mods.Mods

/**
 * Widescreen is one setting ("xbox_widescreen", Settings > Graphics): show
 * games at 16:9 where they can be.  Whether a game can is not something the
 * emulator can see -- Halo 2 draws 16:9 while telling the console 4:3
 * (FINDINGS BC) -- so it comes from what Boxxy knows:
 *
 * - [Support.NATIVE]: the game draws 16:9 itself when the console is set to
 *   widescreen ([Compatibility.nativeWidescreen]).  The console flag is set.
 * - [Support.MOD]: a widescreen mod makes it draw 16:9 (Halo).  The mod is
 *   applied; the console flag stays off, as the game ignores it.
 * - [Support.NONE]: neither -- shown 4:3, as anything else would stretch it.
 *
 * A per-game override (the in-game toggle, in a game not on the list) is
 * the player saying "this game does support it"; it sets the console flag
 * as asked, for games the list does not know yet.  The dashboard is
 * console-wide: it gets the setting as is.
 */
object Widescreen {
    const val KEY = "xbox_widescreen"
    /** On: only games known to support it change. */
    const val DEFAULT = true

    enum class Support { NATIVE, MOD, NONE }

    /** [names]: the game's file name and disc title, to find it on the
     *  published list (Compatibility.nativeWidescreen). */
    fun support(context: Context, gameKey: String, names: List<String> = emptyList()): Support = when {
        Mods.forGame(context, gameKey).any { it.wide } -> Support.MOD
        Compatibility.nativeWidescreen(context, gameKey, names) -> Support.NATIVE
        else -> Support.NONE
    }

    fun global(context: Context): Boolean = GameSettings.main(context).getBoolean(KEY, DEFAULT)

    /** The player's override for this game, if any. */
    fun override(context: Context, gameKey: String): Boolean? =
        GameSettings.override(context, gameKey, KEY)?.toBooleanStrictOrNull()

    /** Whether this game is shown at 16:9 (by either means). */
    fun on(context: Context, gameKey: String, names: List<String>, dashboard: Boolean = false): Boolean {
        if (dashboard) return global(context)
        override(context, gameKey)?.let { return it }
        return global(context) && support(context, gameKey, names) != Support.NONE
    }

    /** The console's widescreen flag for this launch. */
    fun consoleFlag(context: Context, gameKey: String, names: List<String>,
                    dashboard: Boolean = false): Boolean =
        on(context, gameKey, names, dashboard) &&
            (dashboard || support(context, gameKey, names) != Support.MOD)

    /** Whether this game's widescreen mods are wanted. */
    fun modOn(context: Context, gameKey: String): Boolean =
        support(context, gameKey) == Support.MOD && on(context, gameKey, emptyList())
}
