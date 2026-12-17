package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Cog
import compose.icons.fontawesomeicons.solid.Pen
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.copy.AccountText
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_edit_profile
import yapyap.composeapp.generated.resources.desc_settings

/** Footer of the room pane: the local account's name and presence, and the edit-profile and settings buttons. */
@Composable
fun UserPanel(
    local: AccountView?,
    onSettings: () -> Unit,
    onEditProfile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    // Fixed-height footer row: avatar fixed, names flex, the one settings gear.
    Row(
        modifier.background(colors.bgRaised).fillMaxWidth().height(56.dp)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (local != null) {
            Box {
                YapAvatar(local.accountId, local.displayName, size = 32.dp)
                StatusDot(
                    local.availability.label == AvailabilityLabel.ONLINE,
                    Modifier.align(Alignment.BottomEnd).size(10.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                BasicText(
                    local.displayName,
                    style = yapType.bodySmMedium.copy(color = colors.textDefault),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BasicText(
                    AccountText.availability(local.availability.label),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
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
