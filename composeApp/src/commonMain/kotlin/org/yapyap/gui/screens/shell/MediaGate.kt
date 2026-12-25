package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapLinkShape
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.state.RoomPlacement
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.MessageId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_load_media

/**
 * True where attachments and link previews of strangers load only on a click: the rooms of the message requests and of
 * the blocked list (docs/modules/friends/friends.md §5.3). Once a room is on Main they load as always.
 */
val LocalLoadMediaOnClick = compositionLocalOf { false }

/** Whether a room of [placement] loads its media only on a click. */
fun loadsMediaOnClick(placement: RoomPlacement): Boolean =
    placement == RoomPlacement.OTHERS || placement == RoomPlacement.BLOCKED

/**
 * Draws [content] (a message's previews and attachments) at once, or, where [LocalLoadMediaOnClick] is set and the
 * message has media ([hasMedia], asked only where the gate is set), a line that loads it for this message when clicked.
 */
@Composable
fun MediaGate(messageId: MessageId, hasMedia: @Composable () -> Boolean, content: @Composable () -> Unit) {
    var loaded by remember(messageId) { mutableStateOf(false) }
    if (!LocalLoadMediaOnClick.current || loaded) {
        content()
    } else if (hasMedia()) {
        BasicText(
            stringResource(Res.string.chat_load_media),
            style = yapType.bodySmMedium.copy(color = yapColors.textBrand),
            modifier = Modifier
                .yapClickable(YapLinkShape, role = Role.Button) { loaded = true }
                .padding(vertical = 8.dp),
        )
    }
}
