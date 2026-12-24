package com.boxxy.companion.halo

import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

/**
 * What the player has explored, per section, kept between play sessions: the
 * rooms visited and the ground seen (vertices), as two bitsets in one small
 * file per "map/section" under the app's files.  One map per game install,
 * not per save slot, as a discovered map usually works.
 */
internal class RevealStore(private val dir: File) {

    fun load(key: String, clusters: Int, verts: Int): BooleanArray2? {
        val f = file(key)
        if (!f.isFile) return null
        return try {
            DataInputStream(f.inputStream().buffered()).use { inp ->
                if (inp.readInt() != MAGIC || inp.readInt() != clusters || inp.readInt() != verts) {
                    Log.w(TAG, "$key: saved map does not match this section; starting fresh")
                    return null
                }
                BooleanArray2(readBits(inp, clusters), readBits(inp, verts))
            }
        } catch (e: IOException) {
            Log.w(TAG, "$key: could not read the saved map", e); null
        }
    }

    fun save(key: String, rooms: BooleanArray, seen: BooleanArray) {
        try {
            dir.mkdirs()
            val tmp = File(dir, file(key).name + ".tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeInt(MAGIC); out.writeInt(rooms.size); out.writeInt(seen.size)
                writeBits(out, rooms); writeBits(out, seen)
            }
            if (!tmp.renameTo(file(key))) Log.w(TAG, "$key: could not save the map")
        } catch (e: IOException) {
            Log.w(TAG, "$key: could not save the map", e)
        }
    }

    fun delete(key: String) { file(key).delete() }

    fun deleteAll() { dir.listFiles()?.forEach { it.delete() } }

    private fun file(key: String) = File(dir, key.replace(Regex("[^A-Za-z0-9_.-]"), "_") + ".map")

    private fun writeBits(out: DataOutputStream, a: BooleanArray) {
        val b = ByteArray((a.size + 7) / 8)
        for (i in a.indices) if (a[i]) b[i shr 3] = (b[i shr 3].toInt() or (1 shl (i and 7))).toByte()
        out.write(b)
    }

    private fun readBits(inp: DataInputStream, n: Int): BooleanArray {
        val b = ByteArray((n + 7) / 8); inp.readFully(b)
        return BooleanArray(n) { (b[it shr 3].toInt() shr (it and 7)) and 1 != 0 }
    }

    class BooleanArray2(val rooms: BooleanArray, val seen: BooleanArray)

    private companion object {
        const val MAGIC = 0x484D5031                  // "HMP1"
        const val TAG = "halo-map"
    }
}
