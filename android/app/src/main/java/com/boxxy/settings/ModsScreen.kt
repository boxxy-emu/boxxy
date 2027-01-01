package com.boxxy.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import com.boxxy.ui.focusRing
import androidx.navigation.NavController
import com.boxxy.mods.Mod
import com.boxxy.mods.Mods

/**
 * Settings > Mods: the games that have mods, by name; each opens to show its
 * mods, each a switch.  The same switches are at the top of each game's own
 * settings.
 */
@Composable
fun ModsScreen(navController: NavController) {
    val context = LocalContext.current
    /* By title, as a mod need not give the game's name. */
    val games = remember {
        Mods.all(context).groupBy { it.gameKey }.values
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first().game })
    }
    SettingsSubScreenScaffold("Mods", navController) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Changes to games, such as widescreen. A mod applies the next time its game starts; " +
                "the game on the disc is not changed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            if (games.isEmpty()) Text("No mods yet.", style = MaterialTheme.typography.bodyMedium)
            games.forEach { mods -> key(mods.first().gameKey) { GameModsCard(mods, open = games.size == 1) } }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** One game's card: its name, and how many of its mods are on; opens to show them. */
@Composable
private fun GameModsCard(mods: List<Mod>, open: Boolean) {
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(open) }
    var changes by remember { mutableIntStateOf(0) }
    val on = remember(changes) { mods.count { !it.wide && Mods.isEnabled(context, it) } }
    val turn by animateFloatAsState(if (expanded) 180f else 0f, label = "arrow")
    val shape = MaterialTheme.shapes.medium
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp)
                .focusRing(shape)
                .clip(shape)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Hide mods" else "Show mods") {
                    expanded = !expanded
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(mods.first().game, style = MaterialTheme.typography.titleMedium)
                Text((if (mods.size == 1) "1 mod" else "${mods.size} mods") + if (on > 0) " \u00b7 $on on" else "",
                     style = MaterialTheme.typography.bodySmall,
                     color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Outlined.ExpandMore, contentDescription = null, modifier = Modifier.rotate(turn))
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.padding(bottom = 8.dp)) { ModRows(mods) { changes++ } }
        }
    }
}

/** A card of mods, each with its switch.  The whole row toggles, so the
 *  controller lands on (and rings) the row, not just the small switch.
 *  [title], if given, is drawn inside the card, above the mods. */
@Composable
fun ModsCard(mods: List<Mod>, title: String? = null) {
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            if (title != null) {
                Text(title, style = MaterialTheme.typography.titleSmall,
                     color = MaterialTheme.colorScheme.primary,
                     modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            ModRows(mods)
        }
    }
}

@Composable
private fun ModRows(mods: List<Mod>, onChange: () -> Unit = {}) {
    val context = LocalContext.current
    mods.forEach { mod ->
        var on by remember(mod.gameKey, mod.id) { mutableStateOf(Mods.isEnabled(context, mod)) }
        val shape = MaterialTheme.shapes.medium
        /* A widescreen mod is driven by the Widescreen setting. */
        if (mod.wide) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(mod.name, style = MaterialTheme.typography.bodyLarge)
                Text("Used by the Widescreen setting (Settings \u2192 Graphics). " +
                     mod.description,
                     style = MaterialTheme.typography.bodySmall,
                     color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@forEach
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp)
                .focusRing(shape)
                .clip(shape)
                .toggleable(value = on, role = Role.Switch, onValueChange = {
                    on = it; Mods.setEnabled(context, mod, it); onChange()
                })
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(mod.name, style = MaterialTheme.typography.bodyLarge)
                val sub = listOfNotNull(mod.description.takeIf { it.isNotBlank() },
                                        mod.author.takeIf { it.isNotBlank() }?.let { "By $it" })
                if (sub.isNotEmpty()) Text(sub.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = on, onCheckedChange = null)
        }
    }
}
