package com.boxxy.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * A white ring while this has controller focus, as on the library's selected
 * card.  Material's own focus cue is a faint tint, which can't be seen from
 * arm's length on a handheld.  Put it before the clickable it rings.
 */
fun Modifier.focusRing(shape: Shape): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    this
        .onFocusChanged { focused = it.isFocused || it.hasFocus }
        .border(3.dp, if (focused) Color.White else Color.Transparent, shape)
}

/**
 * For Material buttons: a source to pass as the button's `interactionSource`
 * and the `border` to give it -- white while it has controller focus, else
 * [normal].  Drawn by the button itself, so it follows the button's own shape
 * (a ring around the modifier would sit out at the 48 dp touch target, with a
 * gap around the 40 dp button).
 */
class FocusBorder(val source: MutableInteractionSource, val border: BorderStroke?)

@Composable
fun focusBorder(normal: BorderStroke? = null): FocusBorder {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    return FocusBorder(source, if (focused) BorderStroke(3.dp, Color.White) else normal)
}
