package com.boxxy.emulation

import android.app.Presentation
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.animation.core.Animatable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.platform.LocalView
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.offset
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.runtime.key
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.boxxy.R
import com.boxxy.companion.PanelLook
import com.boxxy.ui.theme.XemuTheme
import kotlinx.coroutines.launch

/*
 * Dual-screen mode: the second screen of a dual-screen handheld (the AYN Thor's
 * lower panel) becomes a companion panel while a game runs -- quick actions,
 * the in-game menu's settings and performance numbers -- leaving the game
 * image on the top screen alone.  Two tabs, switched by swiping (or tapping a
 * tab): the player's own set of actions, and Performance.
 *
 * Opt-in.  In single-screen mode the lower screen belongs to Android and to
 * whatever the user runs there, and this code never touches it.
 *
 * INPUT is the part that needed design:
 *
 *  - Touching the lower screen must not take the controller away from the
 *    game.  Android tracks focus per display and sends key events to the
 *    most recently touched one; with the plain launcher down there, one tap
 *    handed the controller to the launcher (confirmed by the user).  So the
 *    panel's window IS focusable -- which keeps the launcher from ever being
 *    the focused window on that display -- and forwards every key and motion
 *    event straight to EmulationActivity.  Whichever screen Android considers
 *    focused, input arrives at one routing point.
 *  - The controller can also drive the panel, on request.  The activity routes
 *    each event either to the guest or to panel navigation, depending on
 *    [BottomPanelState.controllerHere].  Handing it over pauses the game (the
 *    player is not driving it anyway); handing it back restores the pause
 *    state it had.  A tap hands it over, on a tab too; only the companion,
 *    which is used while playing, leaves it with the game.
 */

/** One tick of the numbers the top-screen performance overlay shows. */
data class PerfSnapshot(
    val fps: Float? = null,
    val worstMs: Int? = null,
    val history: IntArray = IntArray(0),
    val gpuWaitMs: Int? = null,
    val ramMb: Long? = null,
    val shaders: Int? = null,
    val vcpuPct: Int? = null,
    val nv2aPct: Int? = null,
    val gpuBusyPct: Int? = null,
    val gpuMhz: Int? = null,
)

/** Observable state of the lower-screen panel; owned by EmulationActivity. */
class BottomPanelState {
    /** The two tabs, shown as icons only (Material Symbols).  Each has a
     *  root screen; Quick has sub-screens.  (A third, Menu, held the in-game
     *  menu's settings; they are Quick actions now.) */
    enum class Tab(val title: String, @DrawableRes val icon: Int) {
        /** The running game's companion (Halo's map), when it has one: first, and opened first. */
        COMPANION("Game", R.drawable.ic_panel_map),
        QUICK("Quick actions", R.drawable.ic_panel_star),
        PERF("Performance", R.drawable.ic_panel_speed_4),
    }

    enum class Screen(val tab: Tab) {
        HOME(Tab.QUICK), SAVE_SLOTS(Tab.QUICK), LOAD_SLOTS(Tab.QUICK),
        CONFIRM_EXIT(Tab.QUICK),
        PERF(Tab.PERF),
        COMPANION(Tab.COMPANION),
    }

    /** The screen a tab opens on. */
    fun Tab.root(): Screen = Screen.values().first { it.tab == this }

    /** The running game's companion, if it has one (com.boxxy.companion). */
    val companion = mutableStateOf<com.boxxy.companion.GameCompanion?>(null)

    /** The tabs shown: the companion's first, when there is one. */
    fun tabs(): List<Tab> =
        if (companion.value != null) listOf(Tab.COMPANION, Tab.QUICK, Tab.PERF) else listOf(Tab.QUICK, Tab.PERF)

    /**
     * Idle state during play (D3).  DIM fades the panel's content; BLANK
     * draws nothing but black -- on the Thor's OLED panel black pixels are
     * unlit -- and the activity stops feeding it stats, so it does not redraw
     * either.  A touch wakes it.
     */
    enum class Sleep { AWAKE, DIM, BLANK }

    val screen = mutableStateOf(Screen.HOME)
    val sleep = mutableStateOf(Sleep.AWAKE)
    /** True while controller input drives this panel instead of the game. */
    val controllerHere = mutableStateOf(false)
    /** The controller focus is on the tab bar (D-pad up from the top row) rather than a tile. */
    val tabFocus = mutableStateOf(false)
    /** The panel was last driven by touch: no controller highlight until the
     *  controller is used here (a tap that hands it over must not light up
     *  whatever tile the highlight happens to rest on). */
    val touchMode = mutableStateOf(false)
    /** The tab bar, or the corner icons in its place, in the window: touches here only change tab. */
    var tabArea = Rect.Zero
    /** Controller highlight, an index into the current screen's tiles. */
    val focus = mutableIntStateOf(0)
    val paused = mutableStateOf(false)
    val quickSlot = mutableIntStateOf(1)
    /** What the Quick tab shows, in the player's order. */
    val quickActions = mutableStateOf(QuickAction.DEFAULTS)
    /**
     * Rearranging the Quick tab, as on a phone's home screen: entered by
     * holding a tile (or Y), the tiles wiggle with a remove badge, a tray
     * below offers the rest, and a drag moves a tile.  [holding]: the
     * controller has picked up the focused tile, so the D-pad moves it.
     */
    val editing = mutableStateOf(false)
    val holding = mutableStateOf(false)
    /** A finger is moving a tile (keeps the editor's idle timeout off). */
    val dragging = mutableStateOf(false)
    /** One-line summary shown under the Quick and Menu tabs. */
    val stats = mutableStateOf("")
    val perf = mutableStateOf(PerfSnapshot())
    val slots = mutableStateOf<List<SlotInfo>>(emptyList())
    val busy = mutableStateOf(false)
    /** NativeInterface.getUndoState(): 0 nothing to undo, 1 a load, 2 an undo.
     *  While there is, the Load screen has a row for it below the slots. */
    val undo = mutableIntStateOf(0)
    /** What was just loaded ("Loaded slot 3"), with an Undo button beside it
     *  on any tab for a few seconds (UndoBar). */
    val undoOffer = mutableStateOf<String?>(null)
    /** That bar in the window, empty when there is none: a touch on it does
     *  not bring the controller over, as the game is about to go on. */
    var undoArea = Rect.Zero
    val activeSlot = mutableStateOf<Int?>(null)
    /** The controller's A press flashes the tile it pressed, as a tap does:
     *  [pulseCount] changes on every press, for the tile at [pulseIndex] on
     *  [pulseScreen]. */
    val pulseScreen = mutableStateOf(Screen.HOME)
    val pulseIndex = mutableIntStateOf(-1)
    val pulseCount = mutableIntStateOf(0)
    fun pulse(screen: Screen, index: Int) {
        pulseScreen.value = screen; pulseIndex.intValue = index; pulseCount.intValue++
    }
    fun pulseFor(screen: Screen, index: Int) =
        if (pulseScreen.value == screen && pulseIndex.intValue == index) pulseCount.intValue else 0

    /** The slot just saved or loaded, shown with a tick until the panel goes back. */
    val slotDone = mutableStateOf<Int?>(null)
    val status = mutableStateOf<String?>(null)
    val statusIsError = mutableStateOf(false)

    /* Menu tab labels -- the in-game menu's, set by the activity. */
    val overlayLabel = mutableStateOf("")
    val perfLabel = mutableStateOf("")
    val brightnessLabel = mutableStateOf("")
    val resolutionLabel = mutableStateOf("")
    /** NativeInterface.getXboxLiveStatus(), "" while offline (no network). */
    val xboxLive = mutableStateOf("")
    val widescreenLabel = mutableStateOf("")
    val recordingLabel = mutableStateOf("Record input")
    val recordingBusy = mutableStateOf(false)
    /** "Exit to library", or "Exit game" when a frontend started the game. */
    val exitLabel = mutableStateOf("Exit to library")

    /** Tiles on the current screen; the highlight never lands past them. */
    fun tileCount(): Int = when (screen.value) {
        Screen.HOME -> quickActions.value.size +
                       (if (editing.value) QuickAction.available(quickActions.value).size else 0)
        Screen.SAVE_SLOTS -> slots.value.size
        Screen.LOAD_SLOTS -> slots.value.size + (if (undo.intValue != 0) 1 else 0)
        Screen.CONFIRM_EXIT -> 2
        Screen.PERF, Screen.COMPANION -> 0
    }

    /** Move the controller highlight within the 4-column grid. */
    fun moveFocus(dx: Int, dy: Int) {
        val rows = (tileCount() + COLUMNS - 1) / COLUMNS
        if (rows == 0) return
        val col = (focus.intValue % COLUMNS + dx).coerceIn(0, COLUMNS - 1)
        val row = (focus.intValue / COLUMNS + dy).coerceIn(0, rows - 1)
        focus.intValue = (row * COLUMNS + col).coerceAtMost(tileCount() - 1)
    }

    companion object {
        const val COLUMNS = 4

        /* Two rows of four on the Quick tab. */
        const val MAX_QUICK_ACTIONS = 8
    }
}

/**
 * Everything the Quick tab can hold, in the order the editor's tray offers
 * them.  Exit asks for confirmation (a stray tap must not leave the game).
 */
enum class QuickAction {
    PAUSE, QUICK_SAVE, QUICK_LOAD, QUICK_SLOT, SAVE, LOAD, SCREENSHOT, EXIT,
    BRIGHTNESS, RESOLUTION, WIDESCREEN, OVERLAY, PERF_OVERLAY, MAP_CONTROLS,
    RECORD, PLAY_RECORDING, BENCH_SAVE;

    companion object {
        val DEFAULTS = listOf(PAUSE, QUICK_SAVE, QUICK_LOAD, QUICK_SLOT, SAVE, LOAD, SCREENSHOT, EXIT)

        /** Stored as a comma list of names in the player's order; unknown
         *  names and repeats are skipped, so a renamed action never breaks
         *  the rest of the set. */
        fun decode(s: String?): List<QuickAction> {
            if (s == null) return DEFAULTS
            return s.split(',').mapNotNull { n -> values().firstOrNull { it.name == n } }
                .distinct().take(BottomPanelState.MAX_QUICK_ACTIONS)
        }

        fun encode(list: List<QuickAction>) = list.joinToString(",") { it.name }

        /** What the editor's tray offers: everything not on the tab. */
        fun available(chosen: List<QuickAction>) = values().filter { it !in chosen }
    }
}

/** What the panel asks the activity to do.  Touch and controller share these. */
interface BottomPanelActions {
    fun onSelectTab(tab: BottomPanelState.Tab)
    fun onQuickAction(action: QuickAction)
    fun onUndoLoad()
    /** Start or finish rearranging the Quick tab. */
    fun onEditQuick(editing: Boolean)
    /** In the editor: add (at the end) or remove one action. */
    fun onToggleQuickAction(action: QuickAction)
    /** In the editor: move the action at [from] to position [to]. */
    fun onMoveQuickAction(from: Int, to: Int)
    fun onSlot(number: Int)
    fun onBackToHome()
    fun onToggleController()
    /** Any touch on the panel.  True when it only woke the panel, in which
     *  case the gesture is swallowed rather than pressing whatever is under it. */
    fun onPanelTouched(): Boolean
    /** A tap on the panel, just before what it hits is pressed, or on a tab,
     *  just after it opens: the controller goes to the panel, unless that shows
     *  the companion.  Not a swipe to another tab. */
    fun onPanelTapped()
    /** From the exit confirmation: leave, or go back to the Quick tab. */
    fun onConfirmExit(exit: Boolean)
}

/**
 * The window on the second display.
 *
 * A Presentation is a Dialog, whose decor view has no ViewTree owners, and
 * Compose looks for them from the window root -- the same failure the
 * activity's PopupWindow overlays hit.  Borrow the activity's.
 */
class BottomScreenPresentation(
    private val activity: ComponentActivity,
    display: Display,
    private val state: BottomPanelState,
    private val actions: BottomPanelActions,
) : Presentation(activity, display) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCancelable(false)
        DisplayRate.apply(window, display)
        window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(activity)
            decor.setViewTreeViewModelStoreOwner(activity)
            decor.setViewTreeSavedStateRegistryOwner(activity)
        }
        setContentView(ComposeView(context).apply {
            /* No view focus in this window.  After a touch it is in touch
             * mode, and Android spends the first D-pad press on leaving touch
             * mode by focusing a view -- the press never arrived.  Keys reach
             * the activity through dispatchKeyEvent below, which needs no
             * focus; with nothing focusable, Android passes the press on. */
            isFocusable = false
            descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setContent { XemuTheme { PanelTheme(state.companion.value?.look) { BottomPanel(state, actions) } } }
        })
    }

    /**
     * The panel's own brightness, as a window override: the minimum while
     * blank, the system's otherwise.  Dim deliberately keeps the system's
     * brightness and only fades the content: lowering the backlight saved no
     * measurable power (FINDINGS AX) and at low drive this OLED shows a red
     * cast on its left side.
     */
    fun applySleep(sleep: BottomPanelState.Sleep) {
        val w = window ?: return
        w.attributes = w.attributes.apply {
            screenBrightness = when (sleep) {
                BottomPanelState.Sleep.AWAKE,
                BottomPanelState.Sleep.DIM   -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                BottomPanelState.Sleep.BLANK -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            }
        }
    }

    /* A touch that wakes the panel is eaten whole, DOWN through UP, so the
     * tile under the finger is not pressed by the same touch. */
    private var swallowing = false
    /* The touch so far is a tap outside the tab bar. */
    private var tap = false
    private var downX = 0f
    private var downY = 0f
    private val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowing = actions.onPanelTouched()
            tap = !swallowing && !state.tabArea.contains(Offset(event.x, event.y)) &&
                  !state.undoArea.contains(Offset(event.x, event.y))
            downX = event.x; downY = event.y
            /* Rearranging, a drag is not a swipe to another tab either. */
            if (tap && state.editing.value) actions.onPanelTapped()
        }
        if (swallowing) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL) swallowing = false
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE ->
                if (kotlin.math.hypot(event.x - downX, event.y - downY) > slop) tap = false
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tap = false
            MotionEvent.ACTION_UP -> if (tap) actions.onPanelTapped()
        }
        return super.dispatchTouchEvent(event)
    }

    /* Input that lands here because this display was touched last goes to the
     * same routing as input on the game's display.  See the file comment. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        activity.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        activity.dispatchGenericMotionEvent(event)
}

/* HorizontalPager is still experimental in this Compose version. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BottomPanel(state: BottomPanelState, actions: BottomPanelActions) {
    if (state.sleep.value == BottomPanelState.Sleep.BLANK) {
        Box(Modifier.fillMaxSize().background(Color.Black))
        return
    }
    val scheme = MaterialTheme.colorScheme
    val tabs = state.tabs()
    val current = state.screen.value.tab
    val pager = rememberPagerState(initialPage = tabs.indexOf(current).coerceAtLeast(0)) { tabs.size }

    /* The panel state says which tab is open -- a tap, the bumpers and code
     * all set it -- and the pager slides there.  Only a swipe goes the other
     * way, selecting the tab it settles on: taken from any slide, a page
     * passed on the way was selected too, and the two chased each other. */
    val dragged by pager.interactionSource.collectIsDraggedAsState()
    var swiped by remember { mutableStateOf(false) }
    LaunchedEffect(dragged) { if (dragged) swiped = true }
    LaunchedEffect(pager.settledPage) {
        val settled = tabs.getOrNull(pager.settledPage) ?: return@LaunchedEffect
        if (swiped && settled != state.screen.value.tab) actions.onSelectTab(settled)
    }
    LaunchedEffect(current) {
        swiped = false
        val i = tabs.indexOf(current)
        /* Also when it is the nearest page already: a slide this one cut
         * short may have stopped between two. */
        if (i >= 0 && (pager.currentPage != i || pager.currentPageOffsetFraction != 0f)) pager.animateScrollToPage(i)
    }
    /* Where a slide or swipe is heading, so the rest changes with the tab, not after it. */
    val shown = if (dragged || swiped) pager.targetPage else tabs.indexOf(current).coerceAtLeast(0)

    val dim = state.sleep.value == BottomPanelState.Sleep.DIM
    val here = state.controllerHere.value
    /* The bar says it instead. */
    val statusAlpha = if (state.undoOffer.value != null) 0f else statusAlpha(state)
    /* Over the companion the hints fade; elsewhere they swap with the summary. */
    val hintsFade by animateFloatAsState(if (here) 1f else 0f,
        if (current != BottomPanelState.Tab.COMPANION) snap() else tween(HINTS_MS), label = "hints")
    /* Not the snapped value: that comes a frame late, over the summary. */
    val hintsAlpha = if (current == BottomPanelState.Tab.COMPANION) hintsFade else if (here) 1f else 0f

    /* A tap can open a tab and bring the button hints at once.  The page
     * sliding away keeps the room it had, or it would shrink in full view. */
    val last = remember { LastTab(current, here) }
    if (last.tab != current) { last.tab = current; last.leftHere = last.here }
    last.here = here
    val sliding = !dragged && !swiped && pager.settledPage != tabs.indexOf(current)
    Surface(
        color = scheme.background,
        /* While the controller drives the panel, a frame round the whole screen says so. */
        border = if (here) BorderStroke(2.dp, scheme.primary) else null,
        modifier = Modifier.fillMaxSize(),
    ) {
        val look = state.companion.value?.look
        Box(Modifier.fillMaxSize().alpha(if (dim) 0.5f else 1f)) {
            Column(if (look == null) Modifier.padding(horizontal = 20.dp, vertical = 12.dp) else Modifier) {
                /* A game with a view of its own has none of this: its pages fill the screen,
                 * and the way between them is in the corner (CornerTabs). */
                if (look == null) {
                    if (state.xboxLive.value.isNotEmpty()) XboxLiveLine(state.xboxLive.value)
                    if (state.editing.value) EditHeader(state, actions)
                    else TabRow(
                        selectedTabIndex = shown,
                        containerColor = scheme.background,
                        modifier = Modifier.padding(top = 4.dp)
                            .onGloballyPositioned { state.tabArea = it.boundsInWindow() },
                    ) {
                        tabs.forEachIndexed { i, t ->
                            Tab(
                                selected = shown == i,
                                onClick = { tabTapped(t, state, actions) },
                                icon = { Icon(painterResource(t.icon), contentDescription = t.title,
                                              modifier = Modifier.size(28.dp)) },
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                Box(Modifier.weight(1f).fillMaxWidth()) {
                    HorizontalPager(
                        state = pager,
                        /* A drag moves a tile in the editor, and turns the companion's map.
                         * By the open tab, not [shown]: that would end a swipe on its way there. */
                        userScrollEnabled = !state.editing.value && current != BottomPanelState.Tab.COMPANION,
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier.fillMaxSize(),
                    ) { page ->
                        val tab = tabs[page]
                        /* The page for the current tab shows its current screen; a
                         * neighbour seen mid-swipe shows its root. */
                        val screen = if (tab == state.screen.value.tab) state.screen.value
                                     else when (tab) {
                                         BottomPanelState.Tab.QUICK -> BottomPanelState.Screen.HOME
                                         BottomPanelState.Tab.PERF -> BottomPanelState.Screen.PERF
                                         BottomPanelState.Tab.COMPANION -> BottomPanelState.Screen.COMPANION
                                     }
                        if (screen == BottomPanelState.Screen.COMPANION) {
                            state.companion.value?.Content(CORNER_TAB * (tabs.size - 1), HINTS_ROOM * hintsFade)
                        } else {
                            PanelPage(state, actions, screen, titled = look != null,
                                      hints = if (sliding && tab != current) last.leftHere else here,
                                      statusAlpha = statusAlpha)
                        }
                    }
                    /* One for all tabs, so that they change with the tab rather than slide. */
                    if (hintsAlpha > 0f && (!sliding || last.leftHere)) {
                        Box(Modifier.align(Alignment.BottomStart).alpha(hintsAlpha)
                                .then(if (look != null) Modifier.padding(PAGE_PADDING) else Modifier)) {
                            ControllerHints(state)
                        }
                    }
                }
            }
            if (look != null && !state.editing.value) {
                CornerTabs(state, actions, tabs, shown, Modifier.align(Alignment.TopEnd))
            }
            /* Over a game's view, above what it keeps along the bottom (Halo's ammo and shield). */
            UndoBar(state, actions, Modifier.align(Alignment.BottomCenter).padding(
                start = 20.dp, end = 20.dp,
                bottom = if (current == BottomPanelState.Tab.COMPANION) 88.dp else 40.dp))
        }
    }
}

/** A tab tapped: opened, and the controller handed over as for any tap (onPanelTapped). */
private fun tabTapped(t: BottomPanelState.Tab, state: BottomPanelState, actions: BottomPanelActions) {
    if (t != state.screen.value.tab) actions.onSelectTab(t)
    actions.onPanelTapped()
}

/**
 * The tabs of a game with a view of its own: small icons in the corner, over
 * the page.  Each keeps its place, and the game's own is hidden while its view
 * is open, so that only the ways out of it lie over it.
 */
@Composable
private fun CornerTabs(state: BottomPanelState, actions: BottomPanelActions, tabs: List<BottomPanelState.Tab>,
                       shown: Int, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val companion = state.companion.value ?: return
    Row(modifier.padding(top = 4.dp, end = 12.dp).onGloballyPositioned { state.tabArea = it.boundsInWindow() }) {
        tabs.forEachIndexed { i, t ->
            val game = t == BottomPanelState.Tab.COMPANION
            val on = shown == i
            val alpha by animateFloatAsState(if (!on) 0.6f else if (game) 0f else 1f, tween(HINTS_MS), label = "tab")
            IconButton(onClick = { tabTapped(t, state, actions) }, enabled = !(on && game),
                       modifier = Modifier.size(CORNER_TAB)) {
                Icon(painterResource(if (game) companion.tabIcon else t.icon),
                     contentDescription = if (game) companion.tabTitle else t.title,
                     tint = scheme.primary, modifier = Modifier.size(26.dp).alpha(alpha))
            }
        }
    }
}

/** One page other than the game's view: its content, and below it the status line and the summary. */
@Composable
private fun PanelPage(state: BottomPanelState, actions: BottomPanelActions, screen: BottomPanelState.Screen,
                      titled: Boolean, hints: Boolean, statusAlpha: Float) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().then(if (titled) Modifier.padding(PAGE_PADDING) else Modifier)) {
        if (titled) {
            /* In line with the corner icons.  A sub-screen's header is its title. */
            val root = screen == state.run { screen.tab.root() }
            if (state.editing.value) EditHeader(state, actions)
            else if (root) PageTitle(screen.tab.title)
            if (root) Spacer(Modifier.height(8.dp))
        }
        Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (screen) {
                BottomPanelState.Screen.HOME ->
                    if (state.editing.value) EditQuick(state, actions)
                    else HomeGrid(state, actions)
                BottomPanelState.Screen.CONFIRM_EXIT -> ConfirmExit(state, actions)
                BottomPanelState.Screen.PERF -> PerfView(state.perf.value)
                else -> SlotGrid(state, actions)
            }
        }
        if (titled && screen == BottomPanelState.Screen.HOME && !state.editing.value &&
            state.xboxLive.value.isNotEmpty()) XboxLiveLine(state.xboxLive.value, inset = 0.dp)
        StatusLine(state, if (state.editing.value) 0f else statusAlpha)
        if (hints) {
            /* Room for the hints, which are drawn over the pages. */
            Box(Modifier.alpha(0f).clearAndSetSemantics {}) { ControllerHints(state) }
        } else if (screen.tab == BottomPanelState.Tab.QUICK && !state.editing.value) {
            /* The Performance tab shows all of it; elsewhere, the summary. */
            Text(
                state.stats.value,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onBackground.copy(alpha = 0.6f),
            )
        }
    }
}

@Composable
private fun PageTitle(title: String) {
    Box(Modifier.height(TITLE_HEIGHT), contentAlignment = Alignment.CenterStart) {
        Text(cased(title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    }
}

/** The running game's look over the app's theme; none, the app's own. */
@Composable
private fun PanelTheme(look: PanelLook?, content: @Composable () -> Unit) {
    if (look == null) { content(); return }
    val base = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    /* The game's lettering, in the app's sizes. */
    fun TextStyle.inLook(spacing: Float) = copy(fontFamily = look.text.fontFamily, fontWeight = look.text.fontWeight,
                                                letterSpacing = look.text.letterSpacing * spacing)
    MaterialTheme(
        colorScheme = base.copy(
            primary = look.accent, onPrimary = look.background,
            background = look.background, onBackground = look.ink,
            surface = look.background, onSurface = look.ink,
            surfaceVariant = look.accent.copy(alpha = 0.35f).compositeOver(look.background), onSurfaceVariant = look.ink,
            secondaryContainer = look.accent.copy(alpha = 0.25f).compositeOver(look.background),
            onSecondaryContainer = look.ink,
            outline = look.accent.copy(alpha = 0.7f).compositeOver(look.background),
        ),
        typography = type.copy(
            titleMedium = type.titleMedium.inLook(1f),
            titleSmall = type.titleSmall.copy(fontSize = 12.sp).inLook(0.3f),
            bodyMedium = type.bodyMedium.inLook(0.25f),
            labelMedium = type.labelMedium.inLook(0.35f),
            labelSmall = type.labelSmall.inLook(0.35f),
        ),
        shapes = MaterialTheme.shapes.copy(small = RoundedCornerShape(4.dp), medium = RoundedCornerShape(5.dp)),
    ) { CompositionLocalProvider(LocalCaps provides look.caps, LocalInLook provides true, content = content) }
}

/** The running game writes its screens in capitals. */
private val LocalCaps = staticCompositionLocalOf { false }

/** The panel wears the running game's look. */
private val LocalInLook = staticCompositionLocalOf { false }

@Composable
private fun cased(s: String) = if (LocalCaps.current) s.uppercase() else s

private val CORNER_TAB = 48.dp
private val TITLE_HEIGHT = 40.dp
private val PAGE_PADDING = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 12.dp)
/** What the controller hints take at the bottom of the game's view. */
private val HINTS_ROOM = 24.dp

private const val HINTS_MS = 250

/** The tab last drawn, whether the controller was on the panel then, and
 *  whether it was when the tab before it was left. */
private class LastTab(var tab: BottomPanelState.Tab, var here: Boolean) {
    var leftHere = here
}

/**
 * The panel's one-line status ("Loaded slot 3", errors...).  It fades out a few seconds after
 * it appears -- 3 s, or 5 s for an error -- but stays while an operation is still running
 * ("Loading slot 3\u2026"), until its result replaces it.
 */
@Composable
private fun StatusLine(state: BottomPanelState, alpha: Float) {
    val scheme = MaterialTheme.colorScheme
    Text(
        state.status.value ?: " ",
        style = MaterialTheme.typography.bodyMedium,
        color = if (state.statusIsError.value) scheme.error else scheme.onBackground,
        modifier = Modifier.alpha(alpha),
    )
}

/** How visible the status is.  Kept outside the pages, so that opening a tab does not show an old one again. */
@Composable
private fun statusAlpha(state: BottomPanelState): Float {
    val text = state.status.value
    val busy = state.busy.value
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(text, busy) {
        shown = text != null
        if (text != null && !busy) {
            delay(if (state.statusIsError.value) 5000L else 3000L)
            shown = false
        }
    }
    val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(durationMillis = 400), label = "status")
    return alpha
}

/**
 * Console-style hints while the controller drives the panel: A, B, the
 * bumpers for tabs and Y to rearrange; in the editor, what A does where the
 * highlight is.
 */
@Composable
private fun ControllerHints(state: BottomPanelState) {
    val scheme = MaterialTheme.colorScheme
    val dim = scheme.onBackground.copy(alpha = 0.75f)
    val hints: List<Pair<List<String>, String>> = when {
        !state.editing.value -> buildList {
            add(listOf("A") to "Choose"); add(listOf("B") to "Back")
            add(listOf("L1", "R1") to "Tabs")
            if (state.screen.value == BottomPanelState.Screen.HOME) add(listOf("Y") to "Rearrange")
        }
        state.holding.value -> listOf(listOf("D-pad") to "Move", listOf("A") to "Drop")
        state.focus.intValue < state.quickActions.value.size ->
            listOf(listOf("A") to "Pick up", listOf("X") to "Remove", listOf("Y") to "Done")
        else -> listOf(listOf("A") to "Add", listOf("Y") to "Done")
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
        hints.forEachIndexed { i, (keys, label) ->
            if (i > 0) Spacer(Modifier.width(16.dp))
            KeyChips(keys); Text(" $label", style = MaterialTheme.typography.labelMedium, color = dim)
        }
    }
}

/** Button names drawn as key caps: single letters round, longer names as pills, joined by " ". */
@Composable
private fun KeyChips(keys: List<String>) {
    val scheme = MaterialTheme.colorScheme
    val ink = scheme.onBackground.copy(alpha = 0.9f)
    Row(verticalAlignment = Alignment.CenterVertically) {
        keys.forEachIndexed { i, k ->
            if (i > 0) Spacer(Modifier.width(4.dp))
            Surface(
                shape = if (k.length == 1) CircleShape else RoundedCornerShape(50),
                color = Color.Transparent,
                border = BorderStroke(1.dp, ink),
            ) {
                Text(k, style = MaterialTheme.typography.labelSmall, color = ink,
                     modifier = Modifier.padding(horizontal = if (k.length == 1) 6.dp else 7.dp, vertical = 1.dp))
            }
        }
    }
}

@Composable
private fun XboxLiveLine(status: String, inset: Dp = 16.dp) {
    val parts = status.split('\t')
    val state = parts.getOrElse(0) { "" }
    val who = parts.getOrElse(1) { "" }
    val accounts = parts.getOrElse(2) { "0" }.toIntOrNull() ?: 0
    val scheme = MaterialTheme.colorScheme
    val (dot, label) = when {
        state == "online" -> Color(0xFF6CC24A) to "Connected"
        state == "connecting" -> Color(0xFFFFB300) to "Signing in\u2026"
        state.startsWith("error") -> scheme.error to "Sign-in refused"
        /* The game isn't online: most never are, so this is no fault. */
        else -> scheme.onBackground.copy(alpha = 0.35f) to
            if (who.isNotEmpty()) "Account ready" else ""
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = inset, end = inset, top = 6.dp),
    ) {
        Canvas(Modifier.size(10.dp)) { drawCircle(dot) }
        Spacer(Modifier.width(10.dp))
        Text(
            "Insignia",
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onBackground.copy(alpha = 0.65f),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            when {
                who.isNotEmpty() -> who
                accounts == 0 -> "No account"
                else -> ""
            },
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (state == "online") dot else scheme.onBackground.copy(alpha = 0.65f),
        )
    }
}

/** Tile text for an action, with its live state (slot, pause, overlay). */
private fun quickLabel(state: BottomPanelState, a: QuickAction): String {
    val slot = state.quickSlot.intValue
    return when (a) {
        QuickAction.PAUSE -> if (state.paused.value) "Resume" else "Pause"
        QuickAction.QUICK_SAVE -> "Quick save\nslot $slot"
        QuickAction.QUICK_LOAD -> "Quick load\nslot $slot"
        QuickAction.QUICK_SLOT -> "Quick slot\n$slot  \u25b8"
        QuickAction.SAVE -> "Save\u2026"
        QuickAction.LOAD -> "Load\u2026"
        QuickAction.SCREENSHOT -> "Screenshot"
        QuickAction.EXIT -> state.exitLabel.value
        QuickAction.BRIGHTNESS -> "Brightness\n${state.brightnessLabel.value}"
        QuickAction.RESOLUTION -> "Resolution\n${state.resolutionLabel.value}"
        QuickAction.WIDESCREEN -> "Aspect ratio\n${state.widescreenLabel.value}"
        QuickAction.OVERLAY -> "Touch controls\n${state.overlayLabel.value}"
        QuickAction.PERF_OVERLAY -> "Performance\n${state.perfLabel.value}"
        QuickAction.MAP_CONTROLS -> "Map controls"
        QuickAction.RECORD -> state.recordingLabel.value
        QuickAction.PLAY_RECORDING -> "Play recording"
        QuickAction.BENCH_SAVE -> "Benchmark\nsave"
    }
}

private fun quickEnabled(state: BottomPanelState, a: QuickAction) =
    !state.busy.value && !(a == QuickAction.RECORD && state.recordingBusy.value)

/** The player's actions.  Holding any tile starts rearranging them. */
@Composable
private fun HomeGrid(state: BottomPanelState, actions: BottomPanelActions) {
    val chosen = state.quickActions.value
    if (chosen.isEmpty()) {
        /* Everything removed: nothing left to hold, so offer the way back. */
        TextButton(onClick = { actions.onEditQuick(true) }) { Text("Add quick actions") }
        return
    }
    TileGrid(
        count = chosen.size,
        focus = focusFor(state, BottomPanelState.Screen.HOME),
    ) { index, focused ->
        val a = chosen[index]
        PanelTile(
            label = quickLabel(state, a),
            focused = focused,
            enabled = quickEnabled(state, a),
            onClick = { actions.onQuickAction(a) },
            onLongClick = { actions.onEditQuick(true) },
            pulse = state.pulseFor(BottomPanelState.Screen.HOME, index),
        )
    }
}

/** Replaces the tab bar while rearranging. */
@Composable
private fun EditHeader(state: BottomPanelState, actions: BottomPanelActions) {
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 4.dp)) {
        Text(
            cased("Drag to rearrange"),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        FilledTonalButton(onClick = { actions.onEditQuick(false) }) { Text("Done") }
    }
}

/**
 * Rearranging the Quick tab, the way a phone's home screen does it: the
 * tiles wiggle, each has a remove badge, and a drag moves one -- the others
 * slide out of its way as it passes over their places.  Below, a tray of
 * everything not on the tab; a tap adds one at the end.
 *
 * The controller works the same grid: the highlight runs over the tiles and
 * on into the tray (see EmulationActivity.editNav).
 */
@Composable
private fun EditQuick(state: BottomPanelState, actions: BottomPanelActions) {
    val chosen = state.quickActions.value
    val tray = QuickAction.available(chosen)
    val focus = focusFor(state, BottomPanelState.Screen.HOME)
    val cols = BottomPanelState.COLUMNS
    val gap = 10.dp
    val tileHeight = 88.dp
    val rows = BottomPanelState.MAX_QUICK_ACTIONS / cols
    val density = LocalDensity.current

    val wiggle = rememberInfiniteTransition(label = "wiggle")
    val angle by wiggle.animateFloat(
        initialValue = -1.2f, targetValue = 1.2f,
        animationSpec = infiniteRepeatable(tween(140), RepeatMode.Reverse), label = "angle",
    )

    /* Room for the remove badges, which sit over the tiles' corners. */
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp)) {
        val tileWidth = (maxWidth - gap * (cols - 1)) / cols
        val wPx = with(density) { tileWidth.toPx() }
        val hPx = with(density) { tileHeight.toPx() }
        val gPx = with(density) { gap.toPx() }
        fun slot(i: Int) = Offset((i % cols) * (wPx + gPx), (i / cols) * (hPx + gPx))

        var dragged by remember { mutableStateOf<QuickAction?>(null) }
        var dragPos by remember { mutableStateOf(Offset.Zero) }

        Box(Modifier.fillMaxWidth().height(tileHeight * rows + gap * (rows - 1))) {
            chosen.forEachIndexed { index, a ->
                key(a) {
                    val isDragged = dragged == a
                    val lifted = isDragged || (state.holding.value && index == focus)
                    val settled by animateOffsetAsState(slot(index), tween(180), label = "slot")
                    val pos = if (isDragged) dragPos else settled
                    val phase = if (index % 2 == 0) 1f else -1f
                    Box(
                        Modifier
                            .offset { IntOffset(pos.x.roundToInt(), pos.y.roundToInt()) }
                            .size(tileWidth, tileHeight)
                            .zIndex(if (lifted) 1f else 0f)
                            .graphicsLayer {
                                rotationZ = if (lifted) 0f else angle * phase
                                val sc = if (lifted) 1.08f else 1f
                                scaleX = sc; scaleY = sc
                            }
                            .pointerInput(a) {
                                detectDragGestures(
                                    onDragStart = {
                                        state.dragging.value = true
                                        dragged = a
                                        dragPos = slot(state.quickActions.value.indexOf(a))
                                    },
                                    onDrag = { change, delta ->
                                        change.consume()
                                        dragPos += delta
                                        val now = state.quickActions.value
                                        val c = dragPos + Offset(wPx / 2, hPx / 2)
                                        val col = (c.x / (wPx + gPx)).toInt().coerceIn(0, cols - 1)
                                        val row = (c.y / (hPx + gPx)).toInt().coerceIn(0, rows - 1)
                                        val to = (row * cols + col).coerceAtMost(now.size - 1)
                                        val from = now.indexOf(a)
                                        if (from >= 0 && to != from) actions.onMoveQuickAction(from, to)
                                    },
                                    onDragEnd = { dragged = null; state.dragging.value = false },
                                    onDragCancel = { dragged = null; state.dragging.value = false },
                                )
                            },
                    ) {
                        PanelTile(
                            label = quickLabel(state, a),
                            focused = index == focus,
                            enabled = true,
                            onClick = null,
                        )
                        RemoveBadge(Modifier.align(Alignment.TopStart)) {
                            actions.onToggleQuickAction(a)
                        }
                    }
                }
            }
        }

        Column(Modifier.padding(top = tileHeight * rows + gap * rows)) {
            Text(
                if (tray.isEmpty()) "Everything is on the tab"
                else "Add  \u00b7  ${chosen.size} of ${BottomPanelState.MAX_QUICK_ACTIONS}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                modifier = Modifier.padding(bottom = 6.dp),
            )
            val row = rememberLazyListState()
            val trayFocus = if (focus >= chosen.size) focus - chosen.size else -1
            LaunchedEffect(trayFocus) { if (trayFocus >= 0) row.animateScrollToItem(trayFocus) }
            LazyRow(state = row, horizontalArrangement = Arrangement.spacedBy(gap)) {
                items(tray.size, key = { tray[it].name }) { i ->
                    val a = tray[i]
                    Box(Modifier.size(tileWidth, 64.dp)) {
                        PanelTile(
                            label = "+  " + quickLabel(state, a).replace('\n', ' '),
                            focused = i == trayFocus,
                            enabled = true,
                            dim = chosen.size >= BottomPanelState.MAX_QUICK_ACTIONS,
                            onClick = { actions.onToggleQuickAction(a) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoveBadge(modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.offset(x = (-8).dp, y = (-8).dp).size(24.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text("\u2212", color = MaterialTheme.colorScheme.onError,
                 style = MaterialTheme.typography.titleMedium)
        }
    }
}


/** The highlight is shown only on the screen the controller is actually on. */
private fun focusFor(state: BottomPanelState, screen: BottomPanelState.Screen): Int =
    if (state.controllerHere.value && !state.touchMode.value && !state.tabFocus.value &&
        state.screen.value == screen) state.focus.intValue
    else -1

@Composable
private fun SlotGrid(state: BottomPanelState, actions: BottomPanelActions) {
    val isSave = state.screen.value == BottomPanelState.Screen.SAVE_SLOTS
    SubScreenHeader(if (isSave) "Save state" else "Load state",
                    enabled = !state.busy.value, onBack = actions::onBackToHome)
    val slots = state.slots.value
    TileGrid(
        count = slots.size,
        focus = focusFor(state, state.screen.value),
    ) { index, focused ->
        val s = slots[index]
        val usable = isSave || s.occupied
        val working = state.busy.value && state.activeSlot.value == s.number
        val done = state.slotDone.value == s.number
        PanelTile(
            label = "Slot ${s.number}\n" + when {
                done && isSave                -> "\u2713 Saved"
                done                          -> "\u2713 Loaded"
                working && isSave             -> "Saving\u2026"
                working                       -> "Loading\u2026"
                !s.occupied                   -> "Empty"
                s.savedAt != null && isSave   -> "Overwrite\n" + slotAge(s.savedAt)
                s.savedAt != null             -> slotAge(s.savedAt)
                isSave                        -> "Overwrite"
                else                          -> "Saved"
            },
            image = rememberSlotThumb(s),
            focused = focused,
            active = state.activeSlot.value == s.number || done,
            enabled = usable && !state.busy.value && state.slotDone.value == null,
            dim = !usable,
            onClick = { actions.onSlot(s.number) },
            pulse = state.pulseFor(state.screen.value, index),
        )
    }
    if (!isSave && state.undo.intValue != 0) {
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(52.dp)) {
            PanelTile(
                label = if (state.undo.intValue == 2) "Redo last load" else "Undo last load",
                focused = focusFor(state, state.screen.value) == slots.size,
                enabled = !state.busy.value && state.slotDone.value == null,
                onClick = { actions.onUndoLoad() },
                pulse = state.pulseFor(state.screen.value, slots.size),
            )
        }
    }
}

/**
 * After a load, on whichever tab is open: what was loaded, and the way back.
 * Touch only -- the controller is back in the game by then; for it, and once
 * this has gone, the Load screen has the same.
 */
@Composable
private fun UndoBar(state: BottomPanelState, actions: BottomPanelActions, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val offer = state.undoOffer.value
    val shown = offer != null && !state.editing.value &&
                state.screen.value != BottomPanelState.Screen.LOAD_SLOTS
    val alpha by animateFloatAsState(if (shown) 1f else 0f, tween(HINTS_MS), label = "undo")
    /* What it says stays while it fades out. */
    var text by remember { mutableStateOf("") }
    var redo by remember { mutableStateOf(false) }
    if (shown) { text = offer.orEmpty(); redo = state.undo.intValue == 2 }
    if (!shown) state.undoArea = Rect.Zero
    if (alpha == 0f) return
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = scheme.surfaceVariant,
        contentColor = scheme.onSurfaceVariant,
        border = BorderStroke(1.dp, scheme.outline.copy(alpha = 0.5f)),
        modifier = modifier.fillMaxWidth().alpha(alpha)
            .onGloballyPositioned { state.undoArea = if (shown) it.boundsInWindow() else Rect.Zero },
    ) {
        Row(Modifier.padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { actions.onUndoLoad() }, enabled = shown) {
                Text(cased(if (redo) "Redo" else "Undo"), style = MaterialTheme.typography.titleMedium,
                     color = scheme.primary)
            }
        }
    }
}

/** Header row for a sub-screen: its title and the way back. */
@Composable
private fun SubScreenHeader(
    title: String,
    enabled: Boolean = true,
    onBack: () -> Unit,
) {
    /* Back at the top left, as an arrow -- where Android (and Boxxy's own
     * Settings) put it; a "Back" word at the right did not read as a button. */
    val inLook = LocalInLook.current      // then level with the corner icons, the arrow itself at the margin
    Row(if (inLook) Modifier.height(TITLE_HEIGHT) else Modifier, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, enabled = enabled, modifier = if (inLook) Modifier.offset(x = (-12).dp) else Modifier) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
        }
        Text(
            cased(title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f).then(if (inLook) Modifier.offset(x = (-12).dp) else Modifier),
        )
    }
    Spacer(Modifier.height(if (inLook) 8.dp else 4.dp))
}

@Composable
private fun ConfirmExit(state: BottomPanelState, actions: BottomPanelActions) {
    SubScreenHeader("${state.exitLabel.value}?", onBack = { actions.onConfirmExit(false) })
    Text(
        "Your place is kept for Quick resume. Save to a slot to keep it longer.",
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(bottom = 10.dp),
    )
    val labels = listOf("Exit", "Cancel")
    TileGrid(
        count = labels.size,
        focus = focusFor(state, BottomPanelState.Screen.CONFIRM_EXIT),
    ) { index, focused ->
        PanelTile(
            label = labels[index],
            focused = focused,
            enabled = true,
            onClick = { actions.onConfirmExit(index == 0) },
            pulse = state.pulseFor(BottomPanelState.Screen.CONFIRM_EXIT, index),
        )
    }
}

/** The performance overlay's numbers, large enough to read at a glance. */
@Composable
private fun PerfView(p: PerfSnapshot) {
    val cells = listOf(
        "FPS" to (p.fps?.let { "%.1f".format(it) } ?: "--"),
        "Worst frame" to (p.worstMs?.let { "$it ms" } ?: "--"),
        "CPU x86" to (p.vcpuPct?.let { "$it%" } ?: "--"),
        "CPU NV2A" to (p.nv2aPct?.let { "$it%" } ?: "--"),
        "GPU" to (p.gpuBusyPct?.let { b -> "$b%" + (p.gpuMhz?.let { " @ $it" } ?: "") }
                  ?: "n/a"),
        "GPU wait" to (p.gpuWaitMs?.let { "$it ms" } ?: "--"),
        "RAM" to (p.ramMb?.let { "$it MB" } ?: "--"),
        "Shaders" to (p.shaders?.toString() ?: "--"),
    )
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (row in cells.chunked(4)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, value) in row) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = scheme.surfaceVariant.copy(alpha = 0.30f),
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Text(cased(label), style = MaterialTheme.typography.labelSmall,
                                 color = scheme.onSurface.copy(alpha = 0.65f))
                            Text(value, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
        FrameTimeGraph(p.history, modifier = Modifier.fillMaxWidth().height(96.dp))
    }
}

/*
 * Frame times, as the top overlay draws them: deliberately not themed.  Blue
 * is a frame inside the 33.3 ms budget, red one that missed it, and the
 * yellow dashed line is the budget itself -- colour carrying meaning, which the
 * app's accent colour must not overwrite.  Scale 0-100 ms.
 */
@Composable
private fun FrameTimeGraph(samples: IntArray, modifier: Modifier) {
    val ok = Color(0xEB78DCFF)
    val miss = Color(0xEBFF6E6E)
    val target = Color(0x96FFDC00)
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.30f),
        modifier = modifier,
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(6.dp)) {
            fun y(ms: Int) = size.height - (ms.coerceIn(0, 100) / 100f * size.height)
            drawLine(target, Offset(0f, y(33)), Offset(size.width, y(33)),
                     strokeWidth = 2f,
                     pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f)))
            if (samples.size < 2) return@Canvas
            val step = size.width / (samples.size - 1)
            for (i in 1 until samples.size) {
                val a = Offset((i - 1) * step, y(samples[i - 1]))
                val b = Offset(i * step, y(samples[i]))
                drawLine(if (samples[i] > 34) miss else ok, a, b, strokeWidth = 3f)
            }
        }
    }
}

/**
 * Up to four equal tiles per row.  A short row is centred rather than
 * left-aligned, so two tiles under a row of four sit in the middle.
 */
@Composable
private fun TileGrid(
    count: Int,
    focus: Int,
    tileHeight: Dp = 104.dp,
    tile: @Composable (index: Int, focused: Boolean) -> Unit,
) {
    val gap = 10.dp
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val tileWidth = (maxWidth - gap * (BottomPanelState.COLUMNS - 1)) /
                        BottomPanelState.COLUMNS
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (row in 0 until (count + BottomPanelState.COLUMNS - 1) / BottomPanelState.COLUMNS) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
                    modifier = Modifier.fillMaxWidth().height(tileHeight),
                ) {
                    val first = row * BottomPanelState.COLUMNS
                    for (i in first until minOf(first + BottomPanelState.COLUMNS, count)) {
                        Box(modifier = Modifier.width(tileWidth).fillMaxHeight()) {
                            tile(i, i == focus)
                        }
                    }
                }
            }
        }
    }
}

/** [onClick] null: a tile that only shows (the editor handles touches itself). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelTile(
    label: String,
    focused: Boolean,
    enabled: Boolean,
    onClick: (() -> Unit)?,
    active: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    dim: Boolean = false,
    @DrawableRes icon: Int? = null,
    /** Fills the tile behind the label, under a scrim so the text reads. */
    image: ImageBitmap? = null,
    /** Changes when the controller presses this tile: play the press pulse. */
    pulse: Int = 0,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    /* A press sinks the tile a little and ticks the haptics, so a tap is
     * felt, not only read in the status line afterwards. */
    val view = LocalView.current
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val sink by animateFloatAsState(if (pressed) 0.94f else 1f, tween(90), label = "press")
    /* The pulse: however short the tap, the tile dips once and flashes the
     * accent colour, all over in ~250 ms -- the held-down sink alone was over
     * before a quick tap could show it.  No spring: a bounce read as slow. */
    val flash = remember { Animatable(0f) }
    val bump = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    fun playPulse() {
        scope.launch {
            launch {
                bump.snapTo(0.94f)
                bump.animateTo(1f, tween(160))
            }
            flash.snapTo(1f)
            flash.animateTo(0f, tween(250))
        }
    }
    var seenPulse by remember { mutableIntStateOf(pulse) }
    LaunchedEffect(pulse) { if (pulse != seenPulse) { seenPulse = pulse; playPulse() } }
    Surface(
        shape = shape,
        color = when {
            active  -> scheme.primary.copy(alpha = 0.30f)
            focused -> scheme.primary.copy(alpha = 0.16f)
            else    -> scheme.surfaceVariant.copy(alpha = 0.30f)
        },
        /* The controller highlight is a heavier border, so it reads even over
         * the "active" fill of a slot that is being written. */
        border = when {
            focused -> BorderStroke(3.dp, scheme.primary)
            /* The fill is hidden under a slot's picture; the border is not. */
            active  -> BorderStroke(2.dp, scheme.primary)
            dim     -> BorderStroke(1.dp, scheme.outline.copy(alpha = 0.2f))
            flash.value > 0.02f -> BorderStroke(2.dp, scheme.primary.copy(alpha = flash.value))
            else    -> BorderStroke(1.dp, scheme.outline.copy(alpha = 0.5f))
        },
        modifier = Modifier.fillMaxSize()
            .graphicsLayer { val k = sink * bump.value; scaleX = k; scaleY = k }
            .clip(shape).then(
            if (onClick != null)
                Modifier.combinedClickable(
                    interactionSource = press,
                    indication = LocalIndication.current,
                    enabled = enabled,
                    onClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        playPulse()
                        onClick()
                    },
                    onLongClick = onLongClick?.let { lc -> {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        lc()
                    } },
                )
            else Modifier),
    ) {
        if (image != null) {
            Box(Modifier.fillMaxSize()) {
                Image(image, contentDescription = null, contentScale = ContentScale.Crop,
                      alpha = if (dim) 0.4f else 1f, modifier = Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)))
            }
        }
        if (flash.value > 0f) {
            Box(Modifier.fillMaxSize().background(scheme.primary.copy(alpha = 0.40f * flash.value)))
        }
        Column(
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxSize(),
        ) {
            if (icon != null) {
                Icon(painterResource(icon), contentDescription = null,
                     modifier = Modifier.size(28.dp).padding(bottom = 4.dp))
            }
            Text(
                cased(label),
                style = MaterialTheme.typography.titleSmall,
                textAlign = TextAlign.Center,
                color = scheme.onSurface.copy(alpha = if (dim) 0.45f else 1f),
            )
        }
    }
}
