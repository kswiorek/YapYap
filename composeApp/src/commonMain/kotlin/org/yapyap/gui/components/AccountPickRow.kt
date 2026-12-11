package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Circle
import compose.icons.fontawesomeicons.solid.DotCircle
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_not_selected
import yapyap.composeapp.generated.resources.desc_selected

/**
 * A selectable account in a picker list: avatar, name, optional [subtitle], a [trailing] slot, and a
 * radio mark showing [selected]. The row carries its own highlight; the caller owns the selection.
 */
@Composable
fun AccountPickRow(
    account: AccountView,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val colors = yapColors
    Row(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(if (selected) colors.modActive else Color.Transparent)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        YapAvatar(account.accountId, account.displayName, size = 32.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            BasicText(
                account.displayName,
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                BasicText(subtitle, style = yapType.bodyXs.copy(color = colors.textMuted))
            }
        }
        trailing()
        Icon(
            if (selected) FontAwesomeIcons.Solid.DotCircle else FontAwesomeIcons.Solid.Circle,
            stringResource(if (selected) Res.string.desc_selected else Res.string.desc_not_selected),
            Modifier.size(20.dp),
            if (selected) colors.brand else colors.textSubtle,
        )
    }
}
