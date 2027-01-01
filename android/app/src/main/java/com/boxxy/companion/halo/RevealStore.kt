package com.boxxy.companion.halo

import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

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

    /** What was explored in all of level [map]; the sections' shapes stay, they say nothing of that. */
    fun deleteLevel(map: String) { names(map).forEach { File(dir, "$it.map").delete() } }

    fun deleteAll() { dir.listFiles { f -> f.name.endsWith(".map") }?.forEach { it.delete() } }

    /** The explored sections of level [map] (as [file] names them), the last visited first. */
    fun names(map: String): List<String> =
        dir.listFiles { f -> f.name.startsWith(safe(map) + "_") && f.name.endsWith(".map") }
            ?.sortedByDescending { it.lastModified() }?.map { it.name.removeSuffix(".map") } ?: emptyList()

    /* The shapes of the sections visited: the game has only the loaded one's
     * in RAM, and the map shows the others too.  Written once each. */
    fun hasShape(key: String, sec: HaloSection): Boolean = try {
        DataInputStream(shape(safe(key)).inputStream()).use {
            it.readInt() == SHAPE && it.readInt() == sec.clusters && it.readInt() == sec.verts.size / 3 }
    } catch (e: IOException) { false }

    fun saveShape(key: String, sec: HaloSection) {
        try {
            dir.mkdirs()
            val tmp = File(dir, safe(key) + ".shape.tmp")
            tmp.outputStream().use { f ->
                DataOutputStream(f).apply { writeInt(SHAPE); writeInt(sec.clusters); writeInt(sec.verts.size / 3) }
                DataOutputStream(DeflaterOutputStream(f, Deflater(Deflater.BEST_SPEED), 1 shl 16).buffered(1 shl 16)).use { sec.write(it) }
            }
            if (!tmp.renameTo(shape(safe(key)))) Log.w(TAG, "$key: could not save the shape")
        } catch (e: IOException) {
            Log.w(TAG, "$key: could not save the shape", e)
        }
    }

    /** By a name from [names]; null if there is none. */
    fun loadShape(name: String): HaloSection? {
        val f = shape(name)
        if (!f.isFile) return null
        return try {
            f.inputStream().use { inp ->
                val head = DataInputStream(inp)
                if (head.readInt() != SHAPE) return null
                val clusters = head.readInt(); val verts = head.readInt()
                HaloSection.read(DataInputStream(InflaterInputStream(inp, Inflater(), 1 shl 16).buffered(1 shl 16)), name, clusters, verts)
            }
        } catch (e: IOException) {
            Log.w(TAG, "$name: could not read the shape", e); null
        }
    }

    private fun shape(name: String) = File(dir, "$name.shape")

    private fun file(key: String) = File(dir, safe(key) + ".map")
    fun safe(key: String) = key.replace(Regex("[^A-Za-z0-9_.-]"), "_")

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
        const val SHAPE = 0x484D5331                  // "HMS1"
        const val TAG = "halo-map"
    }
}
