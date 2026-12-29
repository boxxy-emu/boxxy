package com.boxxy.companion.halo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Process
import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import com.boxxy.R
import com.boxxy.library.XisoReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Behind Halo 2's lower screen outside a level, and in its cutscenes: the
 * Covenant ship and clouds of the game's own menu, read from the player's disc
 * and drawn once ([Halo2Art]); until then, the plain colour of that sky.  If
 * the disc has no such things, a city at night of the app's own
 * (android/tools/halo2-scene).  Finished images, only moved here, as the game may be busy with a cutscene meanwhile.
 */
@Composable
internal fun Halo2Scene(centred: Boolean, disc: String) {
    val context = LocalContext.current.applicationContext
    var art by remember { mutableStateOf(Halo2Art.ready) }
    var backup by remember { mutableStateOf(false) }
    LaunchedEffect(disc) {
        if (art == null) art = withContext(Dispatchers.IO) { Halo2Art.open(context) }
        if (art == null) art = withContext(Dispatchers.IO) { Halo2Art.make(context, disc) }
        backup = art == null
    }
    val shown by animateFloatAsState(if (art != null || backup) 1f else 0f, tween(900), label = "scene")
    /** The ship makes room for the campaign on the right. */
    val aside by animateFloatAsState(if (centred) 0f else 1f, tween(900), label = "aside")
    var ms by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        val start = withFrameMillis { it }
        while (true) withFrameMillis { if (it - start - ms >= FRAME_MS) ms = it - start }     // 30 a second is plenty
    }
    val city = if (backup) ImageBitmap.imageResource(R.drawable.halo2_scene_back) else null
    val mist = ImageBitmap.imageResource(R.drawable.halo2_scene_mist)
    Canvas(Modifier.fillMaxSize()) {
        val s = ms / 1000f
        fun wave(seconds: Float, phase: Float = 0f) = sin((s / seconds + phase) * 2 * PI.toFloat())
        /** Fills the screen, with a margin to move in; the ship drifts more, being nearer. */
        fun behind(image: ImageBitmap, alpha: Float, ship: ImageBitmap? = null) {
            val scale = max(size.width / image.width, size.height / image.height) * MARGIN
            val x = (size.width - image.width * scale) / 2; val y = (size.height - image.height * scale) / 2
            val sway = wave(97f) * -x * 0.35f
            layer(image, x + sway, y, scale, alpha = alpha)
            fun between(a: Float, b: Float) = a + (b - a) * aside
            if (ship != null) layer(ship, size.width * (between(0.02f, -0.12f) + between(0.018f, 0.01f) * wave(61f, 0.2f)) + sway,
                                    size.height * (between(0.02f, 0.16f) + 0.006f * wave(23f)),
                                    scale * between(SHIP, SHIP_ASIDE), alpha = alpha)
        }
        drawRect(PLAIN)
        city?.let { behind(it, shown) }
        art?.let { behind(it.sky, shown, it.ship) }
        // Mist in front: a low bank, and a thinner one across the ship, passing at different speeds.
        if (city == null && art == null) return@Canvas
        bank(mist, s * 9f, size.height * 0.58f, size.height * 0.42f, 0.8f * shown)
        bank(mist, s * -15f, size.height * 0.30f, size.height * 0.36f, 0.45f * shown)
    }
}

/** The game's own ship and sky ([Halo2Ship]), kept in the app's cache once drawn. */
internal class Halo2Art private constructor(val sky: ImageBitmap, val ship: ImageBitmap) {
    companion object {
        private const val TAG = "halo-map"
        /** With a number to raise when the drawing changes. */
        private const val SKY = "halo2_sky_1.webp"; private const val SHIP = "halo2_ship_1.webp"

        @Volatile var ready: Halo2Art? = null
            private set
        private var failed = false

        /** One drawn before, or null. */
        @Synchronized fun open(context: Context): Halo2Art? {
            fun image(name: String) = File(context.cacheDir, name).takeIf { it.exists() }
                ?.let { BitmapFactory.decodeFile(it.path) }?.takeIf { it.width == Halo2Ship.WIDTH }?.asImageBitmap()
            if (ready == null) ready = Halo2Art(image(SKY) ?: return null, image(SHIP) ?: return null)
            return ready
        }

        /** Draws them from the disc; null if that cannot be done, and then it is not tried again this time. */
        @Synchronized fun make(context: Context, disc: String): Halo2Art? {
            open(context)?.let { return it }
            if (failed) return null
            val before = Process.getThreadPriority(Process.myTid())
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)          // the game is starting
            try {
                val t0 = System.nanoTime()
                val layers = context.contentResolver.openFileDescriptor(Uri.parse(disc), "r")!!.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { f ->
                        val (at, size) = XisoReader.locate(f.channel, "maps/mainmenu.map") ?: throw IOException("no menu on the disc")
                        Halo2Ship(f.channel, at, size).draw()
                    }
                }
                fun image(pixels: IntArray, name: String): ImageBitmap {
                    val b = Bitmap.createBitmap(pixels, Halo2Ship.WIDTH, Halo2Ship.HEIGHT, Bitmap.Config.ARGB_8888)
                    val part = File(context.cacheDir, "$name.part")
                    part.outputStream().use { b.compress(Bitmap.CompressFormat.WEBP_LOSSY, 92, it) }
                    part.renameTo(File(context.cacheDir, name))
                    return b.asImageBitmap()
                }
                ready = Halo2Art(image(layers.sky, SKY), image(layers.ship, SHIP))
                Log.i(TAG, "scene drawn from the disc in ${(System.nanoTime() - t0) / 1_000_000} ms")
            } catch (e: Exception) {
                failed = true
                Log.w(TAG, "scene: not from the disc: $e")
            } finally {
                Process.setThreadPriority(before)
            }
            return ready
        }
    }
}

private fun DrawScope.layer(image: ImageBitmap, x: Float, y: Float, scale: Float, scaleY: Float = scale, alpha: Float = 1f) =
    withTransform({ translate(x, y); scale(scale, scaleY, Offset.Zero) }) {
        // Not drawn at whole pixels: these move by less than one a frame.
        drawImage(image, alpha = alpha, filterQuality = FilterQuality.Low)
    }

/** The mist, twice as wide as the screen and joined to itself, [moved] along (dp). */
private fun DrawScope.bank(mist: ImageBitmap, moved: Float, top: Float, height: Float, alpha: Float) {
    val wide = size.width * 2
    val x = (moved * density).mod(wide)
    for (k in 0..1) layer(mist, x - k * wide, top, wide / mist.width, height / mist.height, alpha)
}

/** About the sky's own colour. */
private val PLAIN = Color(0xFF202954)
private const val FRAME_MS = 30L
/** Drawn this much larger than the screen. */
private const val MARGIN = 1.06f
/** The ship's size to the sky's: with room to drift. */
private const val SHIP = 0.96f; private const val SHIP_ASIDE = 0.72f
