package com.boxxy.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.boxxy.emulation.Compatibility
import com.boxxy.emulation.GameSettings
import com.boxxy.emulation.Widescreen
import com.boxxy.mods.Mods

/**
 * Per-game settings (A4): the picture settings only.  Each row is "Default"
 * -- the global setting, named so it is clear what that means today -- or an
 * override that applies to this game only.  Takes effect the next time the
 * game starts.  Compatibility fixes are built in ([Compatibility]) and only
 * listed here, so the player can see them but has nothing to set.
 */
@Composable
fun GameSettingsScreen(navController: NavController, gameKey: String, gameName: String) {
    val context = LocalContext.current
    /* Bumped on every change so the rows re-read their stored values. */
    var version by remember { mutableIntStateOf(0) }
    val global = remember { GameSettings.main(context) }

    SettingsSubScreenScaffold(gameName, navController) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "Picture settings for this game only. “Default” follows your " +
                "global settings. Changes apply the next time the game starts.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            /* Mods first: a widescreen patch is the change most worth finding. */
            /* Widescreen mods follow the Widescreen setting: no switch of their own. */
            val mods = remember(gameKey) { Mods.forGame(context, gameKey).filter { !it.wide } }
            if (mods.isNotEmpty()) {
                SettingsSectionLabel("Mods")
                ModsCard(mods)
            }
            GameSettings.PER_GAME.groupBy { it.section }.forEach { (section, specs) ->
                SettingsSectionLabel(section)
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp),
                           verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        specs.forEach { spec ->
                            key(spec.prefKey, version) {
                                val current = GameSettings.override(context, gameKey, spec.prefKey)
                                val titleDefault = GameSettings.titleDefault(gameKey, spec.prefKey)
                                /* Widescreen's default depends on whether
                                 * Boxxy knows the game supports it. */
                                val wide = spec.prefKey == Widescreen.KEY
                                val support = Widescreen.support(context, gameKey)
                                val defaultValue = titleDefault
                                    ?: if (wide) (Widescreen.global(context) &&
                                                  support != Widescreen.Support.NONE).toString()
                                    else spec.global(global)
                                val valueLabel = spec.choices
                                    .firstOrNull { it.first == defaultValue }?.second ?: "?"
                                val defaultLabel = when {
                                    titleDefault != null ->
                                        "Default ($valueLabel \u2014 recommended for this game)"
                                    wide && support == Widescreen.Support.NONE ->
                                        "Default ($valueLabel \u2014 not known to support it)"
                                    wide && support == Widescreen.Support.MOD ->
                                        "Default ($valueLabel \u2014 with a widescreen mod)"
                                    else -> "Default ($valueLabel)"
                                }
                                val options = listOf(null to defaultLabel) + spec.choices
                                Text(spec.label, style = MaterialTheme.typography.bodyMedium)
                                SettingsDropdown(
                                    value = options.firstOrNull { it.first == current }?.second
                                        ?: defaultLabel,
                                    options = options.map { it.second },
                                    onSelect = { label ->
                                        val v = options.first { it.second == label }.first
                                        GameSettings.setOverride(context, gameKey, spec.prefKey, v)
                                        version++
                                    },
                                )
                            }
                        }
                    }
                }
            }
            /* What Boxxy does for this game by itself. */
            val fixes = remember(gameKey) { Compatibility.fixesFor(gameKey) }
            if (fixes.isNotEmpty()) {
                SettingsSectionLabel("Built-in fixes")
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp),
                           verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        fixes.forEach { fix ->
                            val spec = GameSettings.SPECS.firstOrNull { it.prefKey == fix.prefKey }
                            val value = spec?.choices?.firstOrNull { it.first == fix.value }?.second
                                ?: fix.value
                            Column {
                                Text("${spec?.label ?: fix.prefKey}: $value",
                                     style = MaterialTheme.typography.bodyMedium)
                                Text(fix.why + " Boxxy sets this for you.",
                                     style = MaterialTheme.typography.bodySmall,
                                     color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = { GameSettings.clearAll(context, gameKey); version++ },
                enabled = remember(version) { GameSettings.overrideCount(context, gameKey) > 0 },
            ) { Text("Reset to defaults") }
            Spacer(Modifier.height(8.dp))
        }
    }
}

