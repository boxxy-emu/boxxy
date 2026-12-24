package com.boxxy.library

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.filled.ViewCarousel
import androidx.compose.material3.*
import androidx.compose.ui.res.stringResource
import com.boxxy.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.boxxy.emulation.EmulationActivity
import com.boxxy.emulation.EXTRA_QUICK_RESUME
import com.boxxy.emulation.GameLaunch
import com.boxxy.emulation.GameSettings
import com.boxxy.emulation.QuickResume
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.relocation.bringIntoViewResponder
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import com.boxxy.settings.SettingsViewModel

@OptIn(ExperimentalMaterial3Api::class,
       androidx.compose.foundation.ExperimentalFoundationApi::class,
       androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun GameLibraryScreen(
    navController: NavController,
    libraryViewModel: LibraryViewModel,
    settingsViewModel: SettingsViewModel,
) {
    val games by libraryViewModel.games.collectAsState()
    val context = LocalContext.current

    val steamGridDbKey by settingsViewModel.steamGridDbKey.collectAsState()
    val rows by libraryViewModel.rows.collectAsState()

    /* The game whose options panel is open (Y or a long-press), and whether
     * the controller opened it (focus then starts on Play, and returns to
     * the card when it closes). */
    var optionsTarget by remember { mutableStateOf<GameEntry?>(null) }
    var optionsByController by remember { mutableStateOf(false) }
    val optionsFocus = remember { FocusRequester() }
    var optionsHasFocus by remember { mutableStateOf(false) }

    /* Bumped whenever the library returns to the front, so resume points the
     * emulator process just wrote show up without a rescan. */
    var resumeRefresh by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeRefresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val artPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val target = optionsTarget
        optionsTarget = null
        if (uri != null && target != null) libraryViewModel.setCustomArt(target, uri)
    }
    val dirPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let {
            context.contentResolver.takePersistableUriPermission(
                it,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            libraryViewModel.addDirectory(it)
        }
    }

    /* ── Background art and selection ─────────────────────────────────── */
    val backgroundArt by libraryViewModel.backgroundArt.collectAsState()
    val selectedUri by libraryViewModel.selectedUri.collectAsState()
    val selectedGame = games.firstOrNull { it.uri == selectedUri } ?: games.firstOrNull()
    /* Showcase needs the background; without it, it is just one row. */
    val showcase = rows == 0 && backgroundArt
    val gridRows = if (rows == 2) 2 else 1

    /* Lower-screen list in dual-screen mode; re-checked when the library
     * returns to the front, in case the setting changed. */
    val dualDisplay = remember(resumeRefresh) { LibraryPresentation.companionDisplay(context) }
    var started by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_START) started = true
            if (e == Lifecycle.Event.ON_STOP) started = false
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    /*
     * The selected game is the card with controller focus, or else the one
     * nearest the middle of the row -- so scrolling by touch moves the
     * background along with it.
     *
     * Where the selection shows (background art) it works like a carousel
     * instead.  A swipe scrolls the row with the finger, and while it does
     * the highlight follows the middle card.  A tap highlights a card (tap
     * the highlighted one to launch), which reaches the cards at either end
     * that never pass the middle.  The controller moves the highlight and
     * the row scrolls to keep it in the middle, as far as the row's ends
     * allow: from the first card at the left, to the middle, and out to the
     * last card.  [pickedKey] is that highlight.
     */
    val gridState = rememberLazyGridState()
    /* Set below, once known. */
    val carouselNow = remember { mutableStateOf(false) }
    var pickedKey by remember { mutableStateOf<String?>(null) }
    val focusMarginPx = with(androidx.compose.ui.platform.LocalDensity.current) { 16.dp.toPx() }
    /* A swipe is in charge of the highlight until a tap or the controller
     * takes it back. */
    var swiping by remember { mutableStateOf(false) }
    val favorite by libraryViewModel.favorite.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var focusedKey by remember { mutableStateOf<String?>(null) }
    /* The top bar's buttons or the + button have controller focus. */
    var chromeFocused by remember { mutableStateOf(false) }
    /* On the selected card, so the controller can start where the
     * highlight is (LibraryPresentation.dispatchKeyEvent). */
    val selectedFocus = remember { FocusRequester() }
    val centreKey by remember {
        derivedStateOf {
            val info = gridState.layoutInfo
            /* At either end of the list the end card is the natural pick;
             * the centre card is only right while scrolled in between.  (The
             * carousel always follows the middle; taps reach the ends.) */
            if (!carouselNow.value && gridState.firstVisibleItemIndex == 0 &&
                gridState.firstVisibleItemScrollOffset == 0) {
                return@derivedStateOf info.visibleItemsInfo.firstOrNull()?.key as? String
            }
            val mid = (info.viewportStartOffset + info.viewportEndOffset) / 2
            /* The carousel's pick point is the middle, except near either end
             * of the row: there the cards before the middle never reach it,
             * so the point slides from the middle out to the end card as the
             * row scrolls the last stretch.  Every card gets its turn, and the
             * end card is the pick when the row is against that end. */
            var point = mid
            if (carouselNow.value) {
                val first = info.visibleItemsInfo.firstOrNull { it.index == 0 }
                val last = info.visibleItemsInfo
                    .firstOrNull { it.index == info.totalItemsCount - 1 }
                if (first != null) {
                    /* Scrolled this far from the start, where the first card's
                     * middle sits at half a card in. */
                    val scrolled = -first.offset.x
                    point = minOf(mid, first.size.width / 2 + scrolled)
                }
                if (last != null && point == mid) {
                    val end = info.viewportEndOffset - info.afterContentPadding
                    val left = last.offset.x + last.size.width - end
                    point = maxOf(mid, end - last.size.width / 2 - left)
                }
            }
            info.visibleItemsInfo
                .minByOrNull { kotlin.math.abs(it.offset.x + it.size.width / 2 - point) }
                ?.key as? String
        }
    }
    /* Covers, heroes and logos arrive in the background whenever games are
     * found or added (silently; Settings' Re-fetch is the reporting path). */
    LaunchedEffect(steamGridDbKey, games.size) {
        libraryViewModel.autoFetchArt(steamGridDbKey)
    }
    /* The carousel's highlight: the controller's card, else the middle card
     * while swiping, else the last one picked. */
    LaunchedEffect(focusedKey, centreKey, swiping) {
        when {
            focusedKey != null -> { pickedKey = focusedKey; swiping = false }
            swiping && centreKey != null -> pickedKey = centreKey
        }
    }
    /* First the selection from before (back from Settings or a game), and a
     * real game if that one went away. */
    LaunchedEffect(games) {
        if (games.none { it.uri.toString() == pickedKey }) {
            pickedKey = (games.firstOrNull { it.uri == libraryViewModel.selectedUri.value }
                         ?: games.firstOrNull())?.uri?.toString()
        }
    }
    LaunchedEffect(focusedKey, centreKey, pickedKey, carouselNow.value, games.size) {
        /* With the controller in the carousel, the selection (and with it
         * the background art) changes once the row has settled.  Changing it
         * mid-scroll held up the UI thread for a frame on every press; the
         * highlight follows focus at once anyway (GameCard below).  The short
         * wait lets the centring animation start; a new press restarts it. */
        if (focusedKey != null && carouselNow.value) {
            kotlinx.coroutines.delay(50)
            androidx.compose.runtime.snapshotFlow { gridState.isScrollInProgress }
                .first { !it }
        }
        (focusedKey ?: (if (carouselNow.value) pickedKey else centreKey)
            ?: games.firstOrNull()?.uri?.toString())
            ?.let { libraryViewModel.select(android.net.Uri.parse(it)) }
    }
    /* Bring [key]'s card fully into view, if it is cut off at an edge. */
    suspend fun revealOn(key: String) {
        val info = gridState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        val start = item.offset.x.toFloat()
        val end = start + item.size.width
        val delta = when {
            start < info.viewportStartOffset -> start - info.viewportStartOffset - focusMarginPx
            end > info.viewportEndOffset -> end - info.viewportEndOffset + focusMarginPx
            else -> return
        }
        gridState.animateScrollBy(delta,
            androidx.compose.animation.core.tween(150))
    }
    /* Scroll [key]'s card to the middle, as far as the row's ends allow. */
    suspend fun centreOn(key: String, animate: Boolean) {
        val i = games.indexOfFirst { it.uri.toString() == key }
        if (i < 0) return
        var item = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        if (item == null) {
            gridState.scrollToItem(i)
            item = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        }
        val info = gridState.layoutInfo
        val delta = item.offset.x + item.size.width / 2f -
                    (info.viewportStartOffset + info.viewportEndOffset) / 2f
        if (kotlin.math.abs(delta) < 1f) return
        if (animate) gridState.animateScrollBy(delta,
            androidx.compose.animation.core.tween(
                260, easing = androidx.compose.animation.core.FastOutSlowInEasing))
        else gridState.scrollBy(delta)
    }
    /*
     * In the carousel the controller's card is centred by one animation of
     * our own, started the moment focus moves (the effect below).  Focus
     * scrolling is switched off for the cards: each asks the row to reveal
     * only a point at its centre, which is already on screen.  Before, focus
     * scrolled the card just into view (starting at full speed), stopped,
     * and the effect then centred it with a second animation: a lurch, a
     * pause and a glide on every press.
     */
    val centringResponder = remember {
        object : androidx.compose.foundation.relocation.BringIntoViewResponder {
            override fun calculateRectForParent(
                localRect: androidx.compose.ui.geometry.Rect
            ): androidx.compose.ui.geometry.Rect =
                androidx.compose.ui.geometry.Rect(localRect.center, localRect.center)
            override suspend fun bringChildIntoView(
                localRect: () -> androidx.compose.ui.geometry.Rect?
            ) {}
        }
    }
    /* Focus scrolls a card only until its box touches the edge, which leaves
     * the highlighted card's lift and border cut off at either end of the
     * row.  Once that scroll settles, finish it with a margin. */
    val focusMargin = with(androidx.compose.ui.platform.LocalDensity.current) { 16.dp.toPx() }
    LaunchedEffect(focusedKey) {
        val key = focusedKey ?: return@LaunchedEffect
        /* The carousel keeps the controller's card in the middle, starting
         * at once (a new press interrupts the last one's animation). */
        if (carouselNow.value) { centreOn(key, animate = true); return@LaunchedEffect }
        androidx.compose.runtime.snapshotFlow { gridState.isScrollInProgress }
            .first { !it }
        val info = gridState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return@LaunchedEffect
        val start = item.offset.x.toFloat()
        val end = start + item.size.width
        val delta = when {
            start < info.viewportStartOffset + focusMargin ->
                start - (info.viewportStartOffset + focusMargin)
            end > info.viewportEndOffset - focusMargin ->
                end - (info.viewportEndOffset - focusMargin)
            else -> 0f
        }
        if (delta != 0f) gridState.animateScrollBy(delta)
    }

    val activity = context as? androidx.activity.ComponentActivity
    val rootView = androidx.compose.ui.platform.LocalView.current
    val useDual = dualDisplay != null && activity != null && games.isNotEmpty()
    val artShown = (backgroundArt || useDual) && games.isNotEmpty()
    val carousel = artShown
    SideEffect { carouselNow.value = carousel }
    /* Opening on a game picked before: bring it into view, in the middle. */
    LaunchedEffect(carousel, games.isNotEmpty()) {
        if (!carousel || games.isEmpty()) return@LaunchedEffect
        val key = pickedKey ?: return@LaunchedEffect
        if (key == games.first().uri.toString()) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { gridState.layoutInfo.visibleItemsInfo.isNotEmpty() }
            .first { it }
        centreOn(key, animate = false)
    }

    val cards: @Composable (Modifier) -> Unit = { mod ->
      BoxWithConstraints(mod) {
        /* Swiping hands the selection to the scroll position: drop the
         * controller's card, or the next D-pad press carries on from it
         * (often the first card) instead of from the middle. */
        val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
        val dragged by gridState.interactionSource.collectIsDraggedAsState()
        LaunchedEffect(dragged) {
            if (!dragged) return@LaunchedEffect
            if (focusedKey != null) focusManager.clearFocus(force = true)
            /* The highlight follows the middle card only once the row moves:
             * a drag against either end leaves it where it is. */
            val start = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
            androidx.compose.runtime.snapshotFlow {
                gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
            }.first { it != start }
            swiping = true
        }
        LazyHorizontalGrid(
            state = gridState,
            rows = GridCells.Fixed(gridRows),
            modifier = Modifier.fillMaxSize()
                .focusProperties {
                /* Left/right past the last card stays on it: leaving the row
                 * sideways lands on the top bar or the + button. */
                exit = { dir ->
                    if (dir == FocusDirection.Left || dir == FocusDirection.Right)
                        FocusRequester.Cancel
                    else FocusRequester.Default
                }
                /* Coming back down from the top bar returns to the
                 * highlighted card, not whichever card is under the button
                 * (in the carousel, where it is always on screen). */
                enter = { if (carousel) selectedFocus else FocusRequester.Default }
            },
            // Extra room on the trailing edge so the last card can scroll
            // clear of the floating action button instead of under it.
            contentPadding = PaddingValues(
                start = 12.dp, end = 88.dp, top = 8.dp, bottom = 8.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(games, key = { it.uri.toString() }) { game ->
                /* Re-read when the library comes back to the front: the
                 * emulator process writes the marker on exit. */
                val resumeAt = remember(game.uri, resumeRefresh) {
                    QuickResume.savedAt(
                        context, QuickResume.gameIdFor(game.uri.toString()))
                }
                Box(Modifier
                    .then(if (carousel) Modifier.bringIntoViewResponder(centringResponder)
                          else Modifier)
                    .then(if (game.uri == selectedGame?.uri)
                              Modifier.focusRequester(selectedFocus) else Modifier)
                    .onFocusChanged {
                        if (it.hasFocus) focusedKey = game.uri.toString()
                        else if (focusedKey == game.uri.toString()) focusedKey = null
                    }
                    /* Y: this game's options.  X: quick resume, if saved. */
                    .onPreviewKeyEvent { e ->
                        val k = e.nativeKeyEvent
                        val mine = k.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_Y ||
                                   (k.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_X && resumeAt != null)
                        if (mine && k.action == android.view.KeyEvent.ACTION_UP) {
                            if (k.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_Y) {
                                optionsByController = true
                                optionsTarget = game
                            } else launchGame(context, game, settingsViewModel, quickResume = true)
                        }
                        mine
                    }) {
                    GameCard(
                        game = game,
                        /* With background art, the card with controller focus,
                         * else the one being shown (the selection follows the
                         * focus once the row settles); otherwise the one with
                         * controller focus. */
                        highlighted = if (artShown)
                                          game.uri.toString() ==
                                              (focusedKey ?: selectedGame?.uri?.toString())
                                      else focusedKey == game.uri.toString(),
                        /* The carousel: a tap highlights; tapping the
                         * highlighted card launches it.  The row stays put
                         * unless the card is cut off at the edge: a touch
                         * while the row is still moving only stops it, so
                         * a quick second tap would be lost. */
                        onClick = {
                            val key = game.uri.toString()
                            if (carousel && game.uri != selectedGame?.uri) {
                                swiping = false
                                pickedKey = key
                                scope.launch { revealOn(key) }
                            } else launchGame(context, game, settingsViewModel)
                        },
                        onLongClick = { optionsByController = false; optionsTarget = game },
                    )
                }
            }
        }
      }
    }

    /* Single screen: with no card focused (a swipe drops the focus, see
     * cards), the first D-pad press would focus the row's first card.
     * MainActivity hands that press to the selected card instead, unless the
     * controller is on the top bar or the + button (the lower screen does
     * the same in LibraryPresentation). */
    DisposableEffect(useDual, games.isNotEmpty()) {
        val hook: (() -> Unit)? = if (!useDual && games.isNotEmpty()) {
            {
                if (optionsTarget != null) {
                    /* Opened by touch: the first press goes into the panel. */
                    if (!optionsHasFocus) {
                        rootView.requestFocusFromTouch()
                        try { optionsFocus.requestFocus() } catch (_: IllegalStateException) {}
                    }
                } else if (focusedKey == null && !chromeFocused) {
                    rootView.requestFocusFromTouch()
                    try { selectedFocus.requestFocus() } catch (_: IllegalStateException) {}
                }
            }
        } else null
        LibraryFocus.focusSelected = hook
        onDispose { if (LibraryFocus.focusSelected === hook) LibraryFocus.focusSelected = null }
    }

    val selectedResumeAt = remember(selectedGame?.uri, resumeRefresh) {
        selectedGame?.let { QuickResume.savedAt(context, QuickResume.gameIdFor(it.uri.toString())) }
    }
    /* A, X and Y, along the bottom of whichever screen has the cards.  The
     * name is there too on one screen; in dual-screen mode the top screen
     * names the game already. */
    val hintBar: @Composable (Boolean) -> Unit = { overArt ->
        LibraryHintBar(
            game = selectedGame,
            resumeAt = selectedResumeAt,
            overArt = overArt,
            showName = !useDual,
            onPlay = { selectedGame?.let { launchGame(context, it, settingsViewModel) } },
            onResume = { selectedGame?.let {
                launchGame(context, it, settingsViewModel, quickResume = true) } },
            onOptions = { optionsByController = false; optionsTarget = selectedGame },
        )
    }
    fun closeOptions() {
        optionsTarget = null
        if (optionsByController) try { selectedFocus.requestFocus() } catch (_: IllegalStateException) {}
    }
    val optionsPanel: @Composable () -> Unit = {
        optionsTarget?.let { game ->
            val resumeAt = remember(game.uri, resumeRefresh) {
                QuickResume.savedAt(context, QuickResume.gameIdFor(game.uri.toString()))
            }
            GameOptionsPanel(
                game = game,
                resumeAt = resumeAt,
                byController = optionsByController,
                playFocus = optionsFocus,
                onFocusInside = { optionsHasFocus = it },
                isFavorite = favorite == game.uri.toString(),
                onPlay = { optionsTarget = null; launchGame(context, game, settingsViewModel) },
                onResume = {
                    optionsTarget = null
                    launchGame(context, game, settingsViewModel, quickResume = true)
                },
                onToggleFavorite = {
                    libraryViewModel.setFavorite(
                        if (favorite == game.uri.toString()) null else game.uri)
                    closeOptions()
                    /* Show where it went: the favorite is now first. */
                    scope.launch {
                        swiping = false
                        pickedKey = games.firstOrNull()?.uri?.toString()
                        gridState.animateScrollToItem(0)
                    }
                },
                onChooseArt = { artPicker.launch(arrayOf("image/*")) },
                onResetArt = { libraryViewModel.clearCustomArt(game); closeOptions() },
                /* Changes made in the in-game menu stick to the game; this
                 * puts it back on the global settings. */
                onResetChanges = run {
                    val key = GameSettings.keyFor(game.titleId, game.uri.toString())
                    if (GameSettings.overrideCount(context, key) == 0) null
                    else ({ GameSettings.clearAll(context, key); closeOptions() })
                },
                onDismiss = { closeOptions() },
            )
        }
    }
    /* Back (the gesture, or B with the top screen in charge) closes it too. */
    androidx.activity.compose.BackHandler(enabled = optionsTarget != null) { closeOptions() }

    /* Dual screen: the cards go to the lower screen's window. */
    val bottomContent = remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
    SideEffect {
        bottomContent.value = if (useDual) {
            {
                /* A 1240x1080 touchscreen: one row at full height would show
                 * two cards, so it is kept to about three-quarters. */
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            cards(Modifier.fillMaxWidth()
                                      .fillMaxHeight(if (gridRows == 1) 0.8f else 1f))
                        }
                        hintBar(false)
                    }
                    optionsPanel()
                }
            }
        } else null
    }
    DisposableEffect(useDual, started, dualDisplay?.displayId) {
        var p: LibraryPresentation? = null
        if (useDual && started) {
            p = LibraryPresentation(activity!!, dualDisplay!!, bottomContent)
            /* While the options panel is open, it has the controller. */
            p.hasCardFocus = { if (optionsTarget != null) optionsHasFocus else focusedKey != null }
            p.focusSelected = {
                /* Not composed if scrolled out of view: nothing to focus. */
                try { (if (optionsTarget != null) optionsFocus else selectedFocus).requestFocus() }
                catch (_: IllegalStateException) {}
            }
            try {
                p.show()
                LibraryPresentation.showing = p
            } catch (e: android.view.WindowManager.InvalidDisplayException) {
                p = null
            }
        }
        /* The controller drives the lower list, so nothing on the top screen
         * may take focus: otherwise the first D-pad press only takes it out
         * of touch mode, focusing the top bar's first button, and is eaten. */
        val decor = activity?.window?.decorView as? android.view.ViewGroup
        val blockFocus = p != null && decor != null
        val prevFocusability = decor?.descendantFocusability
        if (blockFocus) {
            decor!!.findFocus()?.clearFocus()
            decor.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        onDispose {
            if (blockFocus) decor!!.descendantFocusability = prevFocusability!!
            p?.dismiss()
            if (LibraryPresentation.showing === p) LibraryPresentation.showing = null
        }
    }

    /* With a gamepad connected, the controller starts where the highlight is
     * whenever the library comes to the front, on either screen.  Touching
     * the screen puts it back in touch mode, and then -- as everywhere in
     * Android -- the first D-pad press brings the focus back. */
    LaunchedEffect(started, useDual, games.isNotEmpty()) {
        if (!started || games.isEmpty() || !gamepadConnected()) return@LaunchedEffect
        kotlinx.coroutines.delay(150)          // the list (and lower window) laid out
        if (useDual) {
            LibraryPresentation.showing?.focusSelectedFromTouch()
        } else {
            rootView.requestFocusFromTouch()
            try { selectedFocus.requestFocus() } catch (_: IllegalStateException) {}
        }
    }

    Box(Modifier.fillMaxSize()) {
    if (artShown) {
        GameShowcase(
            game = selectedGame,
            modifier = Modifier.fillMaxSize(),
            dim = if (showcase || useDual) 0f else 0.55f,
            footer = if (useDual) { g -> ShowcaseDetails(g, resumeRefresh) } else null,
        )
    }
    Scaffold(
        containerColor = if (artShown)
            androidx.compose.ui.graphics.Color.Transparent
        else MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                modifier = Modifier.onFocusChanged { chromeFocused = it.hasFocus },
                colors = if (artShown)
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                        titleContentColor = androidx.compose.ui.graphics.Color.White,
                        actionIconContentColor = androidx.compose.ui.graphics.Color.White)
                else TopAppBarDefaults.topAppBarColors(),
                title = {
                    Text(stringResource(R.string.app_name),
                         style = if (artShown) LocalTextStyle.current.merge(TEXT_SHADOW)
                                 else LocalTextStyle.current)
                },
                actions = {
                    /* Showcase -> one row -> two rows.  In dual-screen mode
                     * the top screen is always the showcase, so Showcase and
                     * one row would look the same: there it is just one row
                     * <-> two rows (Showcase's setting is kept for when the
                     * second screen is off). */
                    IconButton(onClick = {
                        libraryViewModel.setRows(
                            if (useDual) { if (rows == 2) 0 else 2 }
                            else when (rows) { 0 -> 1; 1 -> 2; else -> 0 })
                    }) {
                        val icon = when {
                            rows == 2 -> Icons.Default.ViewAgenda
                            rows == 0 || useDual -> Icons.Default.ViewCarousel
                            else -> Icons.Default.GridView
                        }
                        val label = when {
                            rows == 2 -> "Two rows"
                            useDual -> "One row"
                            rows == 0 -> "Showcase view"
                            else -> "One row"
                        }
                        if (artShown) ShadowedIcon(icon, label) else Icon(icon, contentDescription = label)
                    }
                    IconButton(onClick = { navController.navigate("settings") }) {
                        if (artShown) ShadowedIcon(Icons.Default.Settings, "Settings")
                        else Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            )
        },
        bottomBar = { if (!useDual && games.isNotEmpty()) hintBar(artShown) },
        floatingActionButton = {
            FloatingActionButton(onClick = { dirPicker.launch(null) },
                                 modifier = Modifier.onFocusChanged { chromeFocused = it.hasFocus }) {
                Icon(Icons.Default.Add, contentDescription = "Add games folder")
            }
        }
    ) { padding ->
        if (games.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No games found.\nTap + to add a games folder.",
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (!useDual) {
            /*
             * Rows are fixed and the grid scrolls sideways, so the row count is
             * a direct size control.  One row at full height is overbearing,
             * so it is capped and centred; Showcase keeps a short row along
             * the bottom so the background art above it is seen.
             */
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = if (showcase) Alignment.BottomCenter else Alignment.Center,
            ) {
                cards(
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(when {
                            showcase -> 0.46f
                            gridRows == 1 -> 0.78f
                            else -> 1f
                        })
                )
            }
        }
    }

    if (!useDual) optionsPanel()
    }
}

private fun launchGame(
    context: android.content.Context,
    game: GameEntry,
    settings: SettingsViewModel,
    quickResume: Boolean = false,
) {
    val intent = GameLaunch.intentFor(context, game.uri.toString(), quickResume) ?: return
    context.startActivity(intent)
}

/** Dual screen: what the top screen shows under the selected game's hero. */
@Composable
private fun ShowcaseDetails(game: GameEntry, refresh: Int) {
    val context = LocalContext.current
    val resumeAt = remember(game.uri, refresh) {
        QuickResume.savedAt(context, QuickResume.gameIdFor(game.uri.toString()))
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        /* Without a logo the name already stands in its place above. */
        if (game.logoUri != null) {
            Text(game.displayName,
                 style = MaterialTheme.typography.headlineMedium.merge(TEXT_SHADOW),
                 color = androidx.compose.ui.graphics.Color.White)
        }
        if (resumeAt != null) {
            Text("Quick resume available \u00b7 saved " +
                 android.text.format.DateUtils.getRelativeTimeSpanString(resumeAt),
                 style = MaterialTheme.typography.bodyLarge.merge(TEXT_SHADOW),
                 color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f))
        }
    }
}

/** A physical game controller is attached (the Thor's own counts). */
private fun gamepadConnected(): Boolean =
    android.view.InputDevice.getDeviceIds().any { id ->
        val d = android.view.InputDevice.getDevice(id)
        d != null && !d.isVirtual &&
            d.sources and android.view.InputDevice.SOURCE_GAMEPAD ==
                android.view.InputDevice.SOURCE_GAMEPAD
    }

/** The single-screen library's hook for a controller press while no card has
 *  focus (MainActivity.dispatchKeyEvent): it focuses the highlighted card
 *  first.  Null when the library isn't showing or is on the lower screen. */
object LibraryFocus {
    var focusSelected: (() -> Unit)? = null
}
