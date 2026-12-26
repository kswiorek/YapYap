package org.yapyap.gui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.regular.Square
import compose.icons.fontawesomeicons.solid.CheckSquare
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.yapTouchTarget
import org.yapyap.gui.screens.shell.MessageMarkdown
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.composer_preview

private val PREVIEW_MAX_HEIGHT = 200.dp

/** [text] as the chat will show it once sent, above the composer's input; a long one scrolls. */
@Composable
internal fun ComposerPreview(text: String, members: List<MentionCandidate>, rooms: List<RoomCandidate>) {
    val colors = yapColors
    val shape = RoundedCornerShape(YapRadius.sm)
    val names = remember(members) { members.associate { it.accountId to it.name } }
    val roomNames = remember(rooms) { rooms.associate { it.roomId to it.name } }
    Box(
        Modifier.fillMaxWidth().padding(bottom = 4.dp)
            .clip(shape)
            .background(colors.bgChat)
            .border(1.dp, colors.borderNormal, shape)
            .heightIn(max = PREVIEW_MAX_HEIGHT)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        MessageMarkdown(text, names, roomNames, onRoomRef = {})
    }
}

/** The composer's quiet checkbox for [ComposerPreview]. */
@Composable
internal fun PreviewToggle(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val tint = if (hovered) colors.textStrong else colors.textMuted
    Row(
        modifier.yapTouchTarget()
            .toggleable(checked, interaction, indication = null, role = Role.Checkbox, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (checked) FontAwesomeIcons.Solid.CheckSquare else FontAwesomeIcons.Regular.Square,
            contentDescription = null,
            Modifier.size(12.dp),
            tint,
        )
        BasicText(
            stringResource(Res.string.composer_preview),
            style = yapType.bodyXs.copy(color = tint),
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}
