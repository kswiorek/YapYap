package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Lock
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_read_only
import yapyap.composeapp.generated.resources.room_read_only_archived

/** Stands where the composer would be in a room the local account may read but not write in. */
@Composable
fun ReadOnlyNotice(archived: Boolean, modifier: Modifier = Modifier) {
    val colors = yapColors
    Row(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.bgSurface)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(FontAwesomeIcons.Solid.Lock, null, Modifier.size(14.dp), colors.iconMuted)
        Spacer(Modifier.width(8.dp))
        BasicText(
            stringResource(if (archived) Res.string.room_read_only_archived else Res.string.room_read_only),
            style = yapType.bodySm.copy(color = colors.textMuted),
        )
    }
}
