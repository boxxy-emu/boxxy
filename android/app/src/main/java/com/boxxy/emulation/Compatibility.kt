package com.boxxy.emulation

import android.content.Context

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

    /** Verified on the Thor ([NATIVE_WIDESCREEN]), or on the published list
     *  by any of [names] (the game's file name, cleaned, and disc title). */
    fun nativeWidescreen(context: Context, gameKey: String, names: List<String>): Boolean =
        gameKey in NATIVE_WIDESCREEN || names.any { normalize(it) in widescreenNames(context) }

    /**
     * assets/widescreen-games.txt: the games the "Games with Alternate Display
     * Modes" table marks 16:9 (Wikipedia's list, deleted 2018; consolemods.org
     * keeps it).  It agreed with every game measured on the Thor.
     */
    @Volatile private var listed: Set<String>? = null

    private fun widescreenNames(context: Context): Set<String> = listed ?: run {
        val set = try {
            context.assets.open("widescreen-games.txt").bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                    .map { normalize(it) }.filter { it.isNotEmpty() }.toSet()
            }
        } catch (e: java.io.IOException) { emptySet() }
        set.also { listed = it }
    }

    /**
     * A name reduced to compare: "Halo: Combat Evolved [10]", the file name
     * "Halo - Combat Evolved (USA) (Rev 2)" and "HALO COMBAT EVOLVED" all give
     * "halo combat evolved".  Tags in brackets go, & is "and", apostrophes
     * vanish, other punctuation is a space, and a leading "The" is dropped.
     */
    fun normalize(name: String): String =
        name.lowercase()
            .replace(Regex("[\\[(][^\\])]*[\\])]"), " ")
            .replace("&", " and ")
            .replace(Regex("['\u2019\u2018`\u2122\u00ae\u00a9]"), "")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
            .removePrefix("the ")

    fun fixesFor(gameKey: String): List<Fix> = FIXES[gameKey].orEmpty()

    fun valueFor(gameKey: String, prefKey: String): String? =
        FIXES[gameKey]?.firstOrNull { it.prefKey == prefKey }?.value
}
