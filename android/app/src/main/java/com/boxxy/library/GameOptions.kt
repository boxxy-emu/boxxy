package com.boxxy.library

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boxxy.emulation.GameSettings
import com.boxxy.mods.Mods
import com.boxxy.settings.ModsCard
import com.boxxy.ui.focusBorder

/** The Xbox face buttons, in their own colours. */
enum class XboxButton(val letter: String, val color: Color, val ink: Color) {
    A("A", Color(0xFF6CC24A), Color.White),
    B("B", Color(0xFFE8423F), Color.White),
    X("X", Color(0xFF3A8DDE), Color.White),
    /* White on yellow is unreadable: dark ink, as on the controller. */
    Y("Y", Color(0xFFF5C518), Color(0xFF1A1A1A)),
}

/** A face button drawn as on the controller: a coloured disc with its letter. */
@Composable
fun ButtonGlyph(button: XboxButton, size: Dp = 22.dp) {
    Box(
        Modifier.size(size).background(button.color, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        /* Its own style, not the surrounding one (inside a button, the
         * button's label style moved the letter off centre): no font
         * padding, and the line trimmed to the letter, so the box centres
         * the glyph itself. */
        Text(button.letter, style = TextStyle(
            color = button.ink, fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.6f).sp, lineHeight = (size.value * 0.6f).sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center,
                                              LineHeightStyle.Trim.Both),
        ))
    }
}

/** A button and what it does; tapping it does the same, for touch. */
@Composable
private fun Hint(button: XboxButton, label: String, color: Color, onClick: () -> Unit) {
    Row(
        Modifier
            /* Touch only: the D-pad stays on the cards. */
            .focusProperties { canFocus = false }
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ButtonGlyph(button)
        Spacer(Modifier.width(8.dp))
        Text(label, color = color, style = MaterialTheme.typography.titleSmall.merge(
            if (color == Color.White) TEXT_SHADOW else LocalTextStyle.current))
    }
}

/**
 * The library's button hints, along the bottom: the selected game's name (on
 * one screen, where nothing else names it) and what A, X and Y do with it.
 * They take taps too, so touch has the same ways in.
 */
@Composable
fun LibraryHintBar(
    game: GameEntry?,
    resumeAt: Long?,
    overArt: Boolean,
    showName: Boolean,
    onPlay: () -> Unit,
    onResume: () -> Unit,
    onOptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (game == null) return
    val ink = if (overArt) Color.White else MaterialTheme.colorScheme.onSurface
    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            if (showName) {
                Text(game.displayName, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
                     style = MaterialTheme.typography.titleMedium.merge(
                         if (overArt) TEXT_SHADOW else LocalTextStyle.current))
                if (resumeAt != null) {
                    Text("Saved " + android.text.format.DateUtils.getRelativeTimeSpanString(resumeAt),
                         color = ink.copy(alpha = 0.8f), maxLines = 1,
                         style = MaterialTheme.typography.bodySmall.merge(
                             if (overArt) TEXT_SHADOW else LocalTextStyle.current))
                }
            }
        }
        Hint(XboxButton.A, "Play", ink, onPlay)
        if (resumeAt != null) Hint(XboxButton.X, "Resume", ink, onResume)
        Hint(XboxButton.Y, "Options", ink, onOptions)
    }
}

/**
 * Everything for one game, opened with Y or a long-press: play or resume,
 * its mods, favorite and artwork.  Drawn in the window that holds the cards
 * (on the lower screen in dual-screen mode) rather than as a dialog, so the
 * controller -- which drives that window -- drives this too.  B closes it.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun GameOptionsPanel(
    game: GameEntry,
    resumeAt: Long?,
    /** Opened from the controller: start with focus on Play. */
    byController: Boolean,
    /** On Play: the library hands the controller here while this is open. */
    playFocus: FocusRequester,
    onFocusInside: (Boolean) -> Unit,
    isFavorite: Boolean,
    onPlay: () -> Unit,
    onResume: () -> Unit,
    onToggleFavorite: () -> Unit,
    onChooseArt: () -> Unit,
    /** Drops artwork the player chose, back to the automatic cover. */
    onResetArt: () -> Unit,
    onMoreSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val gameKey = remember(game.uri) { GameSettings.keyFor(game.titleId, game.uri.toString()) }
    val mods = remember(gameKey) { Mods.forGame(context, gameKey) }
    /* Reset is only offered when there is something of the player's to undo. */
    val hasOwnArt = remember(game.titleId, game.coverUri) {
        game.titleId?.let { ArtworkRepository.customArtFor(context, it) } != null
    }
    val first = playFocus
    LaunchedEffect(game.uri) {
        if (byController) try { first.requestFocus() } catch (_: IllegalStateException) {}
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.6f))
            /* A tap outside closes it, and nothing behind takes the touch. */
            .clickable(interactionSource = remember { MutableInteractionSource() },
                       indication = null, onClick = onDismiss)
            .onPreviewKeyEvent { e ->
                val back = e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_BUTTON_B ||
                           e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_BACK ||
                           e.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_BUTTON_Y
                if (back && e.nativeKeyEvent.action == KeyEvent.ACTION_UP) onDismiss()
                back
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .padding(16.dp)
                /* Taps on the panel itself stay here. */
                .clickable(interactionSource = remember { MutableInteractionSource() },
                           indication = null, onClick = {})
                /* The D-pad stays inside until it closes. */
                .focusProperties { exit = { FocusRequester.Cancel } }
                .onFocusChanged { onFocusInside(it.hasFocus) }
                .focusGroup(),
        ) {
            /* Sized for the 1240x1080 lower screen (about 620x540 dp): all of
             * it shows without scrolling there, scrolling only if it must. */
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column {
                    Text(game.displayName, style = MaterialTheme.typography.titleLarge,
                         maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (resumeAt != null) {
                        Text("Quick resume saved " +
                             android.text.format.DateUtils.getRelativeTimeSpanString(resumeAt),
                             style = MaterialTheme.typography.bodyMedium,
                             color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                /* With a resume point, carrying on is the usual choice, so it
                 * comes first and has the focus. */
                val resumeF = focusBorder(); val playF = focusBorder()
                val outline = ButtonDefaults.outlinedButtonBorder
                val favF = focusBorder(outline)
                val artF = focusBorder(outline); val discF = focusBorder(outline)
                val moreF = focusBorder(); val closeF = focusBorder()
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (resumeAt != null) {
                        Button(onClick = onResume, interactionSource = resumeF.source,
                               border = resumeF.border,
                               modifier = Modifier.weight(1f).focusRequester(first)) {
                            Text("Resume")
                        }
                        FilledTonalButton(onClick = onPlay, interactionSource = playF.source,
                                          border = playF.border, modifier = Modifier.weight(1f)) {
                            Text("Start over")
                        }
                    } else {
                        Button(onClick = onPlay, interactionSource = playF.source,
                               border = playF.border,
                               modifier = Modifier.weight(1f).focusRequester(first)) {
                            Text("Play")
                        }
                    }
                }
                if (mods.isNotEmpty()) ModsCard(mods, title = "Mods")
                /* One favorite: it always sits first in the list.  Art is
                 * stored against the title ID: nowhere to put it until the
                 * disc has been read.  Reset art drops the player's own
                 * choice, back to the downloaded (or disc) cover. */
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onToggleFavorite,
                                   interactionSource = favF.source, border = favF.border,
                                   contentPadding = PaddingValues(horizontal = 12.dp),
                                   modifier = Modifier.weight(1f)) {
                        Icon(if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                             contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isFavorite) "Unfavorite" else "Favorite", maxLines = 1)
                    }
                    OutlinedButton(onClick = onChooseArt, enabled = game.titleId != null,
                                   interactionSource = artF.source, border = artF.border,
                                   contentPadding = PaddingValues(horizontal = 12.dp),
                                   modifier = Modifier.weight(1f)) {
                        Text("Artwork…", maxLines = 1)
                    }
                    if (hasOwnArt) OutlinedButton(onClick = onResetArt,
                                   interactionSource = discF.source, border = discF.border,
                                   contentPadding = PaddingValues(horizontal = 12.dp),
                                   modifier = Modifier.weight(1f)) {
                        Text("Reset art", maxLines = 1)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onMoreSettings, interactionSource = moreF.source,
                               border = moreF.border) {
                        Text("More settings for this game")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss, interactionSource = closeF.source,
                               border = closeF.border) {
                        ButtonGlyph(XboxButton.B)
                        Spacer(Modifier.width(8.dp))
                        Text("Close", color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}
