package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.ShownStatus

/** The space around a [bottomCard], the same for the user panel and the message box, so the two line up. */
internal val BOTTOM_CARD_INSET = 8.dp
private val BOTTOM_CARD_MIN_HEIGHT = 56.dp
private val LINE = 1.dp

/** Outlines a pane on its left and top; [corner] rounds where the two meet, for the pane beside the rail. */
@Composable
internal fun Modifier.paneOutline(corner: Boolean = false): Modifier {
    val radius = if (corner) YapRadius.sm else 0.dp
    return clip(RoundedCornerShape(topStart = radius))
        .background(yapColors.borderNormal)
        .padding(start = LINE, top = LINE)
        .clip(RoundedCornerShape(topStart = (radius - LINE).coerceAtLeast(0.dp)))
        .background(yapColors.bgApp)
}

/** The outlined card at the bottom of a pane: the user panel, the message box and the notices in its place. */
@Composable
internal fun Modifier.bottomCard(color: Color, minHeight: Dp = BOTTOM_CARD_MIN_HEIGHT): Modifier {
    val shape = RoundedCornerShape(YapRadius.sm)
    return fillMaxWidth().clip(shape).background(color).border(LINE, yapColors.borderNormal, shape)
        .heightIn(min = minHeight)
}

/**
 * The window's left side: the [rail] and the [roomList] (the Home room list or a space's rooms) beside each other, and
 * across both of them a card with the call this device is in and the local user's panel.
 */
@Composable
internal fun LeftPanes(
    rail: @Composable () -> Unit,
    roomList: @Composable (Modifier) -> Unit,
    local: AccountView?,
    onSettings: () -> Unit,
    onEditProfile: () -> Unit,
    /** The status the user chose, null while none can be chosen, and [onChooseStatus] to choose another. */
    chosenStatus: ShownStatus?,
    onChooseStatus: (ShownStatus) -> Unit,
    /** The call this device is in, above the user panel; null when not in one. */
    callBar: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Column(modifier.fillMaxHeight().background(colors.bgApp)) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            rail()
            roomList(Modifier.weight(1f).fillMaxHeight().paneOutline(corner = true))
        }
        Column(Modifier.padding(BOTTOM_CARD_INSET).bottomCard(colors.bgRaised)) {
            callBar?.let {
                it()
                Box(Modifier.fillMaxWidth().height(LINE).background(colors.borderNormal))
            }
            UserPanel(local, onSettings, onEditProfile, chosenStatus, onChooseStatus)
        }
    }
}
