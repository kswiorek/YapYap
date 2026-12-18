package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Users

/**
 * A room's title on one line; a group room titled by its members' names ([memberTitled]) leads with the people icon,
 * so it is never mistaken for a DM.
 */
@Composable
fun RoomTitle(title: String, memberTitled: Boolean, style: TextStyle, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (memberTitled) {
            val iconSize = with(LocalDensity.current) { style.fontSize.toDp() } * GROUP_ICON_SCALE
            Icon(FontAwesomeIcons.Solid.Users, null, Modifier.size(iconSize), style.color)
            Spacer(Modifier.width(4.dp))
        }
        BasicText(
            title,
            style = style,
            modifier = Modifier.weight(1f, fill = false),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The people icon against the title's font size. */
private const val GROUP_ICON_SCALE = 0.9f
