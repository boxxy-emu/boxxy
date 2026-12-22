package com.boxxy.mods

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Game mods: small patches to a game's code or data, applied to its memory
 * while it runs (a widescreen fix, say).  Nothing on the disc changes.
 *
 * A mod is a JSON file, built in (assets/mods/) or added by the player
 * (files/mods/ in the app's storage):
 *
 *     {
 *       "id": "halo-widescreen",
 *       "title": "4d530004",                  // title ID, hex
 *       "game": "Halo: Combat Evolved",       // for the Mods list
 *       "name": "Widescreen",
 *       "aspect": "16:9",                     // optional: show the game at 16:9 while on
 *       "description": "…",
 *       "author": "…",
 *       "patches": [
 *         { "address": "0x0012ab40",          // guest virtual address
 *           "original": "ab aa aa 3f",        // the bytes the game has there
 *           "patched":  "39 8e e3 3f" }       // the bytes to put there
 *       ]
 *     }
 *
 * A patch is written only where the original bytes are found, so a mod made
 * for another version of the game -- or memory that does not hold the game
 * yet -- is left alone.  A mod switched off is taken back out where its
 * patched bytes are found: save states keep the memory they were made with.
 */
class Mod(
    val id: String,
    /** The per-game settings key ("t" + title ID), as GameSettings keys games. */
    val gameKey: String,
    /** The game's name, for the Mods list (the title ID if the mod has none). */
    val game: String,
    val name: String,
    val description: String,
    val author: String,
    val patches: List<Patch>,
    val builtIn: Boolean,
    /** "16:9" if the game should be shown at 16:9 while the mod is on. */
    val aspect: String?,
) {
    val wide get() = aspect == "16:9"
}

class Patch(val address: Long, val original: ByteArray, val patched: ByteArray)

/** What NativeInterface.patchGuest returns (xemu_android.h XEMU_PATCH_*). */
object PatchResult {
    const val APPLIED = 0; const val ALREADY = 1; const val READY = 2; const val MISMATCH = 3
    const val UNMAPPED = -1; const val UNAVAILABLE = -2; const val BUSY = -3
}

object Mods {
    private const val TAG = "boxxy-mods"
    private const val PREFS = "game_mods"

    /** Every mod for [gameKey], built-in first, by name. */
    fun forGame(context: Context, gameKey: String): List<Mod> = all(context).filter { it.gameKey == gameKey }

    fun all(context: Context): List<Mod> {
        val out = ArrayList<Mod>()
        val assets = context.assets
        assets.list("mods")?.filter { it.endsWith(".json") }?.forEach { f ->
            parse(assets.open("mods/$f").bufferedReader().use { it.readText() }, f, builtIn = true)?.let { out += it }
        }
        File(context.filesDir, "mods").listFiles { f -> f.name.endsWith(".json") }?.forEach { f ->
            parse(f.readText(), f.name, builtIn = false)?.let { m ->
                if (out.none { it.id == m.id }) out += m else Log.w(TAG, "${f.name}: id ${m.id} is taken; skipped")
            }
        }
        return out.sortedWith(compareBy({ !it.builtIn }, { it.name.lowercase() }))
    }

    fun isEnabled(context: Context, mod: Mod): Boolean =
        prefs(context).getBoolean("${mod.gameKey}/${mod.id}", false)

    fun setEnabled(context: Context, mod: Mod, on: Boolean) {
        prefs(context).edit().putBoolean("${mod.gameKey}/${mod.id}", on).apply()
    }

    fun enabledFor(context: Context, gameKey: String): List<Mod> =
        forGame(context, gameKey).filter { isEnabled(context, it) }

    /** Whether any mod on for [gameKey] asks for the game to be shown at 16:9. */
    fun wantsWide(context: Context, gameKey: String): Boolean = enabledFor(context, gameKey).any { it.wide }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun parse(text: String, file: String, builtIn: Boolean): Mod? = try {
        val o = JSONObject(text)
        val arr = o.getJSONArray("patches")
        val patches = (0 until arr.length()).map { i ->
            val p = arr.getJSONObject(i)
            val orig = hex(p.getString("original")); val new = hex(p.getString("patched"))
            require(orig.size == new.size && orig.isNotEmpty() && orig.size <= 4096) {
                "patch $i: original and patched must be the same length, 1 to 4096 bytes"
            }
            Patch(p.getString("address").removePrefix("0x").removePrefix("0X").toLong(16), orig, new)
        }
        require(patches.isNotEmpty()) { "no patches" }
        val title = o.getString("title").removePrefix("0x").lowercase()
        require(title.length == 8 && title.all { it in "0123456789abcdef" }) { "title must be 8 hex digits" }
        Mod(o.getString("id"), "t$title", o.optString("game").ifBlank { title.uppercase() },
            o.getString("name"), o.optString("description"), o.optString("author"), patches, builtIn,
            o.optString("aspect").takeIf { it == "16:9" })
    } catch (e: Exception) {
        Log.w(TAG, "$file: not a valid mod: ${e.message}"); null
    }

    private fun hex(s: String): ByteArray {
        val h = s.filter { !it.isWhitespace() }
        require(h.length % 2 == 0) { "odd number of hex digits" }
        return ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}
