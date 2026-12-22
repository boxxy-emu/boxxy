package com.boxxy.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.boxxy.mods.Mod
import com.boxxy.mods.Mods

/**
 * Settings > Mods: every mod Boxxy has, by game, each a switch.  The same
 * switches are at the top of each game's own settings.
 */
@Composable
fun ModsScreen(navController: NavController) {
    val context = LocalContext.current
    val byGame = remember { Mods.all(context).groupBy { it.game }.toSortedMap(String.CASE_INSENSITIVE_ORDER) }
    SettingsSubScreenScaffold("Mods", navController) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "Changes to games, such as widescreen. A mod applies the next time its game starts; " +
                "the game on the disc is not changed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            if (byGame.isEmpty()) Text("No mods yet.", style = MaterialTheme.typography.bodyMedium)
            byGame.forEach { (game, mods) ->
                SettingsSectionLabel(game)
                ModsCard(mods)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** A card of mods, each with its switch. */
@Composable
fun ModsCard(mods: List<Mod>) {
    val context = LocalContext.current
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            mods.forEach { mod ->
                var on by remember(mod.gameKey, mod.id) { mutableStateOf(Mods.isEnabled(context, mod)) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(mod.name, style = MaterialTheme.typography.bodyLarge)
                        val sub = listOfNotNull(mod.description.takeIf { it.isNotBlank() },
                                                mod.author.takeIf { it.isNotBlank() }?.let { "By $it" })
                        if (sub.isNotEmpty()) Text(sub.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = on, onCheckedChange = { on = it; Mods.setEnabled(context, mod, it) })
                }
            }
        }
    }
}
