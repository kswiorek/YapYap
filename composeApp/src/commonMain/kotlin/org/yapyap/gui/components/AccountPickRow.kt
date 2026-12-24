package org.yapyap.gui.components

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView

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
    YapRadioRow(selected, onClick, modifier) {
        PersonRow(
            account.accountId,
            account.displayName,
            Modifier.weight(1f),
            avatarSize = 32.dp,
            nameStyle = yapType.bodySmMedium,
            subtitle = subtitle,
            trailing = trailing,
        )
    }
}
