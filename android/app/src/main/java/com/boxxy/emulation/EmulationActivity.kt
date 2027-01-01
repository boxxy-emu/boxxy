package com.boxxy.emulation

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.CombinedVibration
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp as composeDp
import com.boxxy.ui.theme.XemuTheme
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import android.widget.EditText
import android.util.Log
import com.boxxy.MainActivity
import com.boxxy.NativeInterface
import com.boxxy.R

/**
 * How long to wait for a second key before treating a combo-participating
 * button as a plain press.  Long enough to press both keys of a combo without
 * leaking the single-key action into the game, short enough not to feel laggy.
 */
private const val COMBO_WINDOW_MS = 120L

/**
 * How long a synthesized tap is held down.  The guest polls the XID gamepad
 * every 4 ms (bInterval = 4) but game logic samples it once per frame -- ~38 ms
 * at 26 fps and ~77 ms during a dip -- so a shorter press can fall between two
 * samples and be missed entirely.
 */
private const val TAP_HOLD_MS = 100L

/** Intent extra: load this game's quick-resume point instead of booting. */
const val EXTRA_QUICK_RESUME = "quick_resume"
/** The lower screen's Quick tab contents (see QuickAction). */
private const val PREF_QUICK_ACTIONS = "panel_quick_actions"
private const val PREF_QUICK_EXIT_ADDED = "panel_quick_exit_added"
/** main_prefs: lower screen during play -- 0 stay on, 1 dim, 2 turn off. */
const val PREF_PANEL_IDLE = "dual_screen_idle"
private const val PANEL_IDLE_MS = 15_000L
private const val EDIT_IDLE_MS = 8_000L
/** How long a tile that opens another screen shows its press first. */
private const val PULSE_NAV_MS = 120L
/** How long the lower screen offers to undo a load. */
private const val UNDO_OFFER_MS = 8_000L
/** Keys that, after a touch, only reveal the controller highlight. */
private val REVEAL_KEYS = setOf(
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
    KeyEvent.KEYCODE_ENTER)
private const val ACTION_PANEL_SLEEP = "com.boxxy.action.PANEL_SLEEP"
private const val ACTION_SAVE_TEST = "com.boxxy.action.SAVE_TEST"
private const val ACTION_DELETE_TEST = "com.boxxy.action.DELETE_TEST"
private const val ACTION_PEEK = "com.boxxy.action.PEEK"

/**
 * Intent extra: a zip of the Xbox dashboard's files (a content URI) to install
 * on the hard disk.  The machine boots the dashboard already there and the
 * files go in through its FTP server (DashboardInstaller); then it exits.
 */
const val EXTRA_INSTALL_DASHBOARD = "install_dashboard"
/**
 * Intent extra: a launch for Xbox Live setup (the dashboard, the Setup
 * Assistant) rather than a game -- online, and never a Quick Resume point.
 */
const val EXTRA_SYSTEM_LAUNCH = "system_launch"

/** Extras MainActivity uses to start a game once the old emulator is gone. */
const val EXTRA_RELAUNCH_GAME = "relaunch_game"
const val EXTRA_RELAUNCH_WAIT_PID = "relaunch_wait_pid"

/**
 * Minimum play before an automatic resume point is written.  Quitting during
 * the boot's black screen would otherwise replace a real resume point with a
 * useless one.  Halo reaches its first logo in ~3.6 s with Fast boot.
 */
private const val AUTO_SAVE_MIN_PLAY_MS = 15_000L

/** The "Preparing shaders" screen appears after this long, and only if about
 *  as much again is still to come: a short one would just flash by. */
private const val PREPARE_COVER_DELAY_MS = 700L

/** How long "Compiling shaders" stays up after the last compile. */
private const val SHADER_BADGE_HOLD_MS = 1000L

/** Benchmark auto-capture (main_prefs), off by default: a debug aid. */
const val PREF_BENCH_AUTOCAPTURE = "bench_autocapture"

/*
 * A stutter worth capturing: this many slow frames (50-399 ms) within the
 * window.  Slot 1's heavy stretch gives 2-3 per 5 s since FINDINGS BL, so the
 * bar is low on purpose; a capture must also beat the previous one this
 * session, so later, worse stutters replace milder ones.
 */
private const val BENCH_POLL_MS = 500L
private const val BENCH_WINDOW_MS = 5_000L
private const val BENCH_MIN_SLOW = 2
private const val BENCH_MAX_CAPTURES = 3
/* No watching right after start, a load, a save or a resume: those hitch
 * for reasons that are not the game's load. */
private const val BENCH_QUIET_START_MS = 30_000L
private const val BENCH_QUIET_MS = 10_000L
/* Gap between captures, so saving does not become its own stutter. */
private const val BENCH_CAPTURE_GAP_MS = 60_000L

/** Master switch for the performance overlay (main_prefs). */
const val PREF_PERF_OVERLAY = "overlay_enabled"

class EmulationActivity : AppCompatActivity(), InputManager.InputDeviceListener {

    private lateinit var surfaceView: SurfaceView
    private lateinit var gamepadView: GamepadView
    private lateinit var mapping: ControllerMapping
    private lateinit var inputManager: InputManager

    // Kept open for the lifetime of the activity so QEMU can read via /proc/self/fd/<n>
    private var isoPfd: ParcelFileDescriptor? = null

    // True after the first startEmulation() call — subsequent surface events use setSurface()
    private var emulationStarted = false
    /** This session has networking (NAT); Xbox Live status is shown then. */
    private var networkOnline = false

    // Per-game snapshot prefix derived from the ISO filename (e.g. "halo" → slots "halo_slot_1"…)
    private var gameId: String = "game"

    // Overlay visibility mode
    private enum class OverlayMode { AUTO, ALWAYS_SHOW, ALWAYS_HIDE }
    private var overlayMode = OverlayMode.AUTO

    // D-pad hat axis state (for AXIS_HAT_X / AXIS_HAT_Y)
    private var lastHatX = 0f
    private var lastHatY = 0f

    // Hotkey state
    // Buttons that appear in any combo are held "pending" (not sent to emulator) until we know
    // whether a combo completed. If the combo fires they're suppressed; if released alone they
    // tap through as a normal button press.
    private val heldGamepadKeycodes = mutableSetOf<Int>()      // all physically held gamepad keys
    private val pendingGamepadKeycodes = mutableSetOf<Int>()   // held back from emulator (in a combo)
    private val suppressedGamepadKeycodes = mutableSetOf<Int>()// consumed by a fired combo this press
    private val comboHandler = Handler(Looper.getMainLooper())
    private val comboPendingDowns = mutableMapOf<Int, Runnable>() // deferred presses, by keycode
    private val lateSentKeycodes = mutableSetOf<Int>()         // pressed after the combo window
    private var quickSaveSlot = 1                              // 1–8, cycled via hotkey
    private var userPaused = false                             // user explicitly paused in-game

    // ── Quick resume (see QuickResume.kt) ─────────────────────────────────────
    /** When play began: emulation start, or a completed resume.  Auto-save
     *  waits for AUTO_SAVE_MIN_PLAY_MS so a boot-and-quit cannot overwrite a
     *  real resume point with a black boot screen. */
    private var playingSinceMs = 0L
    private var quickResumeLoading = false
    @Volatile private var backgroundSaveInFlight = false
    /** onResume arrived during a background save; resume once it is done. */
    private var resumeWhenSaveDone = false

    // ── Dual-screen mode (see DualScreen.kt) ──────────────────────────────────
    private val panelState = BottomPanelState()
    private var bottomScreen: BottomScreenPresentation? = null
    /** The Toggle Dual Screen hotkey turned the panel off for this session. */
    private var dualScreenSuspended = false
    /** Pause state to restore when the controller goes back to the game. */
    private var pausedBeforePanel = false
    /** The current touch on the panel is what paused the game. */
    private var pausedByTap = false
    private var panelHatX = 0f
    private var panelHatY = 0f
    private val displayManager by lazy { getSystemService(DisplayManager::class.java) }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshDualScreen()
        override fun onDisplayRemoved(displayId: Int) = refreshDualScreen()
        override fun onDisplayChanged(displayId: Int) {}
    }

    // Triggers InputRecorder playback from `adb shell am broadcast` for automated
    // performance testing — see InputRecorder.kt.
    /* The adb automation receiver below is registered only on debuggable builds. */
    private val debugReceiverEnabled by lazy {
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private val playbackReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                InputRecorder.ACTION_PLAY -> {
                    val name = intent.getStringExtra(InputRecorder.EXTRA_NAME)
                    if (name.isNullOrBlank()) {
                        Log.w("xemu-inputrec", "PLAYBACK_REJECTED reason=missing_name")
                        return
                    }
                    if (!emulationStarted) {
                        Log.w("xemu-inputrec", "PLAYBACK_REJECTED reason=not_ready")
                        return
                    }
                    InputRecorder.startPlayback(filesDir, gameId, name)
                }
                InputRecorder.ACTION_STOP_PLAYBACK -> InputRecorder.cancelPlayback()
                InputRecorder.ACTION_BENCHMARK -> {
                    if (emulationStarted) {
                        /* Optional "slot" extra loads that save state first and
                         * lets it settle, so one command gives a measurement
                         * from a known, identical starting state. */
                        val slot = intent.getIntExtra(InputRecorder.EXTRA_SLOT, 0)
                        val frames =
                            intent.getIntExtra(InputRecorder.EXTRA_FRAMES, 600)
                        /* Or "state": a hidden snapshot by suffix --
                         * "bench" or "bench_auto" for "<id>_bench[_auto]". */
                        val state = intent.getStringExtra("state")
                        /* A replayed stutter must not trigger a capture of
                         * its own -- it would overwrite the one measured.
                         * Generous: 10 fps worst case, plus the load. */
                        quietBenchWatch(5_000L + frames * 100L)
                        if (state != null) {
                            Thread {
                                val err = loadMachine("${gameId}_$state")
                                Log.i("xemu-android", "benchmark: load '${gameId}_$state' -> ${err ?: "ok"}")
                                if (err == null) {
                                    Thread.sleep(1500)   /* as for a slot */
                                    NativeInterface.startBenchmark(frames)
                                }
                            }.start()
                        } else if (slot in 1..8) {
                            Thread {
                                if (loadStateSlot(slot)) {
                                    Thread.sleep(1500)   /* let the guest settle */
                                    NativeInterface.startBenchmark(frames)
                                }
                            }.start()
                        } else {
                            NativeInterface.startBenchmark(frames)
                        }
                    }
                }
                /* Force the lower panel's idle state, for measuring it:
                 * mode 0 awake, 1 dim, 2 blank.  The idle timer is stopped
                 * so the forced state holds until a touch. */
                ACTION_PANEL_SLEEP -> {
                    panelHandler.removeCallbacks(panelIdleRunnable)
                    setPanelSleep(BottomPanelState.Sleep.values()[
                        intent.getIntExtra("mode", 0).coerceIn(0, 2)])
                }
                /* Debug: read guest physical memory.  "addr" (hex) and
                 * "len"; with "path", the bytes go to that file under
                 * files/; otherwise "count" samples, "period" ms apart, are
                 * logged as hex under xemu-peek (to watch a game's tables). */
                ACTION_PEEK -> {
                    val addr = intent.getStringExtra("addr")?.removePrefix("0x")
                        ?.toLongOrNull(16)
                    val len = intent.getIntExtra("len", 64)
                    val path = intent.getStringExtra("path")
                    val count = intent.getIntExtra("count", 1)
                    val period = intent.getIntExtra("period", 100).toLong()
                    if (emulationStarted && addr != null) Thread {
                        val t0 = android.os.SystemClock.elapsedRealtime()
                        if (path != null) {
                            val f = java.io.File(filesDir, path)
                            if (f.canonicalPath.startsWith(filesDir.canonicalPath + "/")) {
                                NativeInterface.debugReadPhys(addr, len)?.let { f.writeBytes(it) }
                                Log.i("xemu-peek", "wrote $len bytes at 0x${addr.toString(16)} to $path")
                            }
                        } else repeat(count) { i ->
                            val b = NativeInterface.debugReadPhys(addr, len) ?: return@Thread
                            val t = android.os.SystemClock.elapsedRealtime() - t0
                            Log.i("xemu-peek", "$i t=$t " +
                                  b.joinToString("") { "%02x".format(it) })
                            Thread.sleep(period)
                        }
                    }.start()
                }
                /* Debug: save or delete a scratch snapshot, for timing
                 * saves.  Only "test_" names, so a slot can never be hit. */
                ACTION_SAVE_TEST, ACTION_DELETE_TEST -> {
                    val name = intent.getStringExtra("name")
                    /* Deleting may also take a benchmark capture. */
                    val allowed = name != null && (name.startsWith("test_") ||
                        (intent.action == ACTION_DELETE_TEST &&
                         (name.endsWith("_bench") || name.endsWith("_bench_auto"))))
                    if (emulationStarted && allowed) {
                        val save = intent.action == ACTION_SAVE_TEST
                        Thread {
                            val t0 = android.os.SystemClock.elapsedRealtime()
                            val err = if (save) saveMachine(name!!)
                                      else NativeInterface.deleteState(name!!)
                            Log.i("xemu-android", "${if (save) "savestate" else "deletestate"}: " +
                                  "'$name' -> ${err ?: "ok"} in " +
                                  "${android.os.SystemClock.elapsedRealtime() - t0} ms")
                        }.start()
                    }
                }
                InputRecorder.ACTION_LOAD_STATE -> {
                    if (emulationStarted) {
                        val slot = intent.getIntExtra(InputRecorder.EXTRA_SLOT, 1)
                        /* Optional "name": load any snapshot by name, e.g. the
                         * hidden quick-resume point (diagnostics). */
                        val named = intent.getStringExtra("name")
                        /* As runStateOp does: the load's own hitch must not
                         * be taken for a stutter and captured. */
                        quietBenchWatch(BENCH_QUIET_MS)
                        Thread {
                            if (named != null) {
                                /* "undo" goes back; "keep" loads as the menus do. */
                                val err = if (named == "undo") undoMachine()
                                          else if (intent.getBooleanExtra("keep", false)) loadKeepingPlace(named)
                                          else loadMachine(named)
                                runOnUiThread { refreshUndo() }
                                Log.i("xemu-android", "loadstate: '$named' -> ${err ?: "ok"}")
                            } else {
                                loadStateSlot(slot)
                            }
                            runOnUiThread { quietBenchWatch(BENCH_QUIET_MS) }
                        }.start()
                    }
                }
            }
        }
    }

    // Performance overlay
    private lateinit var overlayContainer: LinearLayout
    private lateinit var overlayRow: LinearLayout
    private lateinit var fpsLine: TextView
    private lateinit var frametimeLine: TextView
    private lateinit var frameTimeGraph: FrameTimeBarView
    private lateinit var pgraphLine: TextView
    private lateinit var memoryLine: TextView
    private lateinit var shadersLine: TextView
    private lateinit var shaderBadge: TextView
    private lateinit var cpuLine: TextView
    private lateinit var gpuLine: TextView
    private val usageSampler = UsageSampler()
    private val fpsHandler = Handler(Looper.getMainLooper())
    private var lastFrameCount = 0
    private var lastFpsTime = 0L
    /* Polled faster than the overlay: a compile burst is often under a
     * second, and the label should appear while it is happening. */
    private val shaderBadgeRunnable = object : Runnable {
        override fun run() {
            val ms = NativeInterface.getMsSinceShaderCompile()
            val show = ms in 0 until SHADER_BADGE_HOLD_MS
            val v = if (show) View.VISIBLE else View.GONE
            if (shaderBadge.visibility != v) shaderBadge.visibility = v
            fpsHandler.postDelayed(this, 100)
        }
    }

    // ── Preparing shaders ─────────────────────────────────────────────────────

    /** Covers the screen while the console waits for its shaders. */
    private var prepareCover: View? = null
    private val prepareProgress = mutableFloatStateOf(0f)

    /** Follows the preparation until the console starts.  Usually there is
     *  nothing to do and it starts before the cover would appear. */
    private val prepareRunnable = object : Runnable {
        private var since = 0L
        override fun run() {
            val p = NativeInterface.getShaderPrepareProgress()
            if (p < 0) {
                prepareCover?.let { root.removeView(it) }
                prepareCover = null
                playingSinceMs = System.currentTimeMillis()
                return
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (p > 0 && since == 0L) since = now
            prepareProgress.floatValue = p / 1000f
            val left = if (p > 0) (now - since) * (1000 - p) / p else 0
            if (prepareCover == null && since != 0L &&
                now - since >= PREPARE_COVER_DELAY_MS && left >= PREPARE_COVER_DELAY_MS) {
                showPrepareCover()
            }
            root.postDelayed(this, 50)
        }
    }

    private fun showPrepareCover() {
        val cover = FrameLayout(this).apply {
            isClickable = true
            setBackgroundColor(Color.BLACK)
        }
        cover.addView(ComposeView(this).apply {
            setContent {
                XemuTheme {
                    PreparingShaders(prepareProgress.floatValue) { NativeInterface.skipShaderPrepare() }
                }
            }
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))
        root.addView(cover, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        prepareCover = cover
    }

    /** Messages sit at the top right, under the MENU pill or the overlay when one is there. */
    private fun placeMessage() {
        val overlay = overlayContainer.visibility == View.VISIBLE &&
            mainPrefs.getString("overlay_position", "TOP_LEFT") == "TOP_RIGHT"
        val top = when {
            menuBtn.visibility == View.VISIBLE -> 64.dp
            overlay -> maxOf(16.dp, overlayContainer.height + 8.dp)
            else -> 16.dp
        }
        val lp = messageView.layoutParams as FrameLayout.LayoutParams
        if (lp.topMargin != top) { lp.topMargin = top; messageView.layoutParams = lp }
    }

    private fun placeShaderBadge() {
        val topLeft = (mainPrefs.getString("overlay_position", "TOP_LEFT") ?: "TOP_LEFT") == "TOP_LEFT"
        val shared = topLeft && overlayContainer.visibility == View.VISIBLE
        /* Beside the overlay, in the same edge margin; under it if it is long. */
        val beside = shared && overlayContainer.width < root.width / 2
        val lp = shaderBadge.layoutParams as FrameLayout.LayoutParams
        val top = if (shared && !beside) overlayContainer.height + 4.dp else 0
        val left = if (beside) 16.dp + overlayContainer.width + 8.dp else 16.dp
        if (lp.topMargin != top || lp.leftMargin != left) {
            lp.topMargin = top
            lp.leftMargin = left
            shaderBadge.layoutParams = lp
        }
    }

    /*
     * Benchmark capture.  Two hidden snapshots per game, outside the eight
     * slots: "<id>_bench" from the hotkey or Quick tab, and "<id>_bench_auto"
     * written when a stutter is detected.  The auto capture never touches
     * the manual one.
     */
    private var benchQuietUntil = 0L
    private var benchBestSlow = 0
    private var benchCaptures = 0
    private var benchLastLogged = -1
    private val benchSamples = ArrayDeque<Pair<Long, Int>>()

    private fun benchSnapshotName(auto: Boolean) =
        "${gameId}_bench" + if (auto) "_auto" else ""

    private fun quietBenchWatch(ms: Long) {
        benchQuietUntil = maxOf(benchQuietUntil, android.os.SystemClock.elapsedRealtime() + ms)
        benchSamples.clear()
    }

    private val benchWatchRunnable = object : Runnable {
        override fun run() {
            benchWatchTick()
            if (benchCaptures < BENCH_MAX_CAPTURES) {
                fpsHandler.postDelayed(this, BENCH_POLL_MS)
            }
        }
    }

    private fun benchWatchTick() {
        val now = android.os.SystemClock.elapsedRealtime()
        val count = NativeInterface.getSlowFrameCount()
        /* A shader compile is a hitch of its own, not the scene's load. */
        val compiling = NativeInterface.getMsSinceShaderCompile() in 0 until 2000
        if (!emulationStarted || quickResumeLoading || userPaused ||
            stateOpInFlight || now < benchQuietUntil || compiling) {
            benchSamples.clear()
            return
        }
        benchSamples.addLast(now to count)
        while (benchSamples.first().first < now - BENCH_WINDOW_MS) {
            benchSamples.removeFirst()
        }
        val slow = count - benchSamples.first().second
        val need = maxOf(BENCH_MIN_SLOW, benchBestSlow + 1)
        if (slow > 0 && count != benchLastLogged) {
            benchLastLogged = count
            Log.i("xemu-android", "bench watch: $slow slow frames in window, need $need")
        }
        if (slow < need) return

        benchBestSlow = slow
        benchCaptures++
        val name = benchSnapshotName(auto = true)
        Log.i("xemu-android", "bench capture: $slow slow frames in " +
              "${BENCH_WINDOW_MS / 1000} s -> '$name' (#$benchCaptures)")
        runStateOp("Stutter detected \u2014 saving benchmark moment\u2026",
                   "Benchmark moment saved") {
            saveMachine(name)
        }
        quietBenchWatch(BENCH_CAPTURE_GAP_MS)
    }

    private fun executeBenchSave() {
        runStateOp("Saving benchmark moment\u2026", "Benchmark moment saved") {
            saveMachine(benchSnapshotName(auto = false))
        }
    }

    private val fpsRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val count = NativeInterface.getRenderedFrameCount()
            val elapsed = now - lastFpsTime
            /* A blanked panel is not fed: nothing to draw, nothing redrawn. */
            val panel = bottomScreen != null &&
                        panelState.sleep.value != BottomPanelState.Sleep.BLANK
            fun shown(v: View) = v.visibility == View.VISIBLE

            /*
             * Each figure is read ONCE per tick and shared by the top overlay
             * and the lower screen's Performance tab: the worst-frame reading
             * resets when read, and the usage sampler measures the window
             * between calls, so a second read would see ~0.
             */
            val fps = if (lastFpsTime != 0L && elapsed > 0)
                (count - lastFrameCount) * 1000f / elapsed else null
            val worstMs = if (shown(frametimeLine) || panel)
                NativeInterface.getWorstFrameTimeMs() else null
            val history = if (shown(frameTimeGraph) || panel)
                NativeInterface.getFrameTimeHistory() else null
            val syncMs = if (shown(pgraphLine) || panel)
                NativeInterface.getPgraphSyncWaitMs() else null
            val ramMb = if (shown(memoryLine) || panel)
                (java.io.File("/proc/self/status").readLines()
                    .firstOrNull { it.startsWith("VmRSS:") }
                    ?.filter { it.isDigit() }
                    ?.toLongOrNull() ?: 0L) / 1024 else null
            val shaders = if (shown(shadersLine) || panel)
                NativeInterface.getCompiledShaderCount() else null
            val wantUsage = shown(cpuLine) || panel
            val t = if (wantUsage) usageSampler.sampleThreads() else null
            val g = if (wantUsage) usageSampler.sampleGpu() else null

            if (shown(fpsLine) && fps != null) fpsLine.text = "FPS: %.1f".format(fps)
            if (shown(frametimeLine)) frametimeLine.text = "Frame: ${worstMs} ms worst"
            if (shown(frameTimeGraph) && history != null) {
                frameTimeGraph.samples = history
                frameTimeGraph.invalidate()
            }
            if (shown(pgraphLine)) pgraphLine.text = "GPU wait: ${syncMs} ms"
            if (shown(memoryLine)) memoryLine.text = "RAM: ${ramMb} MB"
            if (shown(shadersLine)) shadersLine.text = "Shaders: $shaders"
            if (shown(cpuLine)) {
                cpuLine.text = "CPU: x86 ${t?.vcpuPct?.let { "$it%" } ?: "--"}" +
                               " · NV2A ${t?.nv2aPct?.let { "$it%" } ?: "--"}"
                gpuLine.text = if (g == null) "GPU: n/a"
                               else "GPU: ${g.busyPct}%" + (g.mhz?.let { " @ $it MHz" } ?: "")
            }
            if (panel && fps != null) {
                panelState.stats.value = buildString {
                    append("%.1f fps".format(fps))
                    t?.vcpuPct?.let { append("  ·  x86 $it%") }
                    t?.nv2aPct?.let { append("  ·  NV2A $it%") }
                    g?.let { append("  ·  GPU ${it.busyPct}%") }
                }
                panelState.perf.value = PerfSnapshot(
                    fps = fps, worstMs = worstMs, history = history ?: IntArray(0),
                    gpuWaitMs = syncMs, ramMb = ramMb, shaders = shaders,
                    vcpuPct = t?.vcpuPct, nv2aPct = t?.nv2aPct,
                    gpuBusyPct = g?.busyPct, gpuMhz = g?.mhz,
                )
            }
            /* Xbox Live status, for the lower screen (read off the NAT). */
            if (networkOnline && emulationStarted) {
                panelState.xboxLive.value = NativeInterface.getXboxLiveStatus()
            }
            lastFrameCount = count
            lastFpsTime = now
            fpsHandler.postDelayed(this, 1000)
        }
    }

    /**
     * Canvas-based rolling frame time bar graph.
     * Bars are color-coded: green ≤ 16 ms, yellow ≤ 33 ms, red > 33 ms.
     * A dashed line marks the 33 ms / 30 fps target.
     * Y-axis scale: 0–100 ms (bars are clamped to 100 ms).
     */
    /**
     * Rolling frame-time plot.
     *
     * Samples are intervals between NEW GUEST FRAMES, not between buffer
     * swaps.  The render loop presents even when the guest has not finished a
     * frame, so swap intervals are pinned to the display cadence and never
     * rose above ~31 ms even at 20 fps; guest-frame intervals show the real
     * cost and track the fps readout beside them.
     */
    private inner class FrameTimeBarView(context: Context) : View(context) {
        var samples: IntArray = IntArray(0)

        private val maxMs = 100f
        private val path = Path()
        private val fillPath = Path()

        /*
         * These four colours are deliberately NOT themed.
         *
         * They carry meaning rather than brand: blue is a frame inside budget,
         * red is one that missed, yellow dashed is the 33.3 ms line itself.
         * Repainting a diagnostic in the app's green would destroy the
         * good/bad distinction that makes the graph readable at a glance, and
         * green reading as "over budget" would be actively misleading.
         * Semantic colour is separate from accent colour.
         */
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(235, 120, 220, 255)
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(48, 120, 220, 255)
        }
        private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(150, 255, 220, 0)
            strokeWidth = 1.5f
            pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
        }
        private val overPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(235, 255, 110, 110)
        }

        private fun yFor(ms: Int): Float =
            height - (ms.coerceIn(0, maxMs.toInt()) / maxMs * height)

        override fun onDraw(canvas: Canvas) {
            val n = samples.size
            if (n < 2) return
            // Each sample occupies a slot and is held flat across it: a frame
            // has a duration, so a step is the honest shape.  Interpolating
            // between samples would draw times that never occurred.
            val dx = width.toFloat() / n

            // Filled area under the staircase.
            fillPath.reset()
            fillPath.moveTo(0f, height.toFloat())
            for (i in 0 until n) {
                val y = yFor(samples[i])
                fillPath.lineTo(i * dx, y)
                fillPath.lineTo((i + 1) * dx, y)
            }
            fillPath.lineTo(width.toFloat(), height.toFloat())
            fillPath.close()
            canvas.drawPath(fillPath, fillPaint)

            // The 33.3 ms budget.
            val targetY = yFor(33)
            canvas.drawLine(0f, targetY, width.toFloat(), targetY, targetPaint)

            /*
             * Draw per segment rather than per run.  Two things were wrong
             * with run-splitting: the riser into a run was drawn in the
             * PREVIOUS run's colour, so the rising edge into a late frame
             * looked on-budget; and with a plain `ms > 33` test a steady
             * 33.3 ms frame rounds to 33 or 34 alternately and the trace
             * flickered red/blue while nothing was actually wrong.
             *
             * Hysteresis fixes the second: a frame only turns red above
             * 36 ms (~8% late) and only returns to blue at or below 33 ms,
             * so the boundary cannot oscillate.  The riser always takes the
             * colour of the sample it is arriving at.
             */
            var late = false
            for (k in 0 until n) {
                val ms = samples[k]
                late = if (late) ms > 33 else ms > 36
                val paint = if (late) overPaint else linePaint
                val y = yFor(ms)

                if (k > 0) {
                    // Riser into this sample, in THIS sample's colour.
                    canvas.drawLine(k * dx, yFor(samples[k - 1]), k * dx, y, paint)
                }
                canvas.drawLine(k * dx, y, (k + 1) * dx, y, paint)
            }
        }
    }

    // Rumble
    private val vibrator: Vibrator by lazy {
        (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    }
    private val rumbleHandler = Handler(Looper.getMainLooper())
    private val rumbleRunnable = object : Runnable {
        override fun run() {
            val vals = NativeInterface.getRumble()
            val l = vals[0]  // left/heavy motor, 0–65535
            val r = vals[1]  // right/light motor, 0–65535

            if (l == 0 && r == 0) {
                vibrator.cancel()
                cancelControllerRumble()
            } else {
                // ── Device vibrator ───────────────────────────────────────────
                // Blend both motors: left (heavy) weighted 60%, right (light) 40%.
                // When right motor strongly dominates, approximate its high-frequency
                // character with a rapid on/off waveform instead of a solid pulse.
                run {
                    val effect = if (r > l * 3 / 2) {
                        val amp = (r * 255 / 65535).coerceIn(1, 255)
                        VibrationEffect.createWaveform(
                            longArrayOf(0, 20, 10, 20, 10, 20, 10, 20, 10, 20, 10),
                            intArrayOf(0, amp, 0, amp, 0, amp, 0, amp, 0, amp, 0),
                            -1
                        )
                    } else {
                        val blended = ((l * 0.6f + r * 0.4f) * 255f / 65535f).toInt().coerceIn(1, 255)
                        VibrationEffect.createOneShot(150, blended)
                    }
                    vibrator.vibrate(effect)
                }
                // ── Physical controller ───────────────────────────────────────
                // Drive each motor independently on the controller itself.
                vibrateController(l, r)
            }
            rumbleHandler.postDelayed(this, 100)
        }
    }

    private val prefs get() = getSharedPreferences("emulation_prefs", Context.MODE_PRIVATE)
    private val mainPrefs get() = getSharedPreferences("main_prefs", Context.MODE_PRIVATE)

    /** This game's key for per-game settings (A4): reads the disc's title
     *  ID once, on first use. */
    private val gameSettingsKey: String by lazy {
        val iso = intent.getStringExtra("iso") ?: ""
        if (iso.isEmpty()) "g_dashboard" else GameSettings.keyFor(this, iso)
    }
    /** The running game's lower-screen companion (Halo's map), if it has one. */
    private val companion: com.boxxy.companion.GameCompanion? by lazy {
        com.boxxy.companion.GameCompanion.forGame(this, gameSettingsKey, intent.getStringExtra("iso") ?: "")
    }

    private fun gameInt(key: String, default: Int) =
        GameSettings.effectiveInt(this, gameSettingsKey, key, default)
    private fun gameBool(key: String, default: Boolean) =
        GameSettings.effectiveBoolean(this, gameSettingsKey, key, default)

    // dp → px helper
    private val Int.dp get() = (this * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge-to-edge: let content draw behind system bars (immersive mode hides them anyway)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        DisplayRate.apply(window, display)

        mapping = ControllerMapping(this)
        inputManager = getSystemService(Context.INPUT_SERVICE) as InputManager
        overlayMode = OverlayMode.valueOf(
            mainPrefs.getString("overlay_mode", OverlayMode.AUTO.name) ?: OverlayMode.AUTO.name
        )

        root = FrameLayout(this)
        setContentView(root)

        // ── Rendering surface (full screen, behind everything) ────────────────
        surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // ── Virtual gamepad overlay ───────────────────────────────────────────
        gamepadView = GamepadView(this)
        root.addView(gamepadView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // ── Performance overlay (configurable corner + metrics) ───────────────
        /*
         * One slim line, flush with the top or bottom edge.  Xbox games keep
         * their HUD inside a TV-safe margin (Halo's starts 82 px down at
         * 1080p), so that edge is the one place clear of it in any game.
         */
        fun overlayLine() = TextView(this).apply {
            textSize = 11f
            maxLines = 1
            includeFontPadding = false
            setPadding(6.dp, 0, 6.dp, 0)
            setTextColor(Color.WHITE)
            visibility = View.GONE
        }
        fpsLine       = overlayLine()
        frametimeLine = overlayLine()
        pgraphLine    = overlayLine()
        memoryLine    = overlayLine()
        shadersLine   = overlayLine()
        cpuLine       = overlayLine()
        gpuLine       = overlayLine()
        frameTimeGraph = FrameTimeBarView(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(200.dp, 40.dp)
        }
        overlayRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(fpsLine)
            addView(cpuLine)
            addView(gpuLine)
            addView(frametimeLine)
            addView(pgraphLine)
            addView(memoryLine)
            addView(shadersLine)
        }
        overlayContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            /* Deliberately NOT themed.  The debug readout is an instrument,
             * not part of the app's look -- plain dark panel, high-contrast
             * text, and the graph's blue/red/yellow carrying meaning rather
             * than brand.  Utilitarian on purpose. */
            background = rectDrawable(Color.argb(160, 20, 20, 20))
            setPadding(4.dp, 3.dp, 4.dp, 3.dp)
            /* A vertical layout's default is match-parent, which would clip
             * the line to the graph's width. */
            addView(overlayRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(frameTimeGraph)
        }
        root.addView(overlayContainer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ))

        // ── "Compiling shaders" label (top-left) ──────────────────────────────
        /* Shown while the renderer is compiling, so a stutter can be told
         * apart from a slow scene at a glance.  In the edge margin, like the
         * overlay.  Same scrim as the MENU pill, square rather than a pill.  Always on: it only appears when a
         * compile has just happened, which a warm cache makes rare. */
        shaderBadge = TextView(this).apply {
            text = "Compiling shaders\u2026"
            textSize = 11f
            includeFontPadding = false
            setTextColor(Color.WHITE)
            background = rectDrawable(overlayScrimColor())
            setPadding(10.dp, 3.dp, 10.dp, 3.dp)
            visibility = View.GONE
        }
        root.addView(shaderBadge, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        ).apply { leftMargin = 16.dp })
        /* Beside the perf overlay when that is in the same corner. */
        overlayContainer.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.post { placeShaderBadge(); placeMessage() }   /* not mid-layout */
        }

        // ── Menu button pill (top-right corner) ───────────────────────────────
        /* Only without the lower screen, which has the menu itself
         * (updateMenuButton).  Drawn in the edge margin, clear of game HUDs;
         * the inset keeps a finger-sized touch area around it. */
        menuBtn = TextView(this).apply {
            text = "MENU"
            textSize = 11f
            includeFontPadding = false
            setTextColor(Color.WHITE)
            background = InsetDrawable(pillDrawable(overlayScrimColor()), 16.dp, 2.dp, 0, 24.dp)
            setPadding(28.dp, 5.dp, 12.dp, 27.dp)
            isClickable = true
            /* Not focusable: the controller drives the game, not this view.
             * Focusable, it took focus whenever the window left touch mode
             * (any controller input) and Android drew its default focus
             * highlight -- a grey rectangle -- behind the pill.  The menu
             * hotkey and a tap still open it. */
            isFocusable = false
            setOnClickListener { showMenuPopup(this) }
        }
        controllerPill = TextView(this).apply {
            text = "Paused \u00b7 controller on the lower screen"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = pillDrawable(overlayScrimColor())
            setPadding(14.dp, 6.dp, 14.dp, 6.dp)
            visibility = View.GONE
        }
        root.addView(controllerPill, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = 16.dp })
        root.addView(menuBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { rightMargin = 16.dp })

        /*
         * Back with nothing open asks before leaving.  Without this the
         * default finish()ed the activity mid-game: no confirmation, no
         * flush-and-exit (exitToLibrary), and the emulation process left
         * running with no window -- where QEMU cannot start another game.
         * Registered first so the overlay callback, added after, wins while
         * an overlay is open.
         */
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isExiting) {
                    // already leaving
                } else if (bottomScreen != null) {
                    openPanelScreen(BottomPanelState.Screen.CONFIRM_EXIT)
                } else {
                    confirmExit()
                }
            }
        })
        onBackPressedDispatcher.addCallback(this, overlayBackCallback)

        // ── Transient message surface (replaces Toast) ────────────────────────
        /*
         * Its own small ComposeView at the top right rather than an entry in
         * showOverlay(): those cover the screen to catch outside taps, which a
         * message must not do — the game has to stay playable while one is up.
         * Kept GONE when idle so it cannot intercept a touch even by accident.
         */
        messageView = ComposeView(this).apply {
            visibility = View.GONE
            setContent {
                XemuTheme {
                    GameMessage(
                        text = messageText.value,
                        visible = messageVisible.value,
                        isError = messageIsError.value,
                    )
                }
            }
        }
        root.addView(messageView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply { topMargin = 64.dp; rightMargin = 16.dp })     // see placeMessage

        // ── SurfaceView callback — starts emulation once surface is ready ─────
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (!emulationStarted) {
                    startEmulation(holder)
                    applyGraphicsSettings()
                    applyAudioSettings()
                    emulationStarted = true
                    intent.getStringExtra(EXTRA_INSTALL_DASHBOARD)?.let { startDashboardInstall(it) }
                } else {
                    // Surface recreated after going to background or rotating — hand the
                    // new ANativeWindow to the native layer without restarting emulation.
                    NativeInterface.setSurface(holder.surface)
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // Block until the render thread has released the EGL context so Android
                // can safely destroy the underlying ANativeWindow.
                NativeInterface.setSurface(null)
            }
        })

        applyOverlaySettings()
        updateOverlayVisibility()
    }

    override fun onResume() {
        super.onResume()
        /* A background save holds the QEMU main loop; resuming now would
         * block this thread on it.  Resume when the save finishes instead. */
        if (backgroundSaveInFlight) {
            resumeWhenSaveDone = true
        } else if (!userPaused) {
            NativeInterface.resumeEmulation()
        }
        inputManager.registerInputDeviceListener(this, null)
        lastFpsTime = 0L
        usageSampler.reset()
        fpsHandler.post(fpsRunnable)
        fpsHandler.post(shaderBadgeRunnable)
        rumbleHandler.post(rumbleRunnable)
        /* Coming back from the background hitches; so does starting. */
        quietBenchWatch(if (emulationStarted) BENCH_QUIET_MS else BENCH_QUIET_START_MS)
        if (mainPrefs.getBoolean(PREF_BENCH_AUTOCAPTURE, false)) {
            fpsHandler.post(benchWatchRunnable)
        }
        // Exported (not RECEIVER_NOT_EXPORTED) so `adb shell am broadcast` (uid=shell)
        // can reach it — shell is NOT exempt from the exported-receiver check on this
        // Android version, confirmed via BroadcastQueue "Exported Denial" in logcat.
        // Exported also means any installed app could send these (load a slot, replay
        // input, save or delete test snapshots), so it exists only on debuggable builds:
        // local test builds keep the adb automation, published releases don't have it.
        if (debugReceiverEnabled) ContextCompat.registerReceiver(
            this, playbackReceiver,
            IntentFilter().apply {
                addAction(InputRecorder.ACTION_PLAY)
                addAction(InputRecorder.ACTION_STOP_PLAYBACK)
                addAction(InputRecorder.ACTION_BENCHMARK)
                addAction(InputRecorder.ACTION_LOAD_STATE)
                addAction(ACTION_PANEL_SLEEP)
                addAction(ACTION_SAVE_TEST)
                addAction(ACTION_DELETE_TEST)
                addAction(ACTION_PEEK)
            },
            ContextCompat.RECEIVER_EXPORTED
        )
        // Re-read overlay mode from main_prefs in case it changed in Settings
        overlayMode = OverlayMode.valueOf(
            mainPrefs.getString("overlay_mode", OverlayMode.AUTO.name) ?: OverlayMode.AUTO.name
        )
        mapping.reloadHotkeys()
        applyOverlaySettings()
        applyGraphicsSettings()
        applyAudioSettings()
        updateOverlayVisibility()
        displayManager.registerDisplayListener(displayListener, null)
        refreshDualScreen()
    }

    override fun onPause() {
        super.onPause()
        fpsHandler.removeCallbacks(fpsRunnable)
        fpsHandler.removeCallbacks(shaderBadgeRunnable)
        fpsHandler.removeCallbacks(benchWatchRunnable)
        rumbleHandler.removeCallbacks(rumbleRunnable)
        if (debugReceiverEnabled) unregisterReceiver(playbackReceiver)
        vibrator.cancel()
        NativeInterface.pauseEmulation()  // idempotent: safe even if already user-paused
        syncWidescreenSetting()
        if (emulationStarted) Thread { NativeInterface.pruneStates() }.start()
        inputManager.unregisterInputDeviceListener(this)
        displayManager.unregisterDisplayListener(displayListener)
        /* The lower screen goes back to Android while we are not in front.
         * Hand the controller back first, so onResume restores the pause
         * state the player chose rather than the panel's. */
        if (panelState.controllerHere.value) {
            panelState.controllerHere.value = false
            controllerPill.visibility = View.GONE
            panelHeld.clear()
            setUserPaused(pausedBeforePanel)
        }
        hideDualScreen()
    }

    /*
     * One emulator per process, ever: QEMU cannot be initialised twice.
     *
     * This activity is singleTask, so asking for a game while one runs lands
     * here instead of building a second instance in the same process -- which
     * is what reaching the library in-app and starting a game used to do.
     * The same game just carries on.  A different one needs a fresh process,
     * which this one cannot start for itself: it saves its place, hands the
     * launch to the library's process, and exits; MainActivity waits for this
     * process to be gone before starting the new game.
     */
    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        val iso = newIntent.getStringExtra("iso") ?: return
        if (!emulationStarted || isExiting) return
        if (QuickResume.gameIdFor(iso) == gameId &&
            !newIntent.hasExtra(EXTRA_INSTALL_DASHBOARD) &&
            !intent.hasExtra(EXTRA_INSTALL_DASHBOARD)) {
            /* Already further on than any resume point: carry on. */
            showMessage(if (newIntent.getBooleanExtra(EXTRA_QUICK_RESUME, false))
                            "Already playing \u2014 carrying on"
                        else "Already running")
            return
        }
        confirmSwitchGame(newIntent)
    }

    private fun gameTitleFor(isoUri: String): String =
        android.net.Uri.parse(isoUri).lastPathSegment
            ?.substringAfterLast('/')
            ?.removeSuffix(".iso")?.removeSuffix(".xiso")
            ?: "the game"

    private fun confirmSwitchGame(newIntent: Intent) {
        val current = gameTitleFor(intent.getStringExtra("iso") ?: "")
        val next = gameTitleFor(newIntent.getStringExtra("iso") ?: "")
        showOverlay(Gravity.CENTER, dimBackground = true) { transition, onHidden ->
            GameConfirmDialog(
                title = "Switch game?",
                message = "Start $next?\n\n$current keeps its place for " +
                          "Quick resume.",
                confirmLabel = "Switch",
                dismissLabel = "Keep playing",
                visibleState = transition,
                maxHeight = dialogMaxHeight(),
                onFullyHidden = onHidden,
                onConfirm = { dismissOverlay(); switchToGame(newIntent) },
                onDismiss = { dismissOverlay() },
            )
        }
    }

    private fun switchToGame(newIntent: Intent) {
        if (isExiting) return
        isExiting = true
        showMessage("Saving\u2026")
        syncWidescreenSetting()
        Thread {
            if (shouldAutoSave()) {
                saveResumePoint()
            }
            NativeInterface.flushBlockDevices()
            runOnUiThread {
                val relaunch = Intent(this, MainActivity::class.java).apply {
                    putExtra(EXTRA_RELAUNCH_GAME, Intent(newIntent).apply {
                        component = android.content.ComponentName(
                            this@EmulationActivity, EmulationActivity::class.java)
                    })
                    putExtra(EXTRA_RELAUNCH_WAIT_PID, android.os.Process.myPid())
                    /* A frontend's disc comes with a read grant on the
                     * intent; hand it on, or MainActivity cannot pass it to
                     * the next emulator once this one is gone. */
                    newIntent.data?.let {
                        data = it
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    /* Reuse the library already under this activity rather
                     * than stacking a second one. */
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                             Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(relaunch)
                finish()
                window.decorView.postDelayed({
                    android.os.Process.killProcess(android.os.Process.myPid())
                }, 350)
            }
        }.start()
    }

    override fun onStop() {
        super.onStop()
        /* Leaving for the background: save a resume point in case Android
         * reclaims the process.  Emulation is already paused (onPause), and
         * saving while paused is supported (FINDINGS AV era fix). */
        if (!isExiting && !isChangingConfigurations && shouldAutoSave()) {
            backgroundSaveInFlight = true
            resumeWhenSaveDone = false
            Thread {
                saveResumePoint()
                runOnUiThread {
                    backgroundSaveInFlight = false
                    if (resumeWhenSaveDone && !userPaused) {
                        NativeInterface.resumeEmulation()
                    }
                    resumeWhenSaveDone = false
                }
            }.start()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        companion?.stop()
        modRunner.stop()
        NativeInterface.flushBlockDevices()
        isoPfd?.close()
    }

    // ── InputManager.InputDeviceListener ─────────────────────────────────────

    override fun onInputDeviceAdded(deviceId: Int) = updateOverlayVisibility()
    override fun onInputDeviceRemoved(deviceId: Int) = updateOverlayVisibility()
    override fun onInputDeviceChanged(deviceId: Int) = updateOverlayVisibility()

    /* A tap on the game's screen brings the controller back to it (the fallback to the
     * Switch screen hotkey); the tap still reaches whatever it landed on. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && panelState.controllerHere.value) setPanelController(false)
        return super.dispatchTouchEvent(ev)
    }

    private fun hasPhysicalGamepad(): Boolean {
        return InputDevice.getDeviceIds().any { id ->
            val dev = InputDevice.getDevice(id) ?: return@any false
            val src = dev.sources
            (src and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
             src and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK) &&
            !dev.isVirtual
        }
    }

    private fun updateOverlayVisibility() {
        gamepadView.visibility = when (overlayMode) {
            OverlayMode.ALWAYS_SHOW -> View.VISIBLE
            OverlayMode.ALWAYS_HIDE -> View.GONE
            OverlayMode.AUTO        -> if (hasPhysicalGamepad()) View.GONE else View.VISIBLE
        }
    }

    // ── Physical gamepad button input ─────────────────────────────────────────

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val dev = event.device ?: return super.dispatchKeyEvent(event)
        val src = dev.sources
        val isGamepad = (src and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD) ||
                        (src and InputDevice.SOURCE_DPAD == InputDevice.SOURCE_DPAD)
        if (!isGamepad) return super.dispatchKeyEvent(event)

        if (panelState.controllerHere.value && bottomScreen != null) {
            handlePanelKey(event)
            return true
        }

        /* Skip is the only thing to press while shaders are prepared.  Back
         * still leaves the game. */
        if (prepareCover != null && event.keyCode != KeyEvent.KEYCODE_BACK) {
            if (event.keyCode == KeyEvent.KEYCODE_BUTTON_A &&
                event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                NativeInterface.skipShaderPrepare()
            }
            return true
        }

        /* Guide/Home: the original Xbox pad had none, so unless the player mapped it to a
         * button it switches screens, as a console's guide button opens its system menu. */
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE && mapping.getXboxButton(event.keyCode) == null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) switchScreen()
            return true
        }

        val xboxBtn = mapping.getXboxButton(event.keyCode) ?: return super.dispatchKeyEvent(event)
        val keycode = event.keyCode

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                heldGamepadKeycodes.add(keycode)

                if (keycode in suppressedGamepadKeycodes) {
                    // Already consumed as part of an active combo — eat the repeat
                    return true
                }

                if (mapping.isInAnyHotkey(keycode)) {
                    // This key participates in a hotkey combo — hold it pending
                    pendingGamepadKeycodes.add(keycode)

                    // Check if the full held set now completes a combo
                    val fn = mapping.matchHotkey(heldGamepadKeycodes)
                    if (fn != null) {
                        // Fire the hotkey action
                        executeHotkeyFunction(fn)
                        // Suppress all combo keycodes (including pending ones)
                        val combo = mapping.hotkeyMappings[fn] ?: emptySet()
                        combo.forEach { cancelDeferredPress(it) }
                        suppressedGamepadKeycodes.addAll(combo)
                        pendingGamepadKeycodes.removeAll(combo)
                    } else if (keycode !in comboPendingDowns &&
                               keycode !in lateSentKeycodes) {
                        // No combo yet.  Send the press once the combo window
                        // closes, so holding the button still holds it in-game
                        // instead of being swallowed until release.
                        scheduleDeferredPress(keycode, xboxBtn.mask)
                    }
                } else {
                    // Not in any hotkey — send immediately
                    InputRecorder.sendButtonDown(xboxBtn.mask)
                }
            }

            KeyEvent.ACTION_UP -> {
                heldGamepadKeycodes.remove(keycode)
                comboPendingDowns.remove(keycode)?.let { comboHandler.removeCallbacks(it) }

                when {
                    keycode in suppressedGamepadKeycodes -> {
                        suppressedGamepadKeycodes.remove(keycode)
                        // Consumed by a combo.  If the press had already been
                        // sent before the combo completed, release it.
                        if (lateSentKeycodes.remove(keycode)) {
                            InputRecorder.sendButtonUp(xboxBtn.mask)
                        }
                    }
                    lateSentKeycodes.remove(keycode) -> InputRecorder.sendButtonUp(xboxBtn.mask)
                    keycode in pendingGamepadKeycodes -> {
                        pendingGamepadKeycodes.remove(keycode)
                        // Released before the combo window closed.  The guest
                        // only ever sees the *current* button state when it
                        // polls the USB controller, so a down/up pair sent
                        // back-to-back is almost never sampled -- hold the
                        // press for TAP_HOLD_MS so at least one poll sees it.
                        InputRecorder.sendButtonDown(xboxBtn.mask)
                        comboHandler.postDelayed(
                            { InputRecorder.sendButtonUp(xboxBtn.mask) }, TAP_HOLD_MS)
                    }
                    else -> InputRecorder.sendButtonUp(xboxBtn.mask)
                }
            }
        }
        return true
    }

    /**
     * Send [mask] as a press once the combo window closes, unless the key was
     * released or consumed by a hotkey first.  Keys that take part in a combo
     * cannot be sent on ACTION_DOWN (that would fire the game action every
     * time you start a combo), but they must not wait for ACTION_UP either --
     * that yields a zero-length press the guest never samples.
     */
    private fun scheduleDeferredPress(keycode: Int, mask: Int) {
        val press = object : Runnable {
            override fun run() {
                comboPendingDowns.remove(keycode)
                if (keycode in heldGamepadKeycodes &&
                    keycode !in suppressedGamepadKeycodes) {
                    pendingGamepadKeycodes.remove(keycode)
                    lateSentKeycodes.add(keycode)
                    InputRecorder.sendButtonDown(mask)
                }
            }
        }
        comboPendingDowns[keycode] = press
        comboHandler.postDelayed(press, COMBO_WINDOW_MS)
    }

    /** Cancel a deferred press, releasing it first if it already went out. */
    private fun cancelDeferredPress(keycode: Int) {
        comboPendingDowns.remove(keycode)?.let { comboHandler.removeCallbacks(it) }
        if (lateSentKeycodes.remove(keycode)) {
            mapping.getXboxButton(keycode)?.let { InputRecorder.sendButtonUp(it.mask) }
        }
    }

    // ── Physical gamepad analog axes ──────────────────────────────────────────

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val dev = event.device ?: return super.dispatchGenericMotionEvent(event)
        val src = dev.sources
        if (src and InputDevice.SOURCE_JOYSTICK != InputDevice.SOURCE_JOYSTICK &&
            src and InputDevice.SOURCE_GAMEPAD != InputDevice.SOURCE_GAMEPAD) {
            return super.dispatchGenericMotionEvent(event)
        }
        if (event.action != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(event)

        if (panelState.controllerHere.value && bottomScreen != null) {
            handlePanelHat(event)
            return true
        }

        // Standard analog axes.
        // xemu's internal convention: positive Y = up (matches keyboard mapping).
        // Android reports AXIS_Y / AXIS_RZ as negative when pushed up, so negate Y axes.
        for ((androidAxis, xboxAxis) in ControllerMapping.DEFAULT_AXES) {
            var raw = event.getAxisValue(androidAxis)
            if (xboxAxis == ControllerMapping.XboxAxis.LSTICK_Y ||
                xboxAxis == ControllerMapping.XboxAxis.RSTICK_Y) {
                raw = -raw
            }
            val scaled = (raw * 32767f).toInt().coerceIn(-32767, 32767)
            InputRecorder.sendAxis(xboxAxis.index, scaled)
        }

        // D-pad hat axes → button presses
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        updateHatAxis(lastHatX, hatX,
            NativeInterface.BUTTON_DPAD_LEFT, NativeInterface.BUTTON_DPAD_RIGHT)
        updateHatAxis(lastHatY, hatY,
            NativeInterface.BUTTON_DPAD_UP, NativeInterface.BUTTON_DPAD_DOWN)
        lastHatX = hatX
        lastHatY = hatY

        return true
    }

    /** Convert a hat axis value change into D-pad button press/release events. */
    private fun updateHatAxis(prev: Float, curr: Float, negMask: Int, posMask: Int) {
        // Release negative direction if no longer held
        if (prev < -0.5f && curr >= -0.5f) InputRecorder.sendButtonUp(negMask)
        // Release positive direction if no longer held
        if (prev > 0.5f  && curr <= 0.5f)  InputRecorder.sendButtonUp(posMask)
        // Press negative direction
        if (curr < -0.5f && prev >= -0.5f) InputRecorder.sendButtonDown(negMask)
        // Press positive direction
        if (curr > 0.5f  && prev <= 0.5f)  InputRecorder.sendButtonDown(posMask)
    }

    /**
     * Show a transient message, replacing whatever is on screen.
     *
     * Safe to call from any thread.  Errors linger, since "it did not work"
     * takes longer to read and act on than a confirmation.
     */
    private fun showMessage(text: String, isError: Boolean = false) {
        runOnUiThread {
            panelState.status.value = text
            panelState.statusIsError.value = isError
            panelState.undoOffer.value = null
            notePanelActivity()      /* a message is worth waking the panel for */
            messageHide?.let { messageView.removeCallbacks(it) }
            messageText.value = text
            messageIsError.value = isError
            messageVisible.value = true
            messageView.visibility = View.VISIBLE

            val hide = Runnable {
                messageVisible.value = false
                /* Let the fade finish before the view stops being drawable. */
                messageView.postDelayed({
                    if (!messageVisible.value) {
                        messageView.visibility = View.GONE
                    }
                }, 220)
            }
            messageHide = hide
            messageView.postDelayed(hide, if (isError) 3500L else 1800L)
        }
    }

    // ── In-game menu ──────────────────────────────────────────────────────────

    private var isExiting = false
    private var stateOpInFlight = false
    private lateinit var messageView: ComposeView
    private val messageText = mutableStateOf("")
    private val messageIsError = mutableStateOf(false)
    private val messageVisible = mutableStateOf(false)
    private var messageHide: Runnable? = null
    private lateinit var menuBtn: TextView
    private lateinit var controllerPill: TextView
    private lateinit var root: FrameLayout
    private var overlayView: View? = null
    private var overlayTransition: MutableTransitionState<Boolean>? = null

    /**
     * Host a Compose overlay in the activity's own view tree.
     *
     * Not a PopupWindow: a popup gets its own window whose decor view has no
     * ViewTreeLifecycleOwner, and Compose walks up to the window root to build
     * its recomposer, so a ComposeView inside one dies with
     * "ViewTreeLifecycleOwner not found".  Living in the activity's tree also
     * puts the overlay in the same coordinate space as the views it is
     * positioned against, so it cannot land off-screen.
     *
     * [content] receives the transition driving its enter/exit animation and a
     * callback to run once it has finished animating out.  Removal is bound to
     * this particular view rather than to "whatever is open", because the menu
     * starts its exit animation and immediately opens the slot picker — a
     * shared reference would have the menu's removal take the picker with it.
     */
    private fun showOverlay(
        gravity: Int,
        topMarginPx: Int = 0,
        rightMarginPx: Int = 0,
        dimBackground: Boolean = false,
        content: @Composable (MutableTransitionState<Boolean>, () -> Unit) -> Unit,
    ) {
        val transition = MutableTransitionState(false).apply { targetState = true }
        val overlay = FrameLayout(this).apply {
            isClickable = true
            if (dimBackground) setBackgroundColor(Color.argb(140, 0, 0, 0))
            setOnClickListener { dismissOverlay() }
        }

        val removeThis = {
            root.removeView(overlay)
            if (overlayView === overlay) {
                overlayView = null
                overlayTransition = null
                overlayBackCallback.isEnabled = false
            }
        }

        val composeView = ComposeView(this).apply {
            setContent { XemuTheme { content(transition, removeThis) } }
        }
        overlay.addView(composeView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            gravity,
        ).apply { topMargin = topMarginPx; rightMargin = rightMarginPx })

        root.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        overlayView = overlay
        overlayTransition = transition
        overlayBackCallback.isEnabled = true
    }

    /**
     * Let Back close whatever overlay is open instead of leaving the game.
     *
     * The menu, slot picker and dialogs used to be AlertDialogs and BottomSheets,
     * which consume Back themselves.  As Compose overlays inside the activity's
     * own view tree they do not, so Back fell through to the activity and ended
     * emulation -- from a menu, with no confirmation and with unsaved progress
     * lost.
     */
    private val overlayBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            dismissOverlay()
        }
    }

    /** Starts the close animation; the view is removed once it finishes. */
    private fun dismissOverlay() {
        overlayTransition?.targetState = false
    }

    /**
     * The in-game menu, anchored under the MENU pill.
     *
     * This replaced a BottomSheetDialog.  The activity is locked to landscape,
     * where a sheet opens at its collapsed peek height against a short
     * viewport, so most of the list sat below the fold every time.
     */
    private fun showMenuPopup(anchor: View) {
        if (overlayView != null) {
            dismissOverlay()
            return
        }

        val topPx = anchor.bottom + 8.dp
        val maxHeightDp =
            ((resources.displayMetrics.heightPixels - topPx - 16.dp) /
             resources.displayMetrics.density).composeDp

        showOverlay(Gravity.TOP or Gravity.END, topPx, 16.dp) { transition, onHidden ->
            InGameMenu(
                initialOverlayLabel = overlayModeLabel(),
                initialPerfLabel = perfOverlayLabel(),
                exitLabel = if (launchedExternally) "Exit Game" else "Exit to Library",
                recordingLabel = when {
                    InputRecorder.isRecording -> "Stop Recording"
                    InputRecorder.isPlaying   -> "Playback active"
                    else                      -> "Record Input"
                },
                isRecordingBusy = InputRecorder.isPlaying,
                maxHeight = maxHeightDp,
                visibleState = transition,
                onFullyHidden = onHidden,
                initialBrightnessLabel = "${gameInt("brightness", 100)}%",
                onCycleBrightness = { cycleBrightness() },
                initialResolutionLabel = resolutionLabel(gameInt("surface_scale", 1)),
                onCycleResolution = { cycleResolution() },
                initialWidescreenLabel = widescreenLabel(isWide()),
                onToggleWidescreen = { toggleWidescreen() },
                onCycleOverlay = { cycleOverlayMode() },
                onTogglePerf = { togglePerfOverlay() },
                onSaveState = { dismissOverlay(); showSlotPicker(isSave = true) },
                onLoadState = { dismissOverlay(); showSlotPicker(isSave = false) },
                undoLabel = undoLabel(),
                onUndoLoad = { dismissOverlay(); executeUndoLoad() },
                onMapControls = {
                    dismissOverlay()
                    startActivity(Intent(this@EmulationActivity,
                                         MappingActivity::class.java))
                },
                onToggleRecording = { dismissOverlay(); toggleRecording() },
                onPlayRecording = { dismissOverlay(); showPlayRecordingDialog() },
                onExit = { dismissOverlay(); confirmExit() },
            )
        }
    }

    /** Height a centred dialog may use before it starts scrolling. */
    private fun dialogMaxHeight() =
        ((resources.displayMetrics.heightPixels * 0.62f) /
         resources.displayMetrics.density).composeDp

    /**
     * Save/load slot picker.  Eight tiles in two rows of four rather than the
     * eight-item AlertDialog it replaced, which ran off the bottom of a
     * landscape screen and left the last slot unreachable.
     */
    /** The eight slots, with each one's thumbnail and save time (A5). */
    private fun slotInfos(): List<SlotInfo> {
        val existing = NativeInterface.listStates().toSet()
        return (1..8).map { n ->
            val name = "${gameId}_slot_$n"
            val occupied = name in existing
            SlotInfo(
                n, occupied,
                thumb = if (occupied) SlotThumbs.file(this, name).takeIf { it.exists() } else null,
                savedAt = if (occupied) SlotThumbs.savedAt(this, name) else null,
            )
        }
    }

    /**
     * Save to a slot, recording its thumbnail.  Blocking; call off the UI
     * thread.  The picture is taken before the save, while the scene being
     * saved is on screen, and kept only if the save succeeds.
     */
    private fun saveSlotState(name: String): String? {
        val thumb = SlotThumbs.grab(surfaceView)
        val err = saveMachine(name)
        if (err == null) SlotThumbs.write(this, name, thumb)
        thumb?.recycle()
        return err
    }

    private fun showSlotPicker(isSave: Boolean) {
        val slots = slotInfos()

        /*
         * Held outside the composable so the worker thread can drive them.
         * saveState/loadState block on the QEMU main loop -- calling them from
         * the click handler froze the UI for the whole operation, which is why
         * pressing a slot appeared to do nothing until it was already over.
         */
        val errorText = mutableStateOf<String?>(null)
        val busy = mutableStateOf(false)
        val activeSlot = mutableStateOf<Int?>(null)

        showOverlay(Gravity.CENTER, dimBackground = true) { transition, onHidden ->
            SlotPicker(
                title = if (isSave) "Save State" else "Load State",
                slots = slots,
                isSave = isSave,
                errorText = errorText.value,
                busy = busy.value,
                activeSlot = activeSlot.value,
                visibleState = transition,
                onFullyHidden = onHidden,
                onCancel = { dismissOverlay() },
                onPick = { n ->
                    if (!busy.value) {
                        busy.value = true
                        errorText.value = null
                        /* The pressed tile holds a filled state for the
                         * duration; no text announces what is happening. */
                        activeSlot.value = n

                        val name = "${gameId}_slot_$n"
                        Thread {
                            val err = if (isSave) {
                                saveSlotState(name)
                            } else {
                                loadKeepingPlace(name)
                            }
                            runOnUiThread {
                                refreshUndo()
                                busy.value = false
                                errorText.value = err
                                if (err != null) {
                                    activeSlot.value = null
                                }
                                /* Linger on a failure so the reason can be
                                 * read; get out of the way on success. */
                                root.postDelayed(
                                    { dismissOverlay() },
                                    if (err == null) 400L else 3000L,
                                )
                            }
                        }.start()
                    }
                },
            )
        }
    }

    // ── Save / load state dialogs ─────────────────────────────────────────────

    // ── Input recording / playback dialogs ────────────────────────────────────

    private fun toggleRecording() {
        if (InputRecorder.isPlaying) {
            showMessage("Cannot record during playback", isError = true)
            return
        }
        if (InputRecorder.isRecording) {
            showStopRecordingDialog()
        } else if (InputRecorder.startRecording(gameId)) {
            showMessage("Recording started")
        }
    }

    private fun showStopRecordingDialog() {
        showOverlay(Gravity.CENTER, dimBackground = true) { transition, onHidden ->
            GameTextInputDialog(
                title = "Save Recording",
                label = "Recording name, e.g. perf_test_1",
                confirmLabel = "Save",
                dismissLabel = "Discard",
                visibleState = transition,
                maxHeight = dialogMaxHeight(),
                onFullyHidden = onHidden,
                onConfirm = { name ->
                    dismissOverlay()
                    InputRecorder.stopRecording(filesDir, name)
                    showMessage("Recording saved as $name")
                },
                onDismiss = {
                    dismissOverlay()
                    InputRecorder.cancelRecording()
                },
            )
        }
    }

    private fun showPlayRecordingDialog() {
        val names = InputRecorder.listRecordings(filesDir, gameId)
        if (names.isEmpty()) {
            showMessage("No recordings for this game", isError = true)
            return
        }
        showOverlay(Gravity.CENTER, dimBackground = true) { transition, onHidden ->
            GameListDialog(
                title = "Play Recording",
                items = names,
                dismissLabel = "Cancel",
                visibleState = transition,
                maxHeight = dialogMaxHeight(),
                onFullyHidden = onHidden,
                onPick = { i ->
                    dismissOverlay()
                    InputRecorder.startPlayback(filesDir, gameId, names[i])
                },
                onDismiss = { dismissOverlay() },
            )
        }
    }

    /** Derive a short, filesystem-safe game ID from the ISO URI for snapshot namespacing. */

    /** Cycles the overlay mode and returns the new label, so the menu can
     *  update without being dismissed and reopened. */
    private fun cycleOverlayMode(): String {
        overlayMode = when (overlayMode) {
            OverlayMode.AUTO        -> OverlayMode.ALWAYS_SHOW
            OverlayMode.ALWAYS_SHOW -> OverlayMode.ALWAYS_HIDE
            OverlayMode.ALWAYS_HIDE -> OverlayMode.AUTO
        }
        mainPrefs.edit().putString("overlay_mode", overlayMode.name).apply()
        updateOverlayVisibility()
        return overlayModeLabel()
    }

    private fun overlayModeLabel(): String = when (overlayMode) {
        OverlayMode.AUTO        -> "Auto"
        OverlayMode.ALWAYS_SHOW -> "Always"
        OverlayMode.ALWAYS_HIDE -> "Hidden"
    }

    private fun confirmExit() {
        showOverlay(Gravity.CENTER, dimBackground = true) { transition, onHidden ->
            GameConfirmDialog(
                title = if (launchedExternally) "Exit Game" else "Exit to Library",
                message = (if (launchedExternally) "Leave the game?\n\n"
                           else "Return to the game library?\n\n") +
                          "Your place is kept for Quick resume. Save " +
                          "to a slot to keep it longer.",
                confirmLabel = "Exit",
                dismissLabel = "Cancel",
                visibleState = transition,
                maxHeight = dialogMaxHeight(),
                onFullyHidden = onHidden,
                onConfirm = { dismissOverlay(); exitToLibrary() },
                onDismiss = { dismissOverlay() },
            )
        }
    }

    /**
     * Leave emulation and return to the library.
     *
     * The old path called requestExit(), which flushes and then _exit(0)s the
     * emulation process from under the activity — the window dies mid-frame and
     * it reads as the app falling over rather than navigating back.
     *
     * Flush first, off the UI thread because the call blocks on the QEMU main
     * loop, then finish() so the normal activity transition plays and
     * MainActivity resumes.  Only after that does the process go: QEMU cannot
     * be re-initialised in a process that has already run it, so the next
     * launch needs a fresh one.
     */
    /** Started by a frontend (ES-DE): exit returns there, and says so. */
    private val launchedExternally: Boolean
        get() = intent.getBooleanExtra(GameLaunch.EXTRA_EXTERNAL, false)

    private fun exitToLibrary(saveResume: Boolean = true) {
        if (isExiting) return
        isExiting = true
        showMessage("Saving\u2026")
        Thread {
            if (saveResume && shouldAutoSave()) {
                saveResumePoint()
            }
            NativeInterface.flushBlockDevices()
            runOnUiThread {
                /* Started by a frontend: go back to it, not to whatever of
                 * Boxxy's own task lies underneath. */
                if (launchedExternally) {
                    finishAndRemoveTask()
                } else {
                    finish()
                }
                /* Let the transition render before the process disappears. */
                window.decorView.postDelayed({
                    android.os.Process.killProcess(android.os.Process.myPid())
                }, 350)
            }
        }.start()
    }

    // ── Quick resume ──────────────────────────────────────────────────────────

    /* The dashboard and Xbox Live setup are not worth resuming, and a resume
     * point taken mid-install would bring back a half-written disk. */
    private fun shouldAutoSave(): Boolean =
        gameId != "dashboard" && !intent.getBooleanExtra(EXTRA_SYSTEM_LAUNCH, false) &&
        !intent.hasExtra(EXTRA_INSTALL_DASHBOARD) &&
        emulationStarted && !quickResumeLoading && !stateOpInFlight &&
        playingSinceMs != 0L &&
        System.currentTimeMillis() - playingSinceMs >= AUTO_SAVE_MIN_PLAY_MS

    /** Blocking; call off the UI thread.  Records the marker only on success. */
    private fun saveResumePoint() {
        val err = saveMachine(QuickResume.snapshotName(gameId))
        if (err == null) {
            QuickResume.markSaved(this, gameId)
            Log.i("xemu-android", "quick resume: saved ${QuickResume.snapshotName(gameId)}")
        } else {
            Log.w("xemu-android", "quick resume: save failed: $err")
        }
    }

    /**
     * Load the resume point as soon as the machine exists.
     *
     * Uses the same load path as the save slots rather than QEMU's -loadvm,
     * which restores during machine construction and has never been exercised
     * here.  The guest starts booting for a moment first; the load replaces
     * all of it.  If the load fails -- the marker outlived its state -- the
     * boot simply carries on.
     */
    private fun startQuickResume() {
        quickResumeLoading = true
        showMessage("Resuming\u2026")
        val name = QuickResume.snapshotName(gameId)
        Thread {
            /*
             * Wait for the machine to match the saved one.  The state includes
             * the controller's USB hub, attached just after QEMU starts; a
             * load before that fails ("Unknown section or instance") and a
             * failed load leaves the VM stopped, so it must not be attempted
             * early and retried.  Require the hub for 300 ms, since the port
             * is briefly re-bound during startup.
             */
            while (NativeInterface.getShaderPrepareProgress() >= 0) Thread.sleep(20)
            val deadline = System.currentTimeMillis() + 20_000
            var readySince = 0L
            while (System.currentTimeMillis() < deadline) {
                if (NativeInterface.isInputReady()) {
                    if (readySince == 0L) readySince = System.currentTimeMillis()
                    if (System.currentTimeMillis() - readySince >= 300) break
                } else {
                    readySince = 0L
                }
                Thread.sleep(50)
            }
            val err: String? = if (readySince == 0L) {
                "the emulated controller never attached"
            } else {
                loadMachine(name)
            }
            runOnUiThread {
                quickResumeLoading = false
                playingSinceMs = System.currentTimeMillis()
                if (err == null) {
                    Log.i("xemu-android", "quick resume: loaded $name")
                    showMessage("Resumed")
                } else {
                    Log.w("xemu-android", "quick resume: load failed: $err")
                    /* Forget the resume point only if it is really gone;
                     * any other failure is worth trying again. */
                    if (err.contains("not found", ignoreCase = true) ||
                        err.contains("does not exist", ignoreCase = true) ||
                        err.contains("No snapshot", ignoreCase = true)) {
                        QuickResume.clear(this, gameId)
                    }
                    /*
                     * A failed load leaves the machine stopped and possibly
                     * half-restored, so it cannot just carry on booting, and
                     * QEMU cannot be started twice in one process.  Say what
                     * happened and go back to the library, where a normal tap
                     * starts the game fresh.  Nothing is saved on the way out.
                     */
                    showMessage("Could not resume: $err", isError = true)
                    root.postDelayed({ exitToLibrary(saveResume = false) }, 3000)
                }
            }
        }.start()
    }

    // ── Emulation start ───────────────────────────────────────────────────────

    private fun startEmulation(holder: SurfaceHolder) {
        val configPath = filesDir.absolutePath + "/xemu.toml"
        java.io.File(configPath).delete()

        val mcpxUri = intent.getStringExtra("mcpx") ?: ""
        val biosUri = intent.getStringExtra("bios") ?: ""
        val hddUri  = intent.getStringExtra("hdd")  ?: ""
        val isoUriStr = intent.getStringExtra("iso") ?: ""
        gameId = QuickResume.gameIdFor(isoUriStr)
        val renderer  = intent.getStringExtra("renderer") ?: ""
        val driverDir  = intent.getStringExtra("driverDir")  ?: ""
        val driverName = intent.getStringExtra("driverName") ?: ""
        val hookLibDir = applicationInfo.nativeLibraryDir

        val mcpxPath = MainActivity.getRealFilePath(this, mcpxUri, "mcpx.bin")
        val biosPath = MainActivity.getRealFilePath(this, biosUri, "bios.bin")
        val hddPath = getCachedOrCopy(hddUri, "xbox_hdd.qcow2")
        val isoPath = if (isoUriStr.isNotEmpty()) {
            try {
                val (pfd, path) = MainActivity.openFileDescriptorPath(this, isoUriStr)
                isoPfd = pfd
                path
            } catch (e: Exception) { "" }
        } else ""

        /* Both are read while the machine is built; must precede startEmulation(). */
        NativeInterface.setSkipBootAnim(mainPrefs.getBoolean("skip_boot_anim", false))
        NativeInterface.setVoiceWorkers(mainPrefs.getInt("audio_voice_workers", 2))
        /* Xbox Live setup is online whatever the setting; the installer
         * also needs the guest's FTP server forwarded to this device. */
        val systemLaunch = intent.getBooleanExtra(EXTRA_SYSTEM_LAUNCH, false)
        val online = systemLaunch || mainPrefs.getBoolean("network_enabled", false)
        networkOnline = online
        NativeInterface.setNetwork(online, networkDns())
        /* Insignia: Boxxy answers the Xbox's DNS itself (InsigniaDns), so
         * Xbox Live's names reach Insignia whatever the network does to DNS. */
        if (online && (systemLaunch || mainPrefs.getString("network_dns", "insignia") == "insignia")) {
            insigniaDns = com.boxxy.xboxlive.InsigniaDns().also {
                it.start()
                NativeInterface.setDnsRedirect(it.port)
            }
        }
        /* A setup tool disc quits by restarting the Xbox; boot the
         * dashboard then, not the disc again. */
        NativeInterface.setEjectOnReset(systemLaunch && isoPath.isNotEmpty())
        if (intent.hasExtra(EXTRA_INSTALL_DASHBOARD)) {
            installPort = java.net.ServerSocket(0, 1,
                java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { it.localPort }
            NativeInterface.setNetForward(installPort, 21)
        }

        val installed = packageManager.getPackageInfo(packageName, 0)
        NativeInterface.setSurfaceScale(gameInt("surface_scale", 1))   /* they depend on it */
        NativeInterface.setShaderRecipes(
            gameId, "${installed.longVersionCode}-${installed.lastUpdateTime}")
        com.boxxy.mods.Mods.sendTextures(
            this, com.boxxy.mods.Mods.enabledFor(this, gameSettingsKey))
        /* Also starts the play time: until the console runs there is nothing
         * to save, and leaving must not replace the resume point. */
        root.post(prepareRunnable)

        val resume = intent.getBooleanExtra(EXTRA_QUICK_RESUME, false)
        NativeInterface.setResumeLaunch(resume)
        if (resume) {
            startQuickResume()
        }

        NativeInterface.startEmulation(
            holder.surface,
            configPath,
            mcpxPath,
            biosPath,
            hddPath,
            isoPath,
            renderer,
            hookLibDir,
            driverDir,
            driverName
        )
        modRunner.start()
    }

    /** The game's mods, applied to its memory while it runs: each one
     *  switched on, and a widescreen mod while Widescreen is on for it. */
    private val modRunner by lazy {
        com.boxxy.mods.ModRunner(com.boxxy.mods.Mods.forGame(this, gameSettingsKey)
            .filter { it.patches.isNotEmpty() }) { m ->
            if (m.wide) modWide else com.boxxy.mods.Mods.isEnabled(this, m)
        }
    }

    private val isDashboard get() = gameId == "dashboard"

    /**
     * This game's names, to find it on the published widescreen list: the
     * file name without its No-Intro tags ("Halo 2 (USA, Europe)" -> "Halo
     * 2"), and the disc's own title, which is sometimes the full name.
     */
    private val gameNames: List<String> by lazy {
        val iso = intent.getStringExtra("iso").orEmpty()
        if (iso.isEmpty()) return@lazy emptyList()
        val uri = android.net.Uri.parse(iso)
        val file = try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                                  null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) { null } ?: uri.lastPathSegment?.substringAfterLast('/')
        /* "Halo 2 (USA).xiso.iso": both extensions go. */
        val base = file?.replace(Regex("(\\.(x?iso|xbe))+$", RegexOption.IGNORE_CASE), "")
        listOfNotNull(base, com.boxxy.library.XisoReader.readInfo(this, uri)?.title)
            .filter { it.isNotBlank() }.distinct()
    }

    /** This game's widescreen mod is wanted (Widescreen.modOn at launch;
     *  the in-game switch changes it live, and the mod runner follows). */
    @Volatile private var modWideNow: Boolean? = null
    private var modWide: Boolean
        get() = modWideNow ?: Widescreen.modOn(this, gameSettingsKey).also { modWideNow = it }
        set(v) { modWideNow = v }

    /** Shown at 16:9 now: the console's flag, or a widescreen mod. */
    private fun isWide() = NativeInterface.isWidescreen() || modWide

    /** The aspect ratio to show: the setting, except that Auto follows a
     *  widescreen mod, as it follows a widescreen game. */
    private fun effectiveAspect(): Int = gameInt("aspect_ratio", 1).let { if (it == 1 && modWide) 3 else it }

    private var insigniaDns: com.boxxy.xboxlive.InsigniaDns? = null

    /**
     * The upstream DNS server behind the Xbox's virtual one: the device's
     * current network's (first IPv4 resolver; 1.1.1.1 if it has none).  With
     * Insignia on, only DNS over TCP still goes there.
     */
    private fun networkDns(): String {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val servers = cm?.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty()
        return servers.firstOrNull { it is java.net.Inet4Address }?.hostAddress ?: "1.1.1.1"
    }

    // ── Dashboard install ─────────────────────────────────────────────────────

    private var installPort = 0

    /**
     * Copy the dashboard in [zipUri] onto the hard disk, over a screen that
     * hides the old dashboard serving the files, then go back to Boxxy.
     */
    private fun startDashboardInstall(zipUri: String) {
        val progress = mutableFloatStateOf(0f)
        val status = mutableStateOf("Starting…")
        val error = mutableStateOf<String?>(null)
        val done = mutableStateOf(false)
        val cover = FrameLayout(this).apply {
            isClickable = true      /* the guest is not to be driven meanwhile */
            setBackgroundColor(Color.argb(235, 0, 0, 0))
        }
        cover.addView(ComposeView(this).apply {
            setContent {
                XemuTheme {
                    DashboardInstallOverlay(
                        progress = progress.floatValue,
                        status = status.value,
                        error = error.value,
                        done = done.value,
                        onClose = { exitToLibrary(saveResume = false) },
                    )
                }
            }
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))
        root.addView(cover, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        Thread {
            val err = com.boxxy.xboxlive.DashboardInstaller.install(
                this, android.net.Uri.parse(zipUri), installPort,
            ) { f, s -> runOnUiThread { progress.floatValue = f; status.value = s } }
            runOnUiThread {
                if (err == null) {
                    done.value = true
                    /* Give the guest a moment to finish writing before the
                     * disk is flushed and the machine stops. */
                    root.postDelayed({ exitToLibrary(saveResume = false) }, 3000)
                } else {
                    error.value = err
                }
            }
        }.apply { name = "dashboard-install" }.start()
    }

    private fun getCachedOrCopy(uriStr: String, fileName: String): String {
        val prefKey = "cached_uri_$fileName"
        val cached = java.io.File(filesDir, fileName)
        if (cached.exists() && prefs.getString(prefKey, null) == uriStr) {
            return cached.absolutePath
        }
        cached.delete()
        val path = MainActivity.getRealFilePath(this, uriStr, fileName)
        prefs.edit().putString(prefKey, uriStr).apply()
        return path
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Returns a rounded-pill GradientDrawable with the given fill color. */
    /**
     * Pill background with a pressed state.
     *
     * UI rule: anything pressable shows it.  The MENU pill had a single flat
     * fill, so tapping it gave nothing back until the menu appeared.
     */
    private fun pillDrawable(colorArgb: Int): StateListDrawable {
        fun pill(color: Int) = GradientDrawable().apply {
            cornerRadius = 100.dp.toFloat()
            setColor(color)
        }
        /* Lift towards white rather than tinting, so it reads as pressed
         * whatever the base colour is. */
        val pressed = Color.argb(
            Color.alpha(colorArgb),
            (Color.red(colorArgb) + 70).coerceAtMost(255),
            (Color.green(colorArgb) + 70).coerceAtMost(255),
            (Color.blue(colorArgb) + 70).coerceAtMost(255),
        )
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill(pressed))
            addState(intArrayOf(), pill(colorArgb))
        }
    }

    /**
     * Backing colour for the overlays that sit on top of the game.
     *
     * The app's surface at partial alpha rather than a hand-mixed near-black,
     * so the perf readout and the MENU pill sit on the same tone as the menu
     * and dialogs.  Taken from the fixed palette rather than the dynamic one:
     * these sit over arbitrary game footage, where a predictable tone matters
     * more than matching the wallpaper.
     */
    private fun overlayScrimColor(): Int {
        val surface = ContextCompat.getColor(this, R.color.xemu_surface)
        return Color.argb(170, Color.red(surface), Color.green(surface),
                          Color.blue(surface))
    }

    /** Returns a rectangle GradientDrawable with the given fill color. */
    private fun rectDrawable(colorArgb: Int) = GradientDrawable().apply {
        cornerRadius = 4.dp.toFloat()
        setColor(colorArgb)
    }

    // ── Hotkey actions ────────────────────────────────────────────────────────

    /**
     * Move the controller between the game and the lower screen (the "Switch screen"
     * hotkey, Select + Start by default, and Guide where a pad has one).  Without a lower
     * screen there is nowhere to switch to, so it opens the in-game menu instead.
     */
    private fun switchScreen() {
        if (bottomScreen != null) setPanelController(!panelState.controllerHere.value)
        else showMenuPopup(menuBtn)
    }

    /**
     * The Toggle Dual Screen hotkey: take the panel off the lower screen, so
     * Android and whatever the player opens there (a guide, say) have it,
     * and put it back.  Only for this session; the setting is unchanged.
     *
     * Android sends the controller to the screen touched last, so once the
     * player uses an app down there, the controller drives that app until
     * they tap the game.
     */
    private fun toggleDualScreen() {
        if (!mainPrefs.getBoolean("dual_screen", false) || companionDisplay() == null) {
            showMessage("Dual screen is off in Settings")
            return
        }
        dualScreenSuspended = !dualScreenSuspended
        refreshDualScreen()
        showMessage(if (dualScreenSuspended) "Single screen mode active"
                    else "Dual screen mode active")
    }

    private fun executeHotkeyFunction(fn: ControllerMapping.HotkeyFunction) {
        when (fn) {
            ControllerMapping.HotkeyFunction.QUICK_SAVE    -> executeQuickSave()
            ControllerMapping.HotkeyFunction.QUICK_LOAD    -> executeQuickLoad()
            ControllerMapping.HotkeyFunction.SLOT_NEXT     -> changeQuickSaveSlot(+1)
            ControllerMapping.HotkeyFunction.SLOT_PREV     -> changeQuickSaveSlot(-1)
            ControllerMapping.HotkeyFunction.SCREENSHOT    -> takeScreenshot()
            ControllerMapping.HotkeyFunction.TOGGLE_PAUSE  -> toggleUserPause()
            /* With the panel up, the menu hotkey hands it the controller; the
             * full menu is one tile away there ("More…"). */
            /* With the panel up, the menu hotkey opens the menu there and
             * hands it the controller -- whoever pressed it holds one. */
            ControllerMapping.HotkeyFunction.OPEN_MENU     ->
                if (bottomScreen != null) {
                    openPanelQuick()
                    setPanelController(true)
                } else {
                    showMenuPopup(menuBtn)
                }
            ControllerMapping.HotkeyFunction.SWITCH_SCREEN -> switchScreen()
            ControllerMapping.HotkeyFunction.TOGGLE_DUAL_SCREEN -> toggleDualScreen()
            ControllerMapping.HotkeyFunction.CYCLE_OVERLAY -> cycleOverlayMode()
            ControllerMapping.HotkeyFunction.TOGGLE_FPS    -> toggleFpsOverlay()
            ControllerMapping.HotkeyFunction.BENCH_SAVE    -> executeBenchSave()
        }
    }

    /* Load a save slot by number.  Logs the outcome under xemu-android so a
     * scripted measurement can confirm the state was actually restored. */
    /**
     * Load a slot from the benchmark/automation path.
     *
     * Stays synchronous because its callers are scripted and want the result
     * before continuing; the quick-save hotkeys below do not, and must not
     * block the UI thread.
     */
    private fun loadStateSlot(slot: Int): Boolean {
        val name = "${gameId}_slot_$slot"
        if (name !in NativeInterface.listStates()) {
            android.util.Log.w("xemu-android", "loadstate: slot $slot is empty")
            return false
        }
        val err = loadMachine(name)
        if (err != null) {
            android.util.Log.e("xemu-android", "loadstate: slot $slot failed: $err")
            return false
        }
        android.util.Log.i("xemu-android", "loadstate: loaded slot $slot")
        return true
    }

    /**
     * Run a blocking save/load off the UI thread and report what happened.
     *
     * saveState/loadState wait on the QEMU main loop, so calling them directly
     * from a hotkey froze the UI until the snapshot was done — and then said
     * "Saved" whether or not it had worked.
     */
    private fun runStateOp(busyMsg: String, okMsg: String, isLoad: Boolean = false, op: () -> String?) {
        if (stateOpInFlight) {
            return
        }
        stateOpInFlight = true
        showMessage(busyMsg)
        Thread {
            val err = op()
            runOnUiThread {
                stateOpInFlight = false
                refreshUndo()
                quietBenchWatch(BENCH_QUIET_MS)
                showMessage(err ?: okMsg, isError = err != null)
                if (isLoad && err == null) offerUndo(okMsg)
                panelHaptic(err == null)
            }
        }.start()
    }

    private fun executeQuickSave() {
        val name = "${gameId}_slot_$quickSaveSlot"
        runStateOp("Saving to slot $quickSaveSlot…", "Saved to slot $quickSaveSlot") {
            saveSlotState(name)
        }
    }

    private fun executeQuickLoad() {
        val name = "${gameId}_slot_$quickSaveSlot"
        if (name !in NativeInterface.listStates()) {
            showMessage("Slot $quickSaveSlot is empty", isError = true)
            return
        }
        runStateOp("Loading slot $quickSaveSlot…", "Loaded slot $quickSaveSlot", isLoad = true) {
            loadKeepingPlace(name)
        }
    }

    /* Every save and load of this activity: the companion hears of those that worked. */
    private fun saveMachine(name: String): String? =
        NativeInterface.saveState(name).also { if (it == null) companion?.stateSaved(name) }

    private fun loadMachine(name: String, keepPlace: Boolean = false): String? =
        NativeInterface.loadState(name, keepPlace).also { if (it == null) companion?.stateLoaded(name) }

    private fun undoMachine(): String? =
        NativeInterface.undoLoad().also { if (it == null) companion?.loadUndone() }

    /**
     * Load a state, keeping the place it replaces for "Undo Load" -- unless
     * memory is short: that takes about 70 MB, and being closed by Android
     * costs more than not being able to undo.
     */
    private fun loadKeepingPlace(name: String): String? {
        val mem = android.app.ActivityManager.MemoryInfo()
        getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(mem)
        return loadMachine(name, keepPlace = !mem.lowMemory)
    }

    private fun undoLabel(): String? = if (!emulationStarted) null else
        when (NativeInterface.getUndoState()) {
            1    -> "Undo Load"
            2    -> "Redo Load"
            else -> null
        }

    private fun refreshUndo() {
        panelState.undo.intValue = if (emulationStarted) NativeInterface.getUndoState() else 0
        if (panelState.undo.intValue == 0) panelState.undoOffer.value = null
        panelState.focus.intValue =
            panelState.focus.intValue.coerceAtMost(maxOf(0, panelState.tileCount() - 1))
    }

    private val undoOfferEnd = Runnable { panelState.undoOffer.value = null }

    /** A load just went through: say so on the lower screen with an Undo
     *  button, until the next message or [UNDO_OFFER_MS]. */
    private fun offerUndo(text: String) {
        if (panelState.undo.intValue == 0) return      // memory was short: nothing kept
        panelState.undoOffer.value = text
        panelHandler.removeCallbacks(undoOfferEnd)
        panelHandler.postDelayed(undoOfferEnd, UNDO_OFFER_MS)
    }

    private fun executeUndoLoad() {
        val redo = NativeInterface.getUndoState() == 2
        runStateOp(if (redo) "Redoing load\u2026" else "Undoing load\u2026",
                   if (redo) "Load redone" else "Load undone", isLoad = true) {
            undoMachine().also { err ->
                /* As after any load from the panel: play from here. */
                if (err == null) runOnUiThread {
                    if (panelState.controllerHere.value) setPanelController(false)
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE) {
            Thread {
                NativeInterface.dropUndo()
                runOnUiThread { refreshUndo() }
            }.start()
        }
    }

    private fun changeQuickSaveSlot(delta: Int) {
        quickSaveSlot = ((quickSaveSlot - 1 + delta + 8) % 8) + 1
        panelState.quickSlot.intValue = quickSaveSlot
        showMessage("Quick-save slot: $quickSaveSlot")
    }

    private fun toggleUserPause() {
        /* Resuming means playing: the controller goes back to the game. */
        if (userPaused && panelState.controllerHere.value) {
            pausedBeforePanel = false
            setPanelController(false)
        } else {
            setUserPaused(!userPaused)
        }
        showMessage(if (userPaused) "Paused" else "Resumed")
    }

    private fun setUserPaused(paused: Boolean) {
        if (paused == userPaused) return
        if (paused) NativeInterface.pauseEmulation() else NativeInterface.resumeEmulation()
        userPaused = paused
        /* Saves leave the state they replaced for later; paused is later. */
        if (paused) Thread { NativeInterface.pruneStates() }.start()
        if (!paused) quietBenchWatch(BENCH_QUIET_MS)
        panelState.paused.value = paused
        notePanelActivity()
    }

    // ── Dual-screen mode ──────────────────────────────────────────────────────

    /** The lower screen of a dual-screen device, if there is one. */
    private fun companionDisplay(): Display? =
        displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }

    /** Show or hide the panel to match the setting and the displays present. */
    private fun refreshDualScreen() {
        val target = if (mainPrefs.getBoolean("dual_screen", false) && !dualScreenSuspended)
                         companionDisplay() else null
        val current = bottomScreen
        if (current != null && current.display.displayId != target?.displayId) {
            hideDualScreen()
        }
        if (target != null && bottomScreen == null) {
            panelState.quickSlot.intValue = quickSaveSlot
            panelState.paused.value = userPaused
            panelState.quickActions.value = loadQuickActions()
            panelState.exitLabel.value =
                if (launchedExternally) "Exit game" else "Exit to library"
            panelIdleMode = mainPrefs.getInt(PREF_PANEL_IDLE, 0)
            refreshPanelMenuLabels()
            /* A game with a companion opens the panel on it. */
            companion?.let {
                panelState.companion.value = it
                panelState.screen.value = BottomPanelState.Screen.COMPANION
            }
            val panel = BottomScreenPresentation(this, target, panelState, panelActions)
            try {
                panel.show()
                bottomScreen = panel
                companion?.start()
                notePanelActivity()
            } catch (e: WindowManager.InvalidDisplayException) {
                Log.w("xemu-android", "dual screen: display ${target.displayId} went away", e)
            }
        }
        updateMenuButton()
    }

    /** The MENU pill is for playing without the lower screen: with it, the
     *  menu is there, on its hotkey, and Back asks about leaving. */
    private fun updateMenuButton() {
        menuBtn.visibility = if (bottomScreen != null) View.GONE else View.VISIBLE
        placeMessage()
        applyOverlaySettings()
    }

    /**
     * The player's Quick tab.  Sets saved before the Menu tab was folded in
     * get Exit added once, at the end, since that tab was its only home.
     */
    private fun loadQuickActions(): List<QuickAction> {
        var list = QuickAction.decode(prefs.getString(PREF_QUICK_ACTIONS, null))
        if (!prefs.getBoolean(PREF_QUICK_EXIT_ADDED, false)) {
            if (QuickAction.EXIT !in list && list.size < BottomPanelState.MAX_QUICK_ACTIONS &&
                prefs.contains(PREF_QUICK_ACTIONS)) {
                list = list + QuickAction.EXIT
                prefs.edit().putString(PREF_QUICK_ACTIONS, QuickAction.encode(list)).apply()
            }
            prefs.edit().putBoolean(PREF_QUICK_EXIT_ADDED, true).apply()
        }
        return list
    }

    private fun hideDualScreen() {
        companion?.stop()
        panelHandler.removeCallbacks(panelIdleRunnable)
        panelHandler.removeCallbacks(editIdleRunnable)
        panelState.sleep.value = BottomPanelState.Sleep.AWAKE
        if (panelState.controllerHere.value) setPanelController(false)
        bottomScreen?.dismiss()
        bottomScreen = null
        panelState.screen.value = BottomPanelState.Screen.HOME
        panelState.editing.value = false
        panelState.holding.value = false
    }

    /**
     * Hand the controller to the panel, or back to the game.
     *
     * Taking it pauses the game -- nobody is driving it -- and returning it
     * restores whatever pause state the player had before.  Everything held is
     * released first, or a button down at the moment of switching would stay
     * down in the guest until it was pressed again.
     */
    private fun setPanelController(here: Boolean) {
        if (here == panelState.controllerHere.value || (here && bottomScreen == null)) return
        releaseGuestInput()
        if (here) {
            pausedBeforePanel = userPaused
            setUserPaused(true)
            panelState.focus.intValue = 0
            panelState.tabFocus.value = panelState.tileCount() == 0
        } else {
            setUserPaused(pausedBeforePanel)
        }
        panelHatX = 0f
        panelHatY = 0f
        panelHeld.clear()
        panelState.controllerHere.value = here
        controllerPill.visibility = if (here) View.VISIBLE else View.GONE
        notePanelActivity()
    }

    /*
     * D3: the panel's idle state during play.  After PANEL_IDLE_MS with no
     * touch it dims or blanks, per the setting -- but only while the game is
     * actually being played: not paused, not while the controller drives the
     * panel, not mid save or load.  Anything the player does on or through
     * the panel wakes it and restarts the wait.
     */
    private val panelHandler = Handler(Looper.getMainLooper())
    /** 0 stay on, 1 dim, 2 turn off.  Read when the panel is shown. */
    private var panelIdleMode = 0
    private val panelIdleRunnable = Runnable { maybeSleepPanel() }

    /* Rearranging ends by itself after a spell with no touch or button on
     * the panel, e.g. when the player went back to the game without Done. */
    private val editIdleRunnable: Runnable = object : Runnable {
        override fun run() {
            when {
                !panelState.editing.value -> {}
                panelState.dragging.value -> panelHandler.postDelayed(this, EDIT_IDLE_MS)
                else -> panelActions.onEditQuick(false)
            }
        }
    }

    private fun notePanelActivity() {
        panelHandler.removeCallbacks(panelIdleRunnable)
        if (panelState.editing.value) {
            panelHandler.removeCallbacks(editIdleRunnable)
            panelHandler.postDelayed(editIdleRunnable, EDIT_IDLE_MS)
        }
        if (panelState.sleep.value != BottomPanelState.Sleep.AWAKE) {
            setPanelSleep(BottomPanelState.Sleep.AWAKE)
        }
        if (bottomScreen != null && panelIdleMode != 0) {
            panelHandler.postDelayed(panelIdleRunnable, PANEL_IDLE_MS)
        }
    }

    private fun maybeSleepPanel() {
        if (bottomScreen == null || panelIdleMode == 0) return
        /* The companion is there to be watched while playing: it stays lit. */
        if (userPaused || panelState.controllerHere.value || panelState.busy.value ||
            panelState.screen.value == BottomPanelState.Screen.COMPANION) {
            panelHandler.postDelayed(panelIdleRunnable, PANEL_IDLE_MS)
            return
        }
        setPanelSleep(if (panelIdleMode == 1) BottomPanelState.Sleep.DIM
                      else BottomPanelState.Sleep.BLANK)
    }

    private fun setPanelSleep(sleep: BottomPanelState.Sleep) {
        panelState.sleep.value = sleep
        bottomScreen?.applySleep(sleep)
        Log.i("xemu-android", "panel sleep=$sleep")
    }

    private fun releaseGuestInput() {
        comboPendingDowns.values.forEach { comboHandler.removeCallbacks(it) }
        comboPendingDowns.clear()
        (heldGamepadKeycodes + lateSentKeycodes).forEach { kc ->
            mapping.getXboxButton(kc)?.let { InputRecorder.sendButtonUp(it.mask) }
        }
        heldGamepadKeycodes.clear()
        pendingGamepadKeycodes.clear()
        suppressedGamepadKeycodes.clear()
        lateSentKeycodes.clear()
        ControllerMapping.DEFAULT_AXES.values.distinct().forEach {
            InputRecorder.sendAxis(it.index, 0)
        }
        listOf(NativeInterface.BUTTON_DPAD_LEFT, NativeInterface.BUTTON_DPAD_RIGHT,
               NativeInterface.BUTTON_DPAD_UP, NativeInterface.BUTTON_DPAD_DOWN)
            .forEach { InputRecorder.sendButtonUp(it) }
        lastHatX = 0f
        lastHatY = 0f
    }

    /** Controller navigation while the panel has it.  Raw Android keycodes,
     *  not the Xbox mapping: A confirms and B goes back, as everywhere else. */
    private val panelHeld = mutableSetOf<Int>()

    private fun handlePanelKey(event: KeyEvent) {
        if (event.action == KeyEvent.ACTION_UP) panelHeld.remove(event.keyCode)
        if (event.action != KeyEvent.ACTION_DOWN) return
        panelHeld.add(event.keyCode)
        /* After a touch the highlight is hidden; the first D-pad or A press
         * shows where it is rather than moving it or pressing a tile unseen. */
        if (panelState.touchMode.value && event.keyCode in REVEAL_KEYS) {
            panelState.touchMode.value = false
            notePanelActivity()
            return
        }
        panelState.touchMode.value = false
        if (event.repeatCount == 0 &&
            (event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE ||
             mapping.matchHotkey(panelHeld) == ControllerMapping.HotkeyFunction.SWITCH_SCREEN)) {
            panelHeld.clear()
            setPanelController(false)
            return
        }
        if (event.repeatCount == 0 &&
            mapping.matchHotkey(panelHeld) == ControllerMapping.HotkeyFunction.TOGGLE_DUAL_SCREEN) {
            panelHeld.clear()
            toggleDualScreen()
            return
        }
        if (panelState.editing.value) { handleEditKey(event); return }
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_Y && event.repeatCount == 0 &&
            panelState.screen.value == BottomPanelState.Screen.HOME) {
            panelActions.onEditQuick(true)
            return
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT  -> panelNav(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> panelNav(1, 0)
            KeyEvent.KEYCODE_DPAD_UP    -> panelNav(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN  -> panelNav(0, 1)
            KeyEvent.KEYCODE_BUTTON_L1  -> if (event.repeatCount == 0) switchPanelTab(-1)
            KeyEvent.KEYCODE_BUTTON_R1  -> if (event.repeatCount == 0) switchPanelTab(1)
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) {
                if (panelState.tabFocus.value) panelNav(0, 1)        /* A on the tab bar: into its tiles */
                else activatePanelFocus()
            }
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK ->
                if (event.repeatCount == 0) {
                    /* On a tab's own screen, B hands the controller back; on
                     * a sub-screen it steps up one level. */
                    when (panelState.screen.value) {
                        BottomPanelState.Screen.HOME,
                        BottomPanelState.Screen.PERF,
                        BottomPanelState.Screen.COMPANION -> setPanelController(false)
                        BottomPanelState.Screen.CONFIRM_EXIT ->
                            panelActions.onConfirmExit(false)
                        else -> panelActions.onBackToHome()
                    }
                }
            KeyEvent.KEYCODE_BUTTON_START ->
                if (event.repeatCount == 0) setPanelController(false)
        }
    }

    /**
     * D-pad navigation on the panel.  Up from the top row of tiles (or on a tab with no
     * tiles) moves the focus onto the tab bar; there left and right change tab, and down
     * goes back into the tiles.
     */
    private fun panelNav(dx: Int, dy: Int) {
        notePanelActivity()
        if (panelState.editing.value) { editNav(dx, dy); return }
        val noTiles = panelState.tileCount() == 0
        if (panelState.tabFocus.value) {
            when {
                dx != 0 -> switchPanelTab(dx)
                dy > 0 && !noTiles -> { panelState.tabFocus.value = false; panelState.focus.intValue = 0 }
            }
            return
        }
        if (dy < 0 && (noTiles || panelState.focus.intValue < BottomPanelState.COLUMNS)) {
            panelState.tabFocus.value = true
            return
        }
        panelState.moveFocus(dx, dy)
    }

    /**
     * The controller in the Quick-tab editor.  A picks up the highlighted
     * tile (the D-pad then moves it) and drops it; on the tray, A adds.  X
     * removes, Y or B finishes.
     */
    private fun handleEditKey(event: KeyEvent) {
        if (event.action != KeyEvent.ACTION_DOWN) return
        notePanelActivity()
        val chosen = panelState.quickActions.value
        val i = panelState.focus.intValue
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT  -> editNav(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> editNav(1, 0)
            KeyEvent.KEYCODE_DPAD_UP    -> editNav(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN  -> editNav(0, 1)
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> if (event.repeatCount == 0) {
                when {
                    panelState.holding.value -> panelState.holding.value = false
                    i < chosen.size -> panelState.holding.value = true
                    else -> QuickAction.available(chosen).getOrNull(i - chosen.size)
                        ?.let { panelActions.onToggleQuickAction(it) }
                }
            }
            KeyEvent.KEYCODE_BUTTON_X -> if (event.repeatCount == 0 && !panelState.holding.value &&
                                             i < chosen.size) {
                panelActions.onToggleQuickAction(chosen[i])
            }
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK ->
                if (event.repeatCount == 0) panelActions.onEditQuick(false)
            KeyEvent.KEYCODE_BUTTON_START ->
                if (event.repeatCount == 0) { panelActions.onEditQuick(false); setPanelController(false) }
        }
    }

    /**
     * D-pad in the editor.  The highlight runs over the tab's tiles (four to
     * a row) and down into the tray below, a single row.  Holding a tile,
     * the D-pad moves the tile itself instead.
     */
    private fun editNav(dx: Int, dy: Int) {
        val cols = BottomPanelState.COLUMNS
        val chosen = panelState.quickActions.value
        val trayCount = QuickAction.available(chosen).size
        val i = panelState.focus.intValue
        if (panelState.holding.value) {
            if (i >= chosen.size) { panelState.holding.value = false; return }
            val to = (i + dx + dy * cols).coerceIn(0, chosen.size - 1)
            if (to != i) {
                panelActions.onMoveQuickAction(i, to)
                panelState.focus.intValue = to
            }
            return
        }
        panelState.focus.intValue = if (i < chosen.size) {
            val row = i / cols
            val lastRow = (chosen.size - 1) / cols
            when {
                dx != 0 -> (i + dx).coerceIn(0, chosen.size - 1)
                dy < 0 -> if (row > 0) i - cols else i
                dy > 0 && row < lastRow -> minOf(i + cols, chosen.size - 1)
                dy > 0 && trayCount > 0 -> chosen.size
                else -> i
            }
        } else {
            val t = i - chosen.size
            when {
                dx != 0 -> chosen.size + (t + dx).coerceIn(0, trayCount - 1)
                dy < 0 && chosen.isNotEmpty() -> chosen.size - 1
                else -> i
            }
        }
    }

    /** Next or previous tab (wrapping), from the bumpers or the tab bar. */
    private fun switchPanelTab(step: Int) {
        notePanelActivity()
        if (panelState.editing.value) return
        val tabs = panelState.tabs()
        val at = tabs.indexOf(panelState.screen.value.tab).coerceAtLeast(0)
        val next = tabs[(at + step + tabs.size) % tabs.size]
        panelActions.onSelectTab(next)
        panelState.focus.intValue = 0
        if (panelState.tileCount() == 0) panelState.tabFocus.value = true   /* nothing below to focus */
    }

    /** D-pads that report as a hat axis rather than as keys. */
    private fun handlePanelHat(event: MotionEvent) {
        val x = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val y = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        if (panelState.touchMode.value && (kotlin.math.abs(x) > 0.5f || kotlin.math.abs(y) > 0.5f)) {
            panelState.touchMode.value = false        /* reveal the highlight, as in handlePanelKey */
            notePanelActivity()
            panelHatX = x
            panelHatY = y
            return
        }
        if (x < -0.5f && panelHatX >= -0.5f) panelNav(-1, 0)
        if (x > 0.5f && panelHatX <= 0.5f) panelNav(1, 0)
        if (y < -0.5f && panelHatY >= -0.5f) panelNav(0, -1)
        if (y > 0.5f && panelHatY <= 0.5f) panelNav(0, 1)
        panelHatX = x
        panelHatY = y
    }

    private fun activatePanelFocus() {
        pausedByTap = false        // a press of its own, not the tap that brought the controller here
        val i = panelState.focus.intValue
        /* The same press feedback a tap gets: the tile's pulse and a tick. */
        panelState.pulse(panelState.screen.value, i)
        bottomScreen?.window?.decorView?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        when (panelState.screen.value) {
            BottomPanelState.Screen.HOME ->
                panelState.quickActions.value.getOrNull(i)?.let { panelActions.onQuickAction(it) }
            BottomPanelState.Screen.CONFIRM_EXIT -> panelActions.onConfirmExit(i == 0)
            BottomPanelState.Screen.PERF, BottomPanelState.Screen.COMPANION -> {}
            else ->
                if (i == panelState.slots.value.size) panelActions.onUndoLoad()
                else panelState.slots.value.getOrNull(i)?.let { panelActions.onSlot(it.number) }
        }
    }

    private val panelActions = object : BottomPanelActions {
        /* A swipe or tab tap lands on the tab's own screen. */
        override fun onSelectTab(tab: BottomPanelState.Tab) {
            when (tab) {
                BottomPanelState.Tab.QUICK -> openPanelQuick()
                BottomPanelState.Tab.COMPANION -> openPanelScreen(BottomPanelState.Screen.COMPANION)
                BottomPanelState.Tab.PERF -> openPanelScreen(BottomPanelState.Screen.PERF)
            }
            panelState.activeSlot.value = null
        }

        override fun onQuickAction(action: QuickAction) {
            when (action) {
                /* The tap itself paused the game (onPanelTapped): that is
                 * what the tile said it would do, so do not undo it. */
                QuickAction.PAUSE          -> if (pausedByTap) showMessage("Paused") else toggleUserPause()
                QuickAction.QUICK_SAVE     -> executeQuickSave()
                QuickAction.QUICK_LOAD     -> executeQuickLoad()
                QuickAction.QUICK_SLOT     -> changeQuickSaveSlot(+1)
                QuickAction.SAVE           -> afterPulse { openPanelSlots(isSave = true) }
                QuickAction.LOAD           -> afterPulse { openPanelSlots(isSave = false) }
                QuickAction.SCREENSHOT     -> takeScreenshot()
                QuickAction.EXIT           -> afterPulse {
                    openPanelScreen(BottomPanelState.Screen.CONFIRM_EXIT) }
                QuickAction.BRIGHTNESS     -> panelState.brightnessLabel.value = cycleBrightness()
                QuickAction.RESOLUTION     -> panelState.resolutionLabel.value = cycleResolution()
                QuickAction.WIDESCREEN     -> panelState.widescreenLabel.value = toggleWidescreen()
                QuickAction.OVERLAY        -> panelState.overlayLabel.value = cycleOverlayMode()
                QuickAction.PERF_OVERLAY   -> panelState.perfLabel.value = togglePerfOverlay()
                QuickAction.MAP_CONTROLS   -> startActivity(
                    Intent(this@EmulationActivity, MappingActivity::class.java))
                QuickAction.RECORD         -> {
                    toggleRecording()
                    refreshPanelMenuLabels()
                }
                QuickAction.PLAY_RECORDING -> showPlayRecordingDialog()
                QuickAction.BENCH_SAVE     -> executeBenchSave()
            }
        }

        override fun onUndoLoad() {
            if (panelState.screen.value == BottomPanelState.Screen.LOAD_SLOTS) onBackToHome()
            executeUndoLoad()
        }

        override fun onEditQuick(editing: Boolean) {
            panelHandler.removeCallbacks(editIdleRunnable)
            if (editing) {
                /* Entered by holding a tile, before the touch counts as a tap. */
                if (hasPhysicalGamepad()) setPanelController(true)
                refreshPanelMenuLabels()
                panelHandler.postDelayed(editIdleRunnable, EDIT_IDLE_MS)
            }
            panelState.editing.value = editing
            panelState.holding.value = false
            panelState.screen.value = BottomPanelState.Screen.HOME
            panelState.tabFocus.value = false
            panelState.focus.intValue = 0
        }

        override fun onToggleQuickAction(action: QuickAction) {
            val chosen = panelState.quickActions.value
            if (action !in chosen && chosen.size >= BottomPanelState.MAX_QUICK_ACTIONS) {
                showMessage("Up to ${BottomPanelState.MAX_QUICK_ACTIONS} quick actions: " +
                            "remove one first", isError = true)
                return
            }
            saveQuickActions(if (action in chosen) chosen - action else chosen + action)
            /* Keep the highlight in range of what is left. */
            panelState.focus.intValue =
                panelState.focus.intValue.coerceAtMost(maxOf(0, panelState.tileCount() - 1))
        }

        override fun onMoveQuickAction(from: Int, to: Int) {
            val list = panelState.quickActions.value.toMutableList()
            if (from !in list.indices || to !in list.indices) return
            list.add(to, list.removeAt(from))
            saveQuickActions(list)
        }

        override fun onSlot(number: Int) = panelSlotOp(number)

        private fun saveQuickActions(list: List<QuickAction>) {
            panelState.quickActions.value = list
            prefs.edit().putString(PREF_QUICK_ACTIONS, QuickAction.encode(list)).apply()
        }

        override fun onBackToHome() {
            panelState.screen.value = BottomPanelState.Screen.HOME
            panelState.activeSlot.value = null
            panelState.slotDone.value = null
            panelState.focus.intValue = 0
        }

        override fun onToggleController() =
            setPanelController(!panelState.controllerHere.value)

        override fun onPanelTouched(): Boolean {
            panelState.touchMode.value = true
            pausedByTap = false
            /* Only a black panel eats the waking touch: a dimmed one still
             * shows its tiles, and a tap on one should press it. */
            val wasAsleep = panelState.sleep.value == BottomPanelState.Sleep.BLANK
            notePanelActivity()
            return wasAsleep
        }

        override fun onPanelTapped() {
            /* Touching the companion (turning the map) leaves the controller on the game. */
            if (hasPhysicalGamepad() &&
                panelState.screen.value != BottomPanelState.Screen.COMPANION) {
                val wasPaused = userPaused
                setPanelController(true)
                pausedByTap = userPaused && !wasPaused
            }
        }

        override fun onConfirmExit(exit: Boolean) {
            if (exit) {
                exitToLibrary()
            } else {
                openPanelQuick()
                panelState.focus.intValue =
                    panelState.quickActions.value.indexOf(QuickAction.EXIT).coerceAtLeast(0)
            }
        }
    }

    /** Refresh the menu's live labels from the settings they show. */
    private fun refreshPanelMenuLabels() {
        panelState.overlayLabel.value = overlayModeLabel()
        panelState.perfLabel.value = perfOverlayLabel()
        panelState.brightnessLabel.value = "${gameInt("brightness", 100)}%"
        panelState.resolutionLabel.value = resolutionLabel(gameInt("surface_scale", 1))
        panelState.widescreenLabel.value = widescreenLabel(isWide())
        panelState.recordingLabel.value = when {
            InputRecorder.isRecording -> "Stop recording"
            InputRecorder.isPlaying   -> "Playback active"
            else                      -> "Record input"
        }
        panelState.recordingBusy.value = InputRecorder.isPlaying
    }

    private fun openPanelQuick() {
        refreshPanelMenuLabels()
        openPanelScreen(BottomPanelState.Screen.HOME)
    }

    private fun openPanelScreen(screen: BottomPanelState.Screen) {
        panelState.screen.value = screen
        /* The exit confirmation starts on Cancel: a stray A should not leave. */
        panelState.focus.intValue =
            if (screen == BottomPanelState.Screen.CONFIRM_EXIT) 1 else 0
    }

    private fun refreshPanelSlots() {
        panelState.slots.value = slotInfos()
    }

    /**
     * Run a tile's action that opens another screen a moment later, so the
     * press pulse on the tile is seen first -- switching at once removed the
     * tile before its flash could play.  A second press in that moment is
     * ignored.
     */
    private var navPending = false
    private fun afterPulse(open: () -> Unit) {
        if (navPending) return
        navPending = true
        panelHandler.postDelayed({
            navPending = false
            if (bottomScreen != null && panelState.screen.value == BottomPanelState.Screen.HOME) open()
        }, PULSE_NAV_MS)
    }

    /** A save or load finished: a confirming buzz, or the error one. */
    private fun panelHaptic(ok: Boolean) {
        bottomScreen?.window?.decorView?.performHapticFeedback(
            if (ok) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.REJECT)
    }

    private fun openPanelSlots(isSave: Boolean) {
        refreshPanelSlots()
        panelState.activeSlot.value = null
        panelState.slotDone.value = null
        panelState.focus.intValue = 0
        panelState.screen.value = if (isSave) BottomPanelState.Screen.SAVE_SLOTS
                                  else BottomPanelState.Screen.LOAD_SLOTS
    }

    /** Same blocking-call-off-the-UI-thread shape as the top-screen picker. */
    private fun panelSlotOp(number: Int) {
        val isSave = panelState.screen.value == BottomPanelState.Screen.SAVE_SLOTS
        val slot = panelState.slots.value.firstOrNull { it.number == number } ?: return
        if (panelState.busy.value || (!isSave && !slot.occupied)) return
        panelState.busy.value = true
        panelState.activeSlot.value = number
        panelState.status.value = if (isSave) "Saving to slot $number\u2026" else "Loading slot $number\u2026"
        panelState.statusIsError.value = false
        val name = "${gameId}_slot_$number"
        Thread {
            val err = if (isSave) saveSlotState(name) else loadKeepingPlace(name)
            runOnUiThread {
                refreshUndo()
                panelState.busy.value = false
                refreshPanelSlots()
                panelHaptic(err == null)
                if (err == null) {
                    showMessage(if (isSave) "Saved to slot $number" else "Loaded slot $number")
                    if (!isSave) offerUndo("Loaded slot $number")
                    /* The slot shows a tick for a moment before the panel
                     * goes back, so the press visibly landed. */
                    panelState.slotDone.value = number
                    root.postDelayed({ panelActions.onBackToHome() }, 900)
                    /* A load means "play from here": give the controller back
                     * to the game, which restores the pause state the player
                     * had before taking it.  Left on the panel, the game
                     * stayed paused on the frame from before the load. */
                    if (!isSave && panelState.controllerHere.value) setPanelController(false)
                } else {
                    panelState.activeSlot.value = null
                    showMessage(err, isError = true)
                }
            }
        }.start()
    }

    /** Show or hide the whole performance overlay; returns the new label. */
    private fun togglePerfOverlay(): String {
        val on = !mainPrefs.getBoolean(PREF_PERF_OVERLAY, true)
        mainPrefs.edit().putBoolean(PREF_PERF_OVERLAY, on).apply()
        applyOverlaySettings()
        return perfOverlayLabel()
    }

    private fun perfOverlayLabel() =
        if (mainPrefs.getBoolean(PREF_PERF_OVERLAY, true)) "On" else "Off"

    private fun toggleFpsOverlay() {
        val showFps = !mainPrefs.getBoolean("overlay_show_fps", true)
        mainPrefs.edit().putBoolean("overlay_show_fps", showFps).apply()
        applyOverlaySettings()
    }

    private fun takeScreenshot() {
        val w = surfaceView.width
        val h = surfaceView.height
        if (w == 0 || h == 0) return
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        PixelCopy.request(surfaceView, bmp, { result ->
            if (result == PixelCopy.SUCCESS) saveScreenshot(bmp)
            else showMessage("Screenshot failed", isError = true)
        }, Handler(Looper.getMainLooper()))
    }

    private fun saveScreenshot(bmp: Bitmap) {
        val filename = "xemu_${System.currentTimeMillis()}.png"
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/xemu")
            }
            val uri = contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri?.let { u ->
                contentResolver.openOutputStream(u)?.use {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                showMessage("Screenshot saved to Pictures/xemu")
            }
        } catch (e: Exception) {
            showMessage("Screenshot failed: ${e.message}", isError = true)
        }
    }

    /** Returns the first connected physical gamepad/joystick device ID, or null. */
    private fun physicalGamepadDeviceId(): Int? =
        InputDevice.getDeviceIds().toList()
            .mapNotNull { id -> InputDevice.getDevice(id) }
            .firstOrNull { dev ->
                !dev.isVirtual &&
                (dev.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                 dev.sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)
            }?.id

    /** Drive the physical controller's own left/right rumble motors independently (API 31+). */
    private fun vibrateController(l: Int, r: Int) {
        val dev = physicalGamepadDeviceId()?.let { InputDevice.getDevice(it) } ?: return
        val vm = dev.vibratorManager
        val ids = vm.vibratorIds
        if (ids.isEmpty()) return
        val parallel = CombinedVibration.startParallel()
        var hasAny = false
        if (l > 0) {
            val amp = (l * 255 / 65535).coerceIn(1, 255)
            parallel.addVibrator(ids[0], VibrationEffect.createOneShot(150, amp))
            hasAny = true
        }
        if (ids.size >= 2 && r > 0) {
            val amp = (r * 255 / 65535).coerceIn(1, 255)
            parallel.addVibrator(ids[1], VibrationEffect.createOneShot(150, amp))
            hasAny = true
        }
        if (hasAny) vm.vibrate(parallel.combine()) else vm.cancel()
    }

    private fun cancelControllerRumble() {
        physicalGamepadDeviceId()?.let { InputDevice.getDevice(it)?.vibratorManager?.cancel() }
    }

    /**
     * In-game menu: step this game's brightness to the next choice and apply
     * it at once.  Saved as this game's setting; landing back on the global
     * value removes the override, so the game follows the global again.
     */
    private fun cycleBrightness(): String {
        val steps = GameSettings.BRIGHTNESS_STEPS
        val cur = gameInt("brightness", 100)
        val next = steps[(steps.indexOf(cur).coerceAtLeast(0) + 1) % steps.size]
        val global = mainPrefs.getInt("brightness", 100)
        GameSettings.setOverride(this, gameSettingsKey, "brightness",
                                 if (next == global) null else next.toString())
        NativeInterface.setBrightness(next)
        return "$next%"
    }

    private fun resolutionLabel(scale: Int) = "$scale\u00d7"

    /**
     * In-game menu: step the resolution scale (1x, 2x, 3x) and apply it at
     * once.  It is the global setting, for every game: a per-game one would
     * need explaining.  The surfaces are re-rendered at the new size on the
     * next frame (ui/xemu.c).
     */
    private fun cycleResolution(): String {
        val steps = GameSettings.SCALE_STEPS
        val cur = gameInt("surface_scale", 1)
        val next = steps[(steps.indexOf(cur).coerceAtLeast(0) + 1) % steps.size]
        GameSettings.setOverride(this, gameSettingsKey, "surface_scale", null)
        mainPrefs.edit().putInt("surface_scale", next).apply()
        NativeInterface.setSurfaceScale(next)
        return resolutionLabel(next)
    }

    private fun widescreenLabel(on: Boolean) = if (on) "16:9" else "4:3"

    /**
     * The in-game menu's Aspect ratio (4:3 / 16:9).  For a game Boxxy knows
     * supports widescreen (and the dashboard) it is the global Widescreen
     * setting; a widescreen mod goes in or out at once, and a game that
     * supports it natively picks the console setting up when it restarts.
     * For any other game it is the player saying this one supports it: an
     * override for this game.
     */
    private fun toggleWidescreen(): String {
        val next = !isWide()
        val support = if (isDashboard) Widescreen.Support.NATIVE
                      else Widescreen.support(this, gameSettingsKey, gameNames)
        if (support == Widescreen.Support.NONE) {
            NativeInterface.setWidescreenLive(next)
            /* Off is the default for a game not known to support it. */
            GameSettings.setOverride(this, gameSettingsKey, Widescreen.KEY,
                                     if (next) "true" else null)
        } else {
            GameSettings.setOverride(this, gameSettingsKey, Widescreen.KEY, null)
            mainPrefs.edit().putBoolean(Widescreen.KEY, next).apply()
            if (support == Widescreen.Support.MOD) modWide = next
            NativeInterface.setWidescreenLive(next)
        }
        /* The picture follows the setting only with Auto aspect; a fixed
         * aspect would leave this menu's 4:3 / 16:9 untrue. */
        if (gameInt("aspect_ratio", 1) != 1) {
            if (isDashboard) {
                GameSettings.setOverride(this, gameSettingsKey, "aspect_ratio", null)
                mainPrefs.edit().putInt("aspect_ratio", 1).apply()
            } else {
                GameSettings.setOverride(this, gameSettingsKey, "aspect_ratio",
                    if (mainPrefs.getInt("aspect_ratio", 1) == 1) null else "1")
            }
        }
        NativeInterface.setAspectRatio(effectiveAspect())
        if (!isDashboard && support != Widescreen.Support.MOD) {
            showMessage("${widescreenLabel(next)}: games switch to it when they restart")
        }
        return widescreenLabel(next)
    }

    /** The dashboard may have changed the Xbox's widescreen setting itself;
     *  keep it as the global setting, or the next launch writes Boxxy's old
     *  one back.  In a game the console flag is Boxxy's to set (a loaded save
     *  state can carry another one; that is put right natively). */
    private fun syncWidescreenSetting() {
        if (!emulationStarted || !isDashboard) return
        val live = NativeInterface.isWidescreen()
        if (live != Widescreen.global(this)) {
            Log.i("xemu-android", "widescreen changed by the Xbox: now ${if (live) "on" else "off"}")
            GameSettings.setOverride(this, gameSettingsKey, Widescreen.KEY, null)
            mainPrefs.edit().putBoolean(Widescreen.KEY, live).apply()
        }
    }

    /** Read graphics settings from main_prefs and push to native layer. */
    private fun applyGraphicsSettings() {
        NativeInterface.setAspectRatio(effectiveAspect())
        NativeInterface.setBrightness(gameInt("brightness", 100))
        NativeInterface.setFilterNearest(mainPrefs.getBoolean("filter_nearest", false))
        NativeInterface.setSurfaceScale(gameInt("surface_scale", 1))
    }

    /**
     * Read audio settings from main_prefs and push to native.  Only HRTF is
     * applied here; the voice worker count is read once when the APU starts and
     * so must be set before startEmulation().
     */
    private fun applyAudioSettings() {
        NativeInterface.setHrtf(mainPrefs.getBoolean("audio_hrtf", false))
        /* Off by default: the TSO store barriers are elided on this
         * uniprocessor guest.  Only set if the user turned the safety valve on
         * in Advanced settings. */
        NativeInterface.setAccurateMemoryOrdering(
            gameBool("accurate_mem_ordering", false))

        /* On by default; see SettingsViewModel.setFastOrderedLoads. */
        NativeInterface.setLdapr(
            gameBool("fast_ordered_loads", true))

        /* On by default; see SettingsViewModel.setFastBoot.  Must be set
         * before startEmulation(), which the surface callback runs after
         * this. */
        NativeInterface.setFastBoot(gameBool("fast_boot", true))
        NativeInterface.setAsyncShaders(gameBool("async_shaders", true))
        NativeInterface.setX87Rounding(gameBool("x87_rounding", false))
        /* Into the EEPROM before the machine reads it (qemu_init). */
        NativeInterface.setWidescreen(Widescreen.consoleFlag(this, gameSettingsKey, gameNames, isDashboard))
        Log.i("xemu-android", "game settings $gameSettingsKey: " +
              GameSettings.SPECS.joinToString { sp ->
                  sp.prefKey + "=" + (GameSettings.override(this, gameSettingsKey, sp.prefKey)
                                      ?: GameSettings.titleDefault(gameSettingsKey, sp.prefKey)
                                          ?.let { "$it(built-in)" }
                                      ?: "global") } +
              "; widescreen ${Widescreen.support(this, gameSettingsKey, gameNames)} " +
              "(names $gameNames), " +
              "flag ${Widescreen.consoleFlag(this, gameSettingsKey, gameNames, isDashboard)}, mod $modWide")
    }

    /** Read overlay settings from main_prefs and apply position + visibility. */
    private fun applyOverlaySettings() {
        val showFps       = mainPrefs.getBoolean("overlay_show_fps", true)
        val showFrametime = mainPrefs.getBoolean("overlay_show_frametime", false)
        val showMemory    = mainPrefs.getBoolean("overlay_show_memory", false)
        val showShaders   = mainPrefs.getBoolean("overlay_show_shaders", false)
        val showUsage     = mainPrefs.getBoolean("overlay_show_usage", false)

        fpsLine.visibility       = if (showFps)       View.VISIBLE else View.GONE
        frametimeLine.visibility = if (showFrametime) View.VISIBLE else View.GONE
        frameTimeGraph.visibility = if (showFrametime) View.VISIBLE else View.GONE
        pgraphLine.visibility    = if (showFrametime) View.VISIBLE else View.GONE
        memoryLine.visibility    = if (showMemory)    View.VISIBLE else View.GONE
        shadersLine.visibility   = if (showShaders)   View.VISIBLE else View.GONE
        cpuLine.visibility       = if (showUsage)     View.VISIBLE else View.GONE
        gpuLine.visibility       = if (showUsage)     View.VISIBLE else View.GONE

        /* The master switch (in-game menu) hides the whole box but keeps
         * the per-metric choices made in Settings. */
        val enabled = mainPrefs.getBoolean(PREF_PERF_OVERLAY, true)
        val anyVisible = showFps || showFrametime || showMemory || showShaders || showUsage
        overlayContainer.visibility = if (enabled && anyVisible) View.VISIBLE else View.GONE

        val position = mainPrefs.getString("overlay_position", "TOP_LEFT") ?: "TOP_LEFT"
        val gravity = when (position) {
            "TOP_RIGHT"    -> Gravity.TOP    or Gravity.END
            "BOTTOM_LEFT"  -> Gravity.BOTTOM or Gravity.START
            "BOTTOM_RIGHT" -> Gravity.BOTTOM or Gravity.END
            else           -> Gravity.TOP    or Gravity.START
        }
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            gravity,
        ).apply {
            /* Flush with the top or bottom edge, and left of the MENU pill
             * when they share a corner. */
            val margin = 16.dp
            leftMargin   = if (position.endsWith("LEFT"))     margin else 0
            rightMargin  = when {
                position == "TOP_RIGHT" && menuBtn.visibility == View.VISIBLE -> 88.dp
                position.endsWith("RIGHT") -> margin
                else -> 0
            }
        }
        /* The line stays against the edge; the graph goes on its inner side. */
        val rowIndex = if (position.startsWith("BOTTOM")) 1 else 0
        if (overlayContainer.indexOfChild(overlayRow) != rowIndex) {
            overlayContainer.removeView(overlayRow)
            overlayContainer.addView(overlayRow, rowIndex)
        }
        overlayContainer.layoutParams = lp
        placeShaderBadge()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }
}
