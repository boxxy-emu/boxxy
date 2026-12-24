package com.boxxy.companion

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import com.boxxy.NativeInterface
import com.boxxy.companion.halo.HaloCompanion
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A game companion: a tab of its own on the lower screen, for one game, that
 * follows the game as it runs (Halo's map is the first).  It takes most of the
 * lower screen and is styled after its game.
 *
 * The emulation activity creates one for the running game (see [forGame]),
 * starts it once emulation runs and stops it when the activity goes.  A
 * companion reads the game's state itself, from guest RAM ([GuestRam]), on a
 * thread of its own.
 */
interface GameCompanion {
    /** Short name for the tab's accessibility label, e.g. "Map". */
    val tabTitle: String
    @get:DrawableRes val tabIcon: Int

    fun start()
    fun stop()

    /** The tab's content; fills the space it is given. */
    @Composable
    fun Content()

    companion object {
        /** The companion for a game, by its per-game settings key ("t" + title ID). */
        fun forGame(context: Context, gameKey: String): GameCompanion? = when (gameKey) {
            HaloCompanion.GAME_KEY -> HaloCompanion(context.applicationContext)
            else -> null
        }
    }
}

/**
 * The emulated Xbox's RAM, read directly (NativeInterface.readGuestRam): no
 * locks, so a value the guest is writing at that instant can be read half
 * done -- check what comes back.  Addresses are guest physical; [phys] turns
 * a kernel-space virtual address (0x80000000 + physical) into one.
 */
object GuestRam {
    fun read(addr: Long, len: Int): ByteBuffer? {
        if (len <= 0) return null
        val b = ByteBuffer.allocateDirect(len).order(ByteOrder.LITTLE_ENDIAN)
        return if (NativeInterface.readGuestRam(addr, b, len)) b else null
    }

    fun phys(va: Long): Long = va and 0x3FFFFFF

    fun u32(b: ByteBuffer, o: Int): Long = b.getInt(o).toLong() and 0xFFFFFFFFL
    fun u16(b: ByteBuffer, o: Int): Int = b.getShort(o).toInt() and 0xFFFF

    /** A NUL-terminated Latin-1 string from guest RAM. */
    fun cstr(addr: Long, max: Int = 128): String? {
        val b = read(addr, max) ?: return null
        val sb = StringBuilder()
        for (i in 0 until max) {
            val c = b.get(i).toInt() and 0xFF
            if (c == 0) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }
}
