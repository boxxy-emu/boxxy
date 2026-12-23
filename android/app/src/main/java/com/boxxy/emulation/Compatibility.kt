package com.boxxy.emulation

/**
 * Built-in compatibility fixes: settings particular games need, applied
 * automatically so nobody has to find them.  They are not per-game choices --
 * the player sees them listed under the game's settings, but sets nothing.
 *
 * A fix wins over the global setting for its game.  The global settings
 * (Settings > Advanced) stay as safety valves that apply to every game.
 *
 * Add a game here only on evidence: a measurement or a confirmed visible
 * fault, noted in [Fix.why] and in FINDINGS.
 */
object Compatibility {
    class Fix(val prefKey: String, val value: String, val why: String)

    /** By game key (GameSettings.keyFor: "t" + the title ID in hex). */
    private val FIXES: Map<String, List<Fix>> = run {
        /* FINDINGS AK / BB: these games switch the x87 rounding mode millions
         * of times a run; the others measured never do. */
        val x87 = Fix("x87_rounding", "true",
                      "This game changes how the Xbox's CPU rounds numbers.")
        mapOf(
            "t4d530004" to listOf(x87),   // Halo: Combat Evolved
            "t41560001" to listOf(x87),   // Tony Hawk's Pro Skater 2x
        )
    }

    /**
     * Games that draw a true 16:9 picture when the console is set to
     * widescreen (Widescreen.Support.NATIVE).  Verified ones only: a game
     * listed here that does not would be shown stretched.
     */
    private val NATIVE_WIDESCREEN = setOf(
        "t4d530064",   // Halo 2: anamorphic 16:9, measured (FINDINGS BC)
    )

    fun nativeWidescreen(gameKey: String): Boolean = gameKey in NATIVE_WIDESCREEN

    fun fixesFor(gameKey: String): List<Fix> = FIXES[gameKey].orEmpty()

    fun valueFor(gameKey: String, prefKey: String): String? =
        FIXES[gameKey]?.firstOrNull { it.prefKey == prefKey }?.value
}
