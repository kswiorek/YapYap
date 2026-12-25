package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Search
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapLogo
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_new_room
import yapyap.composeapp.generated.resources.shell_no_room_find
import yapyap.composeapp.generated.resources.shell_no_room_title

private val CONTENT_WIDTH = 360.dp

/** The chat pane with no room open: the [recent] rooms to go back to, and buttons to find or start one. */
@Composable
fun NoRoomSelected(
    recent: List<RoomListItem>,
    localId: AccountId?,
    availability: Map<AccountId, AvailabilityLabel>,
    onOpen: (RoomId) -> Unit,
    onFind: () -> Unit,
    /** Starts a new room; null hides the button (the account may not make one here). */
    onNewRoom: (() -> Unit)?,
) {
    val colors = yapColors
    Box(
        Modifier.fillMaxSize().background(colors.bgChat).verticalScroll(rememberScrollState()).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.widthIn(max = CONTENT_WIDTH), horizontalAlignment = Alignment.CenterHorizontally) {
            YapLogo(size = 56.dp)
            BasicText(
                stringResource(Res.string.shell_no_room_title),
                style = yapType.headingLg.copy(color = colors.textStrong),
                modifier = Modifier.padding(top = 12.dp, bottom = 16.dp),
            )
            recent.forEach { item ->
                RoomRow(
                    item = item,
                    liveCall = false,
                    selected = false,
                    localId = localId,
                    availability = availability,
                    onClick = { onOpen(item.details.roomId) },
                    compact = false,
                )
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                YapButton(
                    stringResource(Res.string.shell_no_room_find),
                    onClick = onFind,
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Search,
                )
                onNewRoom?.let {
                    YapButton(
                        stringResource(Res.string.desc_new_room),
                        onClick = it,
                        variant = YapButtonVariant.Secondary,
                        icon = FontAwesomeIcons.Solid.Plus,
                    )
                }
            }
        }
    }
}
