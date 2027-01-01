package com.boxxy.companion

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import com.boxxy.NativeInterface
import com.boxxy.companion.halo.HaloCompanion
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The colours and lettering of a game's own screens, for the lower screen's
 * other pages (quick actions, performance) while that game runs: they read as
 * parts of the game's view rather than as an app around it.
 */
class PanelLook(val background: Color, val accent: Color, val ink: Color, val text: TextStyle, val caps: Boolean)

/**
 * A game companion: a page of its own on the lower screen, for one game, that
 * follows the game as it runs (Halo's map is the first).  It fills the lower
 * screen and is styled after its game.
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
    /** The game's own look, which the whole lower screen takes on while it runs. */
    val look: PanelLook

    fun start()
    fun stop()

    /** The game was saved as, or loaded from, save state [name]: what the companion itself
     *  knows of that moment goes with it.  Not on the UI thread. */
    fun stateSaved(name: String) {}
    fun stateLoaded(name: String) {}
    /** The last load was undone, or the undoing was. */
    fun loadUndone() {}

    /**
     * The game's view: the whole lower screen, edge to edge.  The way to the
     * other pages is drawn over its top right corner, [corner] wide, and the
     * controller hints over its last [bottom].
     */
    @Composable
    fun Content(corner: Dp, bottom: Dp)

    companion object {
        /** The companion for a game, by its per-game settings key ("t" + title ID); [disc] is its disc image's URI. */
        fun forGame(context: Context, gameKey: String, disc: String): GameCompanion? =
            HaloCompanion.forGame(context.applicationContext, gameKey, disc)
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
