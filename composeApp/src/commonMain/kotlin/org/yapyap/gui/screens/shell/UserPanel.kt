package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Circle
import compose.icons.fontawesomeicons.solid.Cog
import compose.icons.fontawesomeicons.solid.EyeSlash
import compose.icons.fontawesomeicons.solid.Moon
import compose.icons.fontawesomeicons.solid.Pen
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.StatusAvatar
import org.yapyap.gui.components.YapActionMenuArea
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.copy.AccountText
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.ShownStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_edit_profile
import yapyap.composeapp.generated.resources.desc_settings

/**
 * Footer of the room pane: the local account's name and status, whose menu chooses another one, and the edit-profile
 * and settings buttons. [chosen] is null while no status can be chosen.
 */
@Composable
fun UserPanel(
    local: AccountView?,
    onSettings: () -> Unit,
    onEditProfile: () -> Unit,
    chosen: ShownStatus?,
    onChoose: (ShownStatus) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Fixed-height footer row: avatar fixed, names flex, the one settings gear.
    Row(
        modifier.fillMaxWidth().height(56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (local != null) {
            YapActionMenuArea(statusItems(chosen, onChoose), Modifier.weight(1f), enabled = chosen != null) { openMenu ->
                Person(local, onClick = openMenu.takeIf { chosen != null })
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (local != null && !LocalReadOnly.current) {
            YapIconButton(
                FontAwesomeIcons.Solid.Pen,
                stringResource(Res.string.desc_edit_profile),
                onEditProfile,
            )
        }
        YapIconButton(
            FontAwesomeIcons.Solid.Cog,
            stringResource(Res.string.desc_settings),
            onSettings,
            size = 20.dp,
        )
    }
}

/** The local account's avatar, name and status; [onClick] opens the menu of the statuses, null when there is none. */
@Composable
private fun Person(local: AccountView, onClick: (() -> Unit)?) {
    val colors = yapColors
    val shape = RoundedCornerShape(YapRadius.md)
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.yapClickable(shape, role = Role.Button, onClick = onClick) else Modifier)
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusAvatar(local.accountId, local.displayName, local.availability, size = 32.dp, dotSize = 10.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            BasicText(
                local.displayName,
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                AccountText.availability(local.availability),
                style = yapType.bodyXs.copy(color = colors.textMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The statuses the user can choose, with [chosen] marked. */
@Composable
private fun statusItems(chosen: ShownStatus?, onChoose: (ShownStatus) -> Unit): List<ContextMenuItem> =
    ShownStatus.entries.map { status ->
        ContextMenuItem(
            if (status == chosen) FontAwesomeIcons.Solid.Check else statusIcon(status),
            AccountText.statusChoice(status),
        ) { onChoose(status) }
    }

internal fun statusIcon(status: ShownStatus): ImageVector = when (status) {
    ShownStatus.ONLINE -> FontAwesomeIcons.Solid.Circle
    ShownStatus.AWAY -> FontAwesomeIcons.Solid.Moon
    ShownStatus.OFFLINE -> FontAwesomeIcons.Solid.EyeSlash
}
