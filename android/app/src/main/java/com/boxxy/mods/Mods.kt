package com.boxxy.mods

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import com.boxxy.NativeInterface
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
 *       ],
 *       "textures": [ … ],                    // and/or images: see [ModTexture]
 *       "sharpen": [ … ]                      // and/or the game's own, sharpened: see [ModSharpen]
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
    val textures: List<ModTexture>,
    val sharpen: List<ModSharpen>,
    val builtIn: Boolean,
    /** "16:9" if the game should be shown at 16:9 while the mod is on. */
    val aspect: String?,
) {
    val wide get() = aspect == "16:9"
}

/**
 * A larger image for one of the game's textures, which Boxxy knows by its size,
 * format and contents (Vulkan renderer):
 *
 *     { "size": [128, 32],
 *       "format": "A8Y8",                     // or AY8 (one channel), DXT1, DXT3
 *       "hash": "51e40c65da442d41",           // FNV-1a (64 bit) of its bytes in memory
 *       "image": "halo-sharp-hud/panel.png",  // next to the mod's file
 *       "parts": [[0, 0, 128, 12]] }          // optional: use only these, and
 *                                             // the game's own for the rest
 *
 * The image is an opaque grey PNG, 2 or 4 times the size; for A8Y8 the
 * brightness, and below it the opacity; for DXT1 and DXT3 the red, green, blue
 * and opacity, one below the other, and no parts.
 */
class ModTexture(
    val format: String, val width: Int, val height: Int, val hash: Long,
    val image: String, val parts: IntArray,
)

/**
 * Textures of one size and format to draw enlarged, with sharp edges, from the
 * game's own pixels: "A8Y8 32x32 b3f0…,51e4…" with a hash for each, as above.
 * The formats are AY8 and A8Y8, or for textures of any size, their rows one
 * after the other, LU_AY8, LU_A8Y8, LU_A8R8G8B8 and LU_A4R4G4B4.  "any" for the
 * hash is a texture the game adds to as it goes, such as its letters.  "marks" at the end is for
 * a meter whose blue or brightness holds the order its marks go out in.
 */
class ModSharpen(val format: Int, val width: Int, val height: Int, val hashes: List<Long>, val marks: Boolean)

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


    /** Hand the images of [mods] to the renderer; before emulation starts. */
    fun sendTextures(context: Context, mods: List<Mod>) {
        for (m in mods) {
            if (m.sharpen.isNotEmpty()) {
                val done = m.sharpen.sumOf { s ->
                    s.hashes.count { NativeInterface.sharpenTexture(s.format, s.width, s.height, it, s.marks) } }
                Log.i(TAG, "${m.id}: $done of ${m.sharpen.sumOf { it.hashes.size }} to sharpen")
            }
            if (m.textures.isEmpty()) continue
            val sent = m.textures.count { t ->
                try { sendTexture(context, m, t) } catch (e: Exception) {
                    Log.w(TAG, "${m.id}: ${t.image}: ${e.message}"); false
                }
            }
            Log.i(TAG, "${m.id}: $sent of ${m.textures.size} images")
        }
    }

    private fun sendTexture(context: Context, m: Mod, t: ModTexture): Boolean {
        val (format, channels) = when (t.format) {
            "AY8" -> 0x01 to 1          // NV097_SET_TEXTURE_FORMAT_COLOR_SZ_AY8
            "A8Y8" -> 0x1A to 2         // …_SZ_A8Y8
            "DXT1" -> 0x0C to 4         // …_L_DXT1_A1R5G5B5
            "DXT3" -> 0x0E to 4         // …_L_DXT23_A8R8G8B8
            else -> throw IllegalArgumentException("format ${t.format} is not supported")
        }
        val input = if (m.builtIn) context.assets.open("mods/${t.image}")
                    else File(context.filesDir, "mods/${t.image}").inputStream()
        val bitmap = requireNotNull(input.use { BitmapFactory.decodeStream(it) }) { "not an image" }
        val scale = bitmap.width / t.width
        val w = t.width * scale; val h = t.height * scale
        require(bitmap.width == w && bitmap.height == h * channels) { "wrong size" }
        val argb = IntArray(w * h * channels)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h * channels)
        bitmap.recycle()
        val out = ByteArray(argb.size) { argb[it / channels + (it % channels) * w * h].toByte() }
        return NativeInterface.addTexture(format, t.width, t.height, t.hash, scale, t.parts, out)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun parse(text: String, file: String, builtIn: Boolean): Mod? = try {
        val o = JSONObject(text)
        val arr = o.optJSONArray("patches") ?: JSONArray()
        val patches = (0 until arr.length()).map { i ->
            val p = arr.getJSONObject(i)
            val orig = hex(p.getString("original")); val new = hex(p.getString("patched"))
            require(orig.size == new.size && orig.isNotEmpty() && orig.size <= 4096) {
                "patch $i: original and patched must be the same length, 1 to 4096 bytes"
            }
            Patch(p.getString("address").removePrefix("0x").removePrefix("0X").toLong(16), orig, new)
        }
        val tex = o.optJSONArray("textures") ?: JSONArray()
        val textures = (0 until tex.length()).map { i ->
            val t = tex.getJSONObject(i)
            val size = t.getJSONArray("size")
            val image = t.getString("image")
            require(image.split('/').none { it.isEmpty() || it == ".." }) { "texture $i: bad image path" }
            val parts = t.optJSONArray("parts") ?: JSONArray()
            ModTexture(t.getString("format"), size.getInt(0), size.getInt(1),
                t.getString("hash").toULong(16).toLong(), image,
                IntArray(parts.length() * 4) { parts.getJSONArray(it / 4).getInt(it % 4) })
        }
        val sharp = o.optJSONArray("sharpen") ?: JSONArray()
        val sharpen = (0 until sharp.length()).map { sharpen(sharp.getString(it)) }
        require(patches.isNotEmpty() || textures.isNotEmpty() || sharpen.isNotEmpty()) { "no patches or textures" }
        val title = o.getString("title").removePrefix("0x").lowercase()
        require(title.length == 8 && title.all { it in "0123456789abcdef" }) { "title must be 8 hex digits" }
        Mod(o.getString("id"), "t$title", o.optString("game").ifBlank { title.uppercase() },
            o.getString("name"), o.optString("description"), o.optString("author"), patches, textures, sharpen, builtIn,
            o.optString("aspect").takeIf { it == "16:9" })
    } catch (e: Exception) {
        Log.w(TAG, "$file: not a valid mod: ${e.message}"); null
    }

    private fun sharpen(line: String): ModSharpen {
        val f = line.trim().split(' ')
        require(f.size == 3 || f.size == 4 && f[3] == "marks") { "sharpen: $line" }
        val format = when (f[0]) {
            "AY8" -> 0x01; "A8Y8" -> 0x1A; "LU_A8R8G8B8" -> 0x12; "LU_AY8" -> 0x1B; "LU_A8Y8" -> 0x20
            "LU_A4R4G4B4" -> 0x1D
            else -> throw IllegalArgumentException("format ${f[0]} is not supported")
        }
        val (w, h) = f[1].split('x').map { it.toInt() }
        return ModSharpen(format, w, h, if (f[2] == "any") listOf(0L) else f[2].split(',').map { it.toULong(16).toLong() }, f.size == 4)
    }

    private fun hex(s: String): ByteArray {
        val h = s.filter { !it.isWhitespace() }
        require(h.length % 2 == 0) { "odd number of hex digits" }
        return ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}
