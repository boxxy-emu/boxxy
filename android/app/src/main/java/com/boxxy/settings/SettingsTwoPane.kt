package com.boxxy.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.boxxy.library.LibraryViewModel

/** One Settings page: its route key ("settings/<key>"), and how the list shows it. */
data class SettingsCategory(
    val key: String,
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
)

val SETTINGS_CATEGORIES = listOf(
    SettingsCategory("system", Icons.Outlined.Memory, "System", "BIOS, MCPX, hard drive, game folders"),
    SettingsCategory("graphics", Icons.Outlined.Tv, "Graphics", "Renderer, aspect ratio, custom driver"),
    SettingsCategory("mods", Icons.Outlined.Extension, "Mods", "Widescreen and other changes to games"),
    SettingsCategory("controls", Icons.Outlined.SportsEsports, "Controls", "Controller mapping"),
    SettingsCategory("network", Icons.Outlined.Language, "Network", "Online play (Insignia)"),
    SettingsCategory("audio", Icons.Outlined.VolumeUp, "Audio", "Audio settings"),
    SettingsCategory("overlay", Icons.Outlined.BarChart, "Overlay", "Performance overlay position and metrics"),
    SettingsCategory("advanced", Icons.Outlined.Tune, "Advanced", "Shader cache, diagnostics"),
    SettingsCategory("backup", Icons.Outlined.SettingsBackupRestore, "Backup",
                     "Save or restore your saves, settings and Xbox hard disk"),
    SettingsCategory("about", Icons.Outlined.Info, "About", "Version ${com.boxxy.BuildConfig.VERSION_NAME}"),
)

/**
 * True inside the two-pane layout's right side: a page's own scaffold then
 * drops its back arrow and the status-bar inset (the layout has both).
 */
val LocalSettingsPane = staticCompositionLocalOf { false }

/** A Settings page by key: the routes "settings/<key>" and the two-pane
 *  layout's right side both show pages through this. */
@Composable
fun SettingsPage(
    key: String,
    navController: NavController,
    settingsViewModel: SettingsViewModel,
    libraryViewModel: LibraryViewModel,
) {
    when (key) {
        "system" -> SystemSettingsScreen(navController, settingsViewModel, libraryViewModel)
        "graphics" -> GraphicsSettingsScreen(navController, settingsViewModel)
        "controls" -> ControlsSettingsScreen(navController, settingsViewModel)
        "network" -> NetworkSettingsScreen(navController, settingsViewModel)
        "xboxlive" -> XboxLiveSetupScreen(navController, settingsViewModel)
        "audio" -> AudioSettingsScreen(navController)
        "overlay" -> OverlaySettingsScreen(navController, settingsViewModel)
        "advanced" -> AdvancedSettingsScreen(navController, settingsViewModel)
        "backup" -> BackupScreen(navController)
        "mods" -> ModsScreen(navController)
        "about" -> AboutScreen(navController)
    }
}

/**
 * Settings: a list of categories beside the chosen page where the screen is
 * wide enough (landscape, 600 dp or more: the Thor's top screen, in single-
 * and dual-screen mode alike), else the list alone, each page opening over it.
 */
@Composable
fun SettingsHome(
    navController: NavController,
    settingsViewModel: SettingsViewModel,
    libraryViewModel: LibraryViewModel,
) {
    /* Landscape and at least 600 dp wide: the Thor's top screen is 833 dp. */
    val config = LocalConfiguration.current
    if (config.screenWidthDp >= 600 && config.screenWidthDp > config.screenHeightDp) {
        SettingsTwoPane(navController, settingsViewModel, libraryViewModel)
    } else {
        SettingsScreen(navController)
    }
}

/**
 * The list on the left, the chosen page on the right.  With the controller,
 * moving through the list shows each page at once; A (or Right) goes into
 * the page, and B comes back to the list, then leaves Settings.  A tap on
 * a category shows its page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsTwoPane(
    navController: NavController,
    settingsViewModel: SettingsViewModel,
    libraryViewModel: LibraryViewModel,
) {
    var selected by rememberSaveable { mutableStateOf(SETTINGS_CATEGORIES.first().key) }
    var inPage by remember { mutableStateOf(false) }
    val rows = remember { SETTINGS_CATEGORIES.associate { it.key to FocusRequester() } }
    val focusManager = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current

    /* With a controller, Settings opens with the ring on the selected
     * category, as the library opens on its highlighted card. */
    var anyFocus by remember { mutableStateOf(false) }
    val rootView = androidx.compose.ui.platform.LocalView.current
    fun focusList() {
        rootView.requestFocusFromTouch()
        try { rows[selected]?.requestFocus() } catch (_: IllegalStateException) {}
    }
    LaunchedEffect(Unit) {
        if (gamepadConnected()) {
            kotlinx.coroutines.delay(100)     // laid out
            focusList()
        }
    }
    /* A press while nothing has focus (after a touch) starts at the list,
     * not at the back arrow (MainActivity.dispatchKeyEvent). */
    DisposableEffect(Unit) {
        val hook: () -> Unit = { if (!anyFocus) focusList() }
        com.boxxy.library.LibraryFocus.focusSelected = hook
        onDispose {
            if (com.boxxy.library.LibraryFocus.focusSelected === hook) {
                com.boxxy.library.LibraryFocus.focusSelected = null
            }
        }
    }

    /* B inside a page: back to its row in the list. */
    BackHandler(enabled = inPage) {
        try { rows[selected]?.requestFocus() } catch (_: IllegalStateException) {}
    }

    Scaffold(
        modifier = Modifier.onFocusChanged { anyFocus = it.hasFocus },
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = { navController.popBackStack() }) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Row(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                modifier = Modifier.width(320.dp).fillMaxHeight(),
                contentPadding = PaddingValues(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                itemsIndexed(SETTINGS_CATEGORIES, key = { _, c -> c.key }) { _, c ->
                    CategoryRow(
                        category = c,
                        selected = c.key == selected,
                        requester = rows.getValue(c.key),
                        onFocused = { selected = c.key },
                        onClick = {
                            selected = c.key
                            /* With the controller, A goes into the page; a tap
                             * just shows it. */
                            if (inputMode.inputMode == InputMode.Keyboard) {
                                focusManager.moveFocus(FocusDirection.Right)
                            }
                        },
                    )
                }
            }
            VerticalDivider()
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onFocusChanged { inPage = it.hasFocus },
            ) {
                CompositionLocalProvider(LocalSettingsPane provides true) {
                    key(selected) {
                        SettingsPage(selected, navController, settingsViewModel, libraryViewModel)
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryRow(
    category: SettingsCategory,
    selected: Boolean,
    requester: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    Surface(
        onClick = onClick,
        shape = shape,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surface,
        contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
                       else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(requester)
            /* No ring: selection follows focus, so the highlighted row is
             * the focused one, and Material's own tint shows it. */
            .onFocusChanged { if (it.hasFocus) onFocused() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(category.icon, contentDescription = null, modifier = Modifier.size(24.dp))
            Text(category.title, style = MaterialTheme.typography.titleSmall)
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
