package com.boxxy.library

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.boxxy.ui.theme.XemuTheme

/**
 * Dual-screen library (OPEN-WORK D5): the selected game's showcase fills the
 * top screen (the activity) and the card list goes on the lower touchscreen,
 * in this window -- the same shape as the in-game panel
 * (emulation/DualScreen.kt).  The library activity stays where it is, so how
 * Android groups the library and a running game into tasks is unchanged; the
 * window is dismissed whenever the library stops (a game starting, the app
 * going to the background) and shown again when it returns.
 *
 * Controller input arrives at whichever display was touched last; the
 * activity forwards it here ([forwardKey]), so the D-pad always drives the
 * list.  Either way it lands in [dispatchKeyEvent], which never lets a
 * navigation key fall through to the top screen: with no card focused yet
 * (a fresh launch shows the selected card highlighted but unfocused), the
 * first press focuses that card and then acts, so A launches the game the
 * border is on instead of reaching the top screen's view-mode button.
 */
class LibraryPresentation(
    private val activity: ComponentActivity,
    display: Display,
    /** Shown while the library is not on top (Settings): see [LowerScreenHost]. */
    private val backdrop: @Composable () -> Unit,
) : Presentation(activity, display) {

    private var composeView: ComposeView? = null

    /** While the library is not on top, this window shows the dimmed
     *  backdrop and must not take the controller from the top screen:
     *  not focusable (touches are still swallowed by the backdrop, so they
     *  never reach the launcher behind). */
    fun setInteractive(on: Boolean) {
        val w = window ?: return
        if (on) w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        else w.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }

    /** Controller focus to the selected card.  This window may still be in
     *  touch mode, where a focus request is refused: leave it first. */
    fun focusSelectedFromTouch() {
        composeView?.requestFocusFromTouch()
        focusSelected()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        /* Not the library (Settings is on top): the top screen has the
         * controller, whichever display was touched last. */
        if (libraryContent.value == null) return activity.dispatchKeyEvent(event)
        if (event.keyCode !in NAV_KEYS) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && !hasCardFocus()) focusSelectedFromTouch()
        /* Compose clicks on DPAD_CENTER, not BUTTON_A.  Unhandled, the
         * system would re-send A as DPAD_CENTER to the focused window --
         * possibly the top screen -- so translate it here. */
        val e = if (event.keyCode == KeyEvent.KEYCODE_BUTTON_A)
            KeyEvent(event.downTime, event.eventTime, event.action,
                     KeyEvent.KEYCODE_DPAD_CENTER, event.repeatCount, event.metaState,
                     event.deviceId, event.scanCode, event.flags, event.source)
        else event
        super.dispatchKeyEvent(e)
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setCancelable(false)
        window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(activity)
            decor.setViewTreeViewModelStoreOwner(activity)
            decor.setViewTreeSavedStateRegistryOwner(activity)
        }
        setContentView(ComposeView(context).also { composeView = it }.apply {
            setContent {
                XemuTheme {
                    Surface(color = MaterialTheme.colorScheme.background,
                            modifier = Modifier.fillMaxSize()) {
                        val live = libraryContent.value
                        if (live != null) live() else backdrop()
                    }
                }
            }
        })
    }

    companion object {
        /** The one showing, for key forwarding from the activity. */
        var showing: LibraryPresentation? = null

        /** The library's live card list, set while the library screen is
         *  composed; null on any other screen (Settings), where the window
         *  shows its dimmed backdrop instead of closing -- which used to
         *  uncover the Thor's own launcher. */
        val libraryContent = androidx.compose.runtime.mutableStateOf<(@Composable () -> Unit)?>(null)
        /** Whether a card in the list has controller focus. */
        var hasCardFocus: () -> Boolean = { true }
        /** Gives controller focus to the selected (highlighted) card. */
        var focusSelected: () -> Unit = {}

        /** The lower screen, when dual-screen mode is on and one exists. */
        fun companionDisplay(context: Context): Display? {
            val on = context.getSharedPreferences("main_prefs", Context.MODE_PRIVATE)
                .getBoolean("dual_screen", false)
            if (!on) return null
            val dm = context.getSystemService(DisplayManager::class.java)
            return dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
        }

        internal val NAV_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y)

        /** Controller navigation keys go to the list on the lower screen.
         *  Back stays with the activity (it navigates the library's screens). */
        fun forwardKey(event: KeyEvent): Boolean {
            val p = showing ?: return false
            if (!p.isShowing || libraryContent.value == null || event.keyCode !in NAV_KEYS) return false
            return p.dispatchKeyEvent(event)
        }
    }
}

/**
 * Owns the lower-screen window for as long as dual-screen mode is on and the
 * app is in front, across screens: the library's live cards while it is on
 * top ([LibraryPresentation.libraryContent]), and on any other screen
 * (Settings) a dimmed, untouchable copy of them.  It used to belong to the
 * library screen and close with it, which uncovered the Thor's launcher on
 * the lower screen whenever Settings opened.
 */
@Composable
fun LowerScreenHost(activity: ComponentActivity, libraryViewModel: LibraryViewModel) {
    val games by libraryViewModel.games.collectAsState()
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    var started by remember { mutableStateOf(true) }
    var resumes by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> started = true
                Lifecycle.Event.ON_STOP -> started = false
                Lifecycle.Event.ON_RESUME -> resumes++   // the setting may have changed
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val display = remember(resumes) { LibraryPresentation.companionDisplay(activity) }
    val show = display != null && started && games.isNotEmpty()
    DisposableEffect(show, display?.displayId) {
        var p: LibraryPresentation? = null
        if (show) {
            p = LibraryPresentation(activity, display!!) { LibraryBackdrop(libraryViewModel) }
            try {
                p.show()
                LibraryPresentation.showing = p
            } catch (e: android.view.WindowManager.InvalidDisplayException) {
                p = null
            }
        }
        onDispose {
            p?.dismiss()
            if (LibraryPresentation.showing === p) LibraryPresentation.showing = null
        }
    }
    val onLibrary = LibraryPresentation.libraryContent.value != null
    SideEffect { LibraryPresentation.showing?.setInteractive(onLibrary) }
}

/** The lower screen while Settings is open: the card row as it was, dimmed,
 *  every touch swallowed. */
@Composable
private fun LibraryBackdrop(libraryViewModel: LibraryViewModel) {
    val games by libraryViewModel.games.collectAsState()
    val selected by libraryViewModel.selectedUri.collectAsState()
    val index = games.indexOfFirst { it.uri == selected }.coerceAtLeast(0)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        BoxWithConstraints(Modifier.fillMaxWidth().fillMaxHeight(0.8f)) {
            val cardWidth = maxHeight * 0.75f
            /* The selected card in the middle, as the carousel leaves it. */
            val side = ((maxWidth - cardWidth) / 2).coerceAtLeast(0.dp)
            val state = rememberLazyListState(initialFirstVisibleItemIndex = index)
            LazyRow(
                state = state,
                userScrollEnabled = false,
                contentPadding = PaddingValues(horizontal = side, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(games, key = { it.uri.toString() }) { game ->
                    GameCard(game = game, onClick = {}, highlighted = game.uri == selected)
                }
            }
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.6f))
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
        )
    }
}
