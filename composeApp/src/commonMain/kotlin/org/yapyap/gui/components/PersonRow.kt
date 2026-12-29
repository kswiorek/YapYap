package org.yapyap.gui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ShownStatus

/**
 * One person in a plain list: avatar of [avatarSize], [name] in [nameStyle] with an optional [subtitle] line under it,
 * and a [trailing] slot for its actions. With [avatarStatus] the status dot sits on the avatar,
 * so a list of people reads at a glance without a dot floating among the row's actions.
 */
@Composable
fun PersonRow(
    accountId: AccountId,
    name: String,
    modifier: Modifier = Modifier,
    avatarSize: Dp = 28.dp,
    nameStyle: TextStyle = yapType.bodyMd,
    subtitle: String? = null,
    avatarStatus: ShownStatus? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box {
            YapAvatar(accountId, name, size = avatarSize)
            if (avatarStatus != null) {
                val dotSize = (avatarSize.value * 0.34f).coerceAtLeast(9f).dp
                StatusDot(
                    avatarStatus,
                    Modifier.align(Alignment.BottomEnd).size(dotSize),
                    size = dotSize,
                )
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            BasicText(
                name,
                style = nameStyle.copy(color = yapColors.textDefault),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                BasicText(
                    subtitle,
                    style = yapType.bodyXs.copy(color = yapColors.textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing()
    }
}
