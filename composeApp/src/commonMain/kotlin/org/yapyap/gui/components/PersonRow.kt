package org.yapyap.gui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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

/**
 * One person in a plain list: avatar of [avatarSize], [name] in [nameStyle] with an optional [subtitle] line under it,
 * and a [trailing] slot for its actions.
 */
@Composable
fun PersonRow(
    accountId: AccountId,
    name: String,
    modifier: Modifier = Modifier,
    avatarSize: Dp = 28.dp,
    nameStyle: TextStyle = yapType.bodyMd,
    subtitle: String? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        YapAvatar(accountId, name, size = avatarSize)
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
